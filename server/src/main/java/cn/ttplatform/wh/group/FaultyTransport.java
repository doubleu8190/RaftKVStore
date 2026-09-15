package cn.ttplatform.wh.group;

import cn.ttplatform.wh.cmd.Command;
import cn.ttplatform.wh.message.AppendLogEntriesMessage;
import cn.ttplatform.wh.message.AppendLogEntriesResultMessage;
import cn.ttplatform.wh.message.InstallSnapshotMessage;
import cn.ttplatform.wh.support.Message;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test transport which delegates to a real transport and drops, delays or
 * duplicates matching messages. Rules can be changed at runtime, which allows a
 * test to orchestrate partitions around Raft writes.
 */
public final class FaultyTransport implements NodeTransport {

    private final String localNodeId;
    private final NodeTransport delegate;
    private final ScheduledExecutorService scheduler;
    private final Map<RuleKey, FaultRule> messageRules = new ConcurrentHashMap<>();
    private final Map<RuleKey, FaultRule> commandRules = new ConcurrentHashMap<>();
    private final List<SnapshotAttempt> snapshotAttempts = new CopyOnWriteArrayList<>();
    private volatile Set<String> partitionLeft = Set.of();
    private volatile Set<String> partitionRight = Set.of();
    private volatile boolean closed;

    public FaultyTransport(NodeTransport delegate, ScheduledExecutorService scheduler) {
        this(null, delegate, scheduler);
    }

    public FaultyTransport(String localNodeId, NodeTransport delegate,
                           ScheduledExecutorService scheduler) {
        this.localNodeId = localNodeId;
        this.delegate = delegate;
        this.scheduler = scheduler;
    }

    public void reset() {
        messageRules.clear();
        commandRules.clear();
        partitionLeft = Set.of();
        partitionRight = Set.of();
    }

    public void dropMessage(String sourceId, String targetId, int type) {
        messageRules.put(new RuleKey(sourceId, targetId, type), FaultRule.drop());
    }

    /**
     * Drop one matching packet and let subsequent packets through. This is
     * useful for testing retransmission without changing a rule from another
     * test thread.
     */
    public void dropNextMessage(String sourceId, String targetId, int type) {
        messageRules.put(new RuleKey(sourceId, targetId, type), FaultRule.dropOnce());
    }

    public void delayMessage(String sourceId, String targetId, int type, long delay, TimeUnit unit) {
        messageRules.put(new RuleKey(sourceId, targetId, type), FaultRule.delay(delay, unit));
    }

    /**
     * Delay exactly one matching packet. Subsequent packets pass through
     * immediately, so heartbeats are not delayed long enough to trigger
     * follower election timeouts.
     */
    public void delayNextMessage(String sourceId, String targetId, int type, long delay, TimeUnit unit) {
        messageRules.put(new RuleKey(sourceId, targetId, type), FaultRule.delayOnce(delay, unit));
    }

    /**
     * Drop AppendEntries responses whose advertised last index is at least
     * {@code minimumLastIndex}. This lets a test allow the synchronization
     * prefix through while withholding the response for a particular Raft
     * entry (for example C_old,new or C_new).
     */
    public void dropAppendEntriesResultsAtOrAfter(String sourceId, String targetId,
                                                   int minimumLastIndex) {
        messageRules.put(new RuleKey(sourceId, targetId,
            cn.ttplatform.wh.constant.DistributableType.APPEND_LOG_ENTRIES_RESULT),
            FaultRule.dropAtOrAfter(minimumLastIndex));
    }

    /**
     * Drop AppendEntries requests whose advertised last index is at least
     * {@code minimumLastIndex}.
     */
    public void dropAppendEntriesAtOrAfter(String sourceId, String targetId,
                                           int minimumLastIndex) {
        messageRules.put(new RuleKey(sourceId, targetId,
            cn.ttplatform.wh.constant.DistributableType.APPEND_LOG_ENTRIES),
            FaultRule.dropAtOrAfter(minimumLastIndex));
    }

    public void duplicateMessage(String sourceId, String targetId, int type) {
        messageRules.put(new RuleKey(sourceId, targetId, type), FaultRule.duplicate());
    }

    public void dropCommand(String targetId, int type) {
        commandRules.put(new RuleKey(null, targetId, type), FaultRule.drop());
    }

    public void delayCommand(String targetId, int type, long delay, TimeUnit unit) {
        commandRules.put(new RuleKey(null, targetId, type), FaultRule.delay(delay, unit));
    }

    public void duplicateCommand(String targetId, int type) {
        commandRules.put(new RuleKey(null, targetId, type), FaultRule.duplicate());
    }

    public void dropAllMessages() {
        messageRules.clear();
        messageRules.put(RuleKey.ANY, FaultRule.drop());
    }

    public void healAll() {
        reset();
    }

    public void clearSnapshotAttempts() {
        snapshotAttempts.clear();
    }

    public List<Long> snapshotOffsets(String sourceId, String targetId) {
        List<Long> offsets = new ArrayList<>();
        for (SnapshotAttempt attempt : snapshotAttempts) {
            if (attempt.sourceId.equals(sourceId) && attempt.targetId.equals(targetId)) {
                offsets.add(attempt.offset);
            }
        }
        return offsets;
    }

    public void partition(Set<String> left, Set<String> right) {
        partitionLeft = Set.copyOf(left);
        partitionRight = Set.copyOf(right);
    }

    @Override
    public void send(Message message, EndpointMetaData metaData) {
        RuleKey key = new RuleKey(message.getSourceId(), metaData.getNodeId(), message.getType());
        if (message instanceof InstallSnapshotMessage) {
            snapshotAttempts.add(new SnapshotAttempt(message.getSourceId(), metaData.getNodeId(),
                ((InstallSnapshotMessage) message).getOffset()));
        }
        if (isPartitioned(message.getSourceId(), metaData.getNodeId())) {
            return;
        }
        FaultRule rule = acquire(findRule(messageRules, key));
        if (rule != null && !rule.matches(message)) {
            rule = null;
        }
        if (rule != null && rule.drop) {
            return;
        }
        dispatch(() -> delegate.send(message, metaData), rule);
    }

    @Override
    public void send(Command command, EndpointMetaData metaData) {
        RuleKey key = new RuleKey(null, metaData.getNodeId(), command.getType());
        if (isPartitioned(localNodeId, metaData.getNodeId())) {
            return;
        }
        FaultRule rule = acquire(findRule(commandRules, key));
        if (rule != null && rule.drop) {
            return;
        }
        dispatch(() -> delegate.send(command, metaData), rule);
    }

    private boolean isPartitioned(String sourceId, String targetId) {
        return (partitionLeft.contains(sourceId) && partitionRight.contains(targetId))
            || (partitionRight.contains(sourceId) && partitionLeft.contains(targetId));
    }

    private FaultRule acquire(FaultRule rule) {
        if (rule == null || rule.remainingUses == null) {
            return rule;
        }
        return rule.remainingUses.getAndUpdate(value -> value > 0 ? value - 1 : value) > 0
            ? rule : null;
    }

    private FaultRule findRule(Map<RuleKey, FaultRule> rules, RuleKey messageKey) {
        FaultRule exact = rules.get(messageKey);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<RuleKey, FaultRule> entry : rules.entrySet()) {
            if (entry.getKey().matches(messageKey)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private void dispatch(Runnable operation, FaultRule rule) {
        if (closed) {
            return;
        }
        dispatchOnce(operation, rule == null ? 0L : rule.delayMillis);
        if (rule != null && rule.duplicate) {
            dispatchOnce(operation, rule.delayMillis);
        }
    }

    private void dispatchOnce(Runnable operation, long delayMillis) {
        if (delayMillis <= 0) {
            if (!closed) {
                operation.run();
            }
            return;
        }
        try {
            ScheduledFuture<?> future = scheduler.schedule(() -> {
                if (!closed) {
                    operation.run();
                }
            }, delayMillis, TimeUnit.MILLISECONDS);
            if (closed) {
                future.cancel(false);
            }
        } catch (RejectedExecutionException e) {
            // A delayed fault can race with test teardown. Treat it as a
            // dropped packet rather than leaking an executor exception.
        }
    }

    public void close() {
        if (!closed) {
            closed = true;
            scheduler.shutdownNow();
        }
    }

    private static final class FaultRule {

        private final boolean drop;
        private final boolean duplicate;
        private final long delayMillis;
        private final AtomicInteger remainingUses;
        private final Integer minimumLastIndex;

        private FaultRule(boolean drop, boolean duplicate, long delayMillis,
                          AtomicInteger remainingUses, Integer minimumLastIndex) {
            this.drop = drop;
            this.duplicate = duplicate;
            this.delayMillis = delayMillis;
            this.remainingUses = remainingUses;
            this.minimumLastIndex = minimumLastIndex;
        }

        private static FaultRule drop() {
            return new FaultRule(true, false, 0, null, null);
        }

        private static FaultRule dropOnce() {
            return new FaultRule(true, false, 0, new AtomicInteger(1), null);
        }

        private static FaultRule duplicate() {
            return new FaultRule(false, true, 0, null, null);
        }

        private static FaultRule delay(long delay, TimeUnit unit) {
            return new FaultRule(false, false, unit.toMillis(delay), null, null);
        }

        private static FaultRule delayOnce(long delay, TimeUnit unit) {
            return new FaultRule(false, false, unit.toMillis(delay), new AtomicInteger(1), null);
        }

        private static FaultRule dropAtOrAfter(int minimumLastIndex) {
            return new FaultRule(true, false, 0, null, minimumLastIndex);
        }

        private boolean matches(Message message) {
            if (minimumLastIndex == null) {
                return true;
            }
            if (message instanceof AppendLogEntriesMessage) {
                return ((AppendLogEntriesMessage) message).getLastIndex() >= minimumLastIndex;
            }
            if (message instanceof AppendLogEntriesResultMessage) {
                return ((AppendLogEntriesResultMessage) message).getLastLogIndex() >= minimumLastIndex;
            }
            return false;
        }
    }

    private static final class SnapshotAttempt {

        private final String sourceId;
        private final String targetId;
        private final long offset;

        private SnapshotAttempt(String sourceId, String targetId, long offset) {
            this.sourceId = sourceId;
            this.targetId = targetId;
            this.offset = offset;
        }
    }

    private static final class RuleKey {

        private static final RuleKey ANY = new RuleKey("*", "*", -1);

        private final String sourceId;
        private final String targetId;
        private final int type;

        private RuleKey(String sourceId, String targetId, int type) {
            this.sourceId = sourceId;
            this.targetId = targetId;
            this.type = type;
        }

        private boolean matches(RuleKey other) {
            return type == -1 || (type == other.type
                && matches(sourceId, other.sourceId)
                && matches(targetId, other.targetId));
        }

        private static boolean matches(String expected, String actual) {
            return expected == null ? actual == null : "*".equals(expected) || expected.equals(actual);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof RuleKey)) {
                return false;
            }
            RuleKey key = (RuleKey) other;
            return type == key.type
                && Objects.equals(sourceId, key.sourceId)
                && Objects.equals(targetId, key.targetId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sourceId, targetId, type);
        }
    }
}
