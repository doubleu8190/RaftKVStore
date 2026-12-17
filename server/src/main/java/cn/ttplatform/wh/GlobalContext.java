package cn.ttplatform.wh;

import cn.ttplatform.wh.cmd.ClusterChangeCommand;
import cn.ttplatform.wh.cmd.ClusterChangeResultCommand;
import cn.ttplatform.wh.cmd.GetClusterInfoResultCommand;
import cn.ttplatform.wh.cmd.GetCommand;
import cn.ttplatform.wh.cmd.GetResultCommand;
import cn.ttplatform.wh.cmd.KeyValuePair;
import cn.ttplatform.wh.cmd.RequestFailedCommand;
import cn.ttplatform.wh.cmd.SetCommand;
import cn.ttplatform.wh.cmd.SetResultCommand;
import cn.ttplatform.wh.cmd.factory.ClusterChangeCommandSerializer;
import cn.ttplatform.wh.cmd.factory.ClusterChangeResultCommandSerializer;
import cn.ttplatform.wh.cmd.factory.GetClusterInfoCommandSerializer;
import cn.ttplatform.wh.cmd.factory.GetClusterInfoResultCommandSerializer;
import cn.ttplatform.wh.cmd.factory.GetCommandSerializer;
import cn.ttplatform.wh.cmd.factory.GetResultCommandSerializer;
import cn.ttplatform.wh.cmd.factory.KVEntrySerializer;
import cn.ttplatform.wh.cmd.factory.RedirectCommandSerializer;
import cn.ttplatform.wh.cmd.factory.RequestFailedCommandSerializer;
import cn.ttplatform.wh.cmd.factory.SetCommandSerializer;
import cn.ttplatform.wh.cmd.factory.SetResultCommandSerializer;
import cn.ttplatform.wh.config.RunMode;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.constant.ErrorMessage;
import cn.ttplatform.wh.data.DataManager;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.data.log.LogFactory;
import cn.ttplatform.wh.data.snapshot.GenerateSnapshotTask;
import cn.ttplatform.wh.data.snapshot.Snapshot;
import cn.ttplatform.wh.group.Cluster;
import cn.ttplatform.wh.group.Connector;
import cn.ttplatform.wh.group.NodeTransport;
import cn.ttplatform.wh.group.Endpoint;
import cn.ttplatform.wh.group.EndpointMetaData;
import cn.ttplatform.wh.group.NewConfig;
import cn.ttplatform.wh.group.OldNewConfig;
import cn.ttplatform.wh.group.Phase;
import cn.ttplatform.wh.handler.ClusterChangeCommandHandler;
import cn.ttplatform.wh.handler.GetClusterInfoCommandHandler;
import cn.ttplatform.wh.handler.GetCommandHandler;
import cn.ttplatform.wh.handler.SetCommandHandler;
import cn.ttplatform.wh.message.PreVoteMessage;
import cn.ttplatform.wh.message.RequestVoteMessage;
import cn.ttplatform.wh.handler.SyncingCommand;
import cn.ttplatform.wh.message.AppendLogEntriesMessage;
import cn.ttplatform.wh.message.handler.AppendLogEntriesMessageHandler;
import cn.ttplatform.wh.message.handler.AppendLogEntriesResultMessageHandler;
import cn.ttplatform.wh.message.handler.InstallSnapshotMessageHandler;
import cn.ttplatform.wh.message.handler.InstallSnapshotResultMessageHandler;
import cn.ttplatform.wh.message.handler.PreVoteMessageHandler;
import cn.ttplatform.wh.message.handler.PreVoteResultMessageHandler;
import cn.ttplatform.wh.message.handler.RequestVoteMessageHandler;
import cn.ttplatform.wh.message.handler.RequestVoteResultMessageHandler;
import cn.ttplatform.wh.handler.SyncingCommandHandler;
import cn.ttplatform.wh.message.serializer.AppendLogEntriesMessageSerializer;
import cn.ttplatform.wh.message.serializer.AppendLogEntriesResultMessageSerializer;
import cn.ttplatform.wh.message.serializer.InstallSnapshotMessageSerializer;
import cn.ttplatform.wh.message.serializer.InstallSnapshotResultMessageSerializer;
import cn.ttplatform.wh.message.serializer.PreVoteMessageSerializer;
import cn.ttplatform.wh.message.serializer.PreVoteResultMessageSerializer;
import cn.ttplatform.wh.message.serializer.RequestVoteMessageSerializer;
import cn.ttplatform.wh.message.serializer.RequestVoteResultMessageSerializer;
import cn.ttplatform.wh.message.serializer.SyncingMessageSerializer;
import cn.ttplatform.wh.role.Follower;
import cn.ttplatform.wh.scheduler.Scheduler;
import cn.ttplatform.wh.scheduler.SingleThreadScheduler;
import cn.ttplatform.wh.support.ChannelPool;
import cn.ttplatform.wh.support.CommonDistributor;
import cn.ttplatform.wh.support.DirectByteBufferPool;
import cn.ttplatform.wh.support.DistributableSerializerRegistry;
import cn.ttplatform.wh.support.FixedSizeLinkedBufferPool;
import cn.ttplatform.wh.support.HeapByteBufferPool;
import cn.ttplatform.wh.support.Message;
import cn.ttplatform.wh.support.NamedThreadFactory;
import cn.ttplatform.wh.support.Pool;
import io.netty.channel.nio.NioEventLoopGroup;
import io.protostuff.LinkedBuffer;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntPredicate;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * @author Wang Hao
 * @date 2020/6/30 下午9:39
 */
@Setter
@Getter
@Builder
@AllArgsConstructor
public class GlobalContext {

    private static final int CONFIGURATION_RESTORE_BATCH_SIZE = 256;

    private final Logger logger = LoggerFactory.getLogger(GlobalContext.class);
    private final Map<Integer, List<GetCommand>> pendingGetCommandMap = new HashMap<>();
    private final Map<Integer, SetCommand> pendingSetCommandMap = new HashMap<>();
    private final Map<String, ReadRequest> pendingReads = new HashMap<>();
    private ReadBatch inFlightReadBatch;
    private ReadBatch pendingReadBatch;
    private ScheduledFuture<?> readProbeRetryFuture;
    private long electionTimerGeneration;
    private final ServerProperties properties;
    private final Pool<LinkedBuffer> linkedBufferPool;
    private final Pool<ByteBuffer> byteBufferPool;
    private final CommonDistributor distributor;
    private final DistributableSerializerRegistry serializerRegistry;
    private final ThreadPoolExecutor subTaskExecutor;
    private final ThreadPoolExecutor executor;
    private final NioEventLoopGroup boss;
    private final NioEventLoopGroup worker;
    private final StateMachine stateMachine;
    private final DataManager dataManager;
    private final KVEntrySerializer kvEntrySerializer;
    private final ChannelPool channelPool;
    private Node node;
    private Scheduler scheduler;
    private Cluster cluster;
    private NodeTransport connector;
    private Endpoint leaderEndpoint;
    private int leaderEndpointTerm;
    private ClusterChangeCommand clusterChangeCommand;
    private int jointConfigurationIndex;
    private int newConfigurationIndex;
    private Log committedConfiguration;
    private volatile boolean logReplicationScheduled;
    private ScheduledFuture<?> logReplicationScheduledFuture;
    private boolean clusterEnabled;
    private volatile boolean closed;
    private int readRoundCounter;

    public GlobalContext(Node node) {
        this.node = node;
        this.properties = node.getProperties();
        this.linkedBufferPool = new FixedSizeLinkedBufferPool(properties.getLinkedBuffPoolSize());
        if (properties.isUseDirectByteBuffer()) {
            logger.debug("use DirectBufferAllocator");
            this.byteBufferPool = new DirectByteBufferPool(properties.getByteBufferPoolSize(),
                    properties.getBlockSize(), properties.getByteBufferSizeLimit());
        } else {
            logger.debug("use BufferAllocator");
            this.byteBufferPool = new HeapByteBufferPool(properties.getByteBufferPoolSize(),
                    properties.getBlockSize(), properties.getByteBufferSizeLimit());
        }
        this.distributor = buildDistributor();
        this.serializerRegistry = buildSerializerRegistry();
        this.executor = new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                new NamedThreadFactory("core-"));
        this.subTaskExecutor = new ThreadPoolExecutor(
                0,
                1,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(2),
                new NamedThreadFactory("subTask-"),
                (r, e) -> {
                    throw new RejectedExecutionException("the snapshot task queue is full");
                });
        this.boss = new NioEventLoopGroup(properties.getBossThreads(), new NamedThreadFactory("boss-"));
        this.worker = new NioEventLoopGroup(properties.getWorkerThreads(), new NamedThreadFactory("worker-"));
        this.stateMachine = new StateMachine(this);
        this.dataManager = new DataManager(this);
        this.kvEntrySerializer = new KVEntrySerializer(this.linkedBufferPool);
        this.channelPool = new ChannelPool();
    }

    Connector enableClusterComponent() {
        clusterEnabled = true;
        logger.info("enable cluster component...");
        Connector clusterConnector = new Connector(this);
        this.connector = clusterConnector;
        this.scheduler = new SingleThreadScheduler(properties, executor);
        this.cluster = new Cluster(this);
        this.committedConfiguration = LogFactory.createEntry(Log.NEW, 0, 0, cluster.getStableConfigBytes());
        return clusterConnector;
    }

    void listenClusterConnector(Connector clusterConnector) {
        clusterConnector.listen(new InetSocketAddress(properties.getConnectorHost(), properties.getConnectorPort()));
    }

    public void enterClusterMode() {
        node.setMode(RunMode.CLUSTER);
        if (!clusterEnabled) {
            listenClusterConnector(enableClusterComponent());
        }
    }

    private CommonDistributor buildDistributor() {
        CommonDistributor commonDistributor = new CommonDistributor();
        commonDistributor.register(new GetClusterInfoCommandHandler(this));
        commonDistributor.register(new ClusterChangeCommandHandler(this));
        commonDistributor.register(new SetCommandHandler(this));
        commonDistributor.register(new GetCommandHandler(this));
        commonDistributor.register(new AppendLogEntriesMessageHandler(this));
        commonDistributor.register(new AppendLogEntriesResultMessageHandler(this));
        commonDistributor.register(new RequestVoteMessageHandler(this));
        commonDistributor.register(new RequestVoteResultMessageHandler(this));
        commonDistributor.register(new PreVoteMessageHandler(this));
        commonDistributor.register(new PreVoteResultMessageHandler(this));
        commonDistributor.register(new InstallSnapshotMessageHandler(this));
        commonDistributor.register(new InstallSnapshotResultMessageHandler(this));
        commonDistributor.register(new SyncingCommandHandler(this));
        return commonDistributor;
    }


    private DistributableSerializerRegistry buildSerializerRegistry() {
        DistributableSerializerRegistry registry = new DistributableSerializerRegistry();
        registry.register(new SetCommandSerializer(linkedBufferPool));
        registry.register(new SetResultCommandSerializer(linkedBufferPool));
        registry.register(new GetCommandSerializer(linkedBufferPool));
        registry.register(new GetResultCommandSerializer(linkedBufferPool));
        registry.register(new RedirectCommandSerializer(linkedBufferPool));
        registry.register(new ClusterChangeCommandSerializer(linkedBufferPool));
        registry.register(new ClusterChangeResultCommandSerializer(linkedBufferPool));
        registry.register(new RequestFailedCommandSerializer(linkedBufferPool));
        registry.register(new GetClusterInfoCommandSerializer(linkedBufferPool));
        registry.register(new GetClusterInfoResultCommandSerializer(linkedBufferPool));
        registry.register(new AppendLogEntriesMessageSerializer(linkedBufferPool));
        registry.register(new AppendLogEntriesResultMessageSerializer(linkedBufferPool));
        registry.register(new RequestVoteMessageSerializer(linkedBufferPool));
        registry.register(new RequestVoteResultMessageSerializer(linkedBufferPool));
        registry.register(new PreVoteMessageSerializer(linkedBufferPool));
        registry.register(new PreVoteResultMessageSerializer(linkedBufferPool));
        registry.register(new InstallSnapshotMessageSerializer(linkedBufferPool));
        registry.register(new InstallSnapshotResultMessageSerializer(linkedBufferPool));
        registry.register(new SyncingMessageSerializer(linkedBufferPool));
        return registry;
    }

    public long randomElectionTimeout() {
        int minElectionTimeout = properties.getMinElectionTimeout();
        int maxElectionTimeout = properties.getMaxElectionTimeout();
        return ThreadLocalRandom.current().nextInt(maxElectionTimeout - minElectionTimeout) + minElectionTimeout;
    }

    public ScheduledFuture<?> scheduleElectionTimeout(long timeout) {
        if (scheduler == null) {
            return null;
        }
        long generation = ++electionTimerGeneration;
        return scheduler.scheduleOnce(() -> handleElectionTimeout(generation), Math.max(1L, timeout));
    }

    public void invalidateElectionTimeout() {
        electionTimerGeneration++;
    }

    public ScheduledFuture<?> electionTimeoutTask() {
        long timeout = randomElectionTimeout();
        if (node != null && node.isFollower()) {
            ((Follower) node.getRole()).setElectionDeadline(System.currentTimeMillis() + timeout);
        }
        return scheduleElectionTimeout(timeout);
    }

    private void handleElectionTimeout(long generation) {
        if (closed || generation != electionTimerGeneration) {
            return;
        }
        if (node.isLeader()) {
            logger.warn("current node[{}] role type is leader, ignore this process.", properties.getNodeId());
            return;
        }
        int currentTerm = node.getTerm();
        if (!cluster.isVoter(node.getSelfId())) {
            node.changeToFollower(currentTerm, null, null, 0, 0, 0L);
            return;
        }
        if (node.isFollower()) {
            Follower follower = (Follower) node.getRole();
            long remaining = follower.getElectionDeadline() - System.currentTimeMillis();
            if (remaining > 0) {
                follower.setScheduledFuture(scheduleElectionTimeout(remaining));
                return;
            }
        }
        if (node.isCandidate()) {
            startElection(currentTerm + 1);
        } else {
            String selfId = node.getSelfId();
            int oldCounts = cluster.inOldConfig(selfId) ? 1 : 0;
            int newCounts = cluster.inNewConfig(selfId) ? 1 : 0;
            if (cluster.hasVotingMajority(oldCounts, newCounts)) {
                startElection(currentTerm + 1);
                return;
            }
            node.changeToFollower(currentTerm, null, null, oldCounts, newCounts, 0L);
            PreVoteMessage preVoteMessage = PreVoteMessage.builder()
                    .lastLogTerm(dataManager.getTermOfLastLog())
                    .lastLogIndex(dataManager.getIndexOfLastLog())
                    .build();
            sendMessageToOthers(preVoteMessage);
        }
    }

    public void startElection(int term) {
        String selfId = node.getSelfId();
        if (!cluster.isVoter(selfId)) {
            return;
        }
        logger.debug("startElection in term[{}].", term);
        int oldVotes = cluster.inOldConfig(selfId) ? 1 : 0;
        int newVotes = cluster.inNewConfig(selfId) ? 1 : 0;
        node.changeToCandidate(term, oldVotes, newVotes);
        if (cluster.hasVotingMajority(oldVotes, newVotes)) {
            node.changeToLeader(term);
            return;
        }
        RequestVoteMessage requestVoteMessage = RequestVoteMessage.builder()
                .lastLogIndex(dataManager.getIndexOfLastLog())
                .lastLogTerm(dataManager.getTermOfLastLog())
                .term(term)
                .build();
        sendMessageToOthers(requestVoteMessage);
    }

    public ScheduledFuture<?> logReplicationTask(boolean newThreadExec) {
        if (closed || scheduler == null) {
            return null;
        }
        if (newThreadExec) {
            try {
                return scheduler.scheduleLogReplicationTask(this::doLogReplication);
            } catch (RejectedExecutionException e) {
                return null;
            }
        }
        doLogReplication();
        return null;
    }

    /**
     * Schedule a one-shot log replication after a short coalescing window.
     * Multiple SET commands arriving within the coalescing interval will be
     * batched into a single replication round, reducing network overhead.
     * <p>
     * Only one coalescing timer is active at a time. If a timer is already
     * scheduled, this call is a no-op — the pending logs will be picked up
     * when it fires.
     */
    public void scheduleLogReplicationCoalescing() {
        if (closed || scheduler == null || logReplicationScheduled) {
            return;
        }
        if (node.isLeader() && hasIdleVoterEndpoint()) {
            dataManager.flushLogMetadata();
            doLogReplication();
            return;
        }
        synchronized (this) {
            if (closed || scheduler == null || logReplicationScheduled) {
                return;
            }
            logReplicationScheduled = true;
            try {
                logReplicationScheduledFuture = scheduler.scheduleOnce(() -> {
                    logReplicationScheduled = false;
                    if (!closed) {
                        dataManager.flushLogMetadata();
                        if (node.isLeader()) {
                            doLogReplication();
                        }
                    }
                }, properties.getLogReplicationCoalesceInterval());
            } catch (RejectedExecutionException e) {
                logReplicationScheduled = false;
                logReplicationScheduledFuture = null;
            }
        }
    }

    public boolean canAcceptPendingCommand() {
        return pendingSetCommandMap.size() < properties.getMaxPendingSetCommands();
    }

    private boolean hasIdleVoterEndpoint() {
        if (cluster == null) {
            return false;
        }
        for (Endpoint endpoint : cluster.getAllEndpointExceptSelf()) {
            if (cluster.isVoter(endpoint.getNodeId()) && !endpoint.isReplicating()) {
                return true;
            }
        }
        return false;
    }

    private void doLogReplication() {
        if (!node.isLeader()) {
            return;
        }
        dataManager.flushLogMetadata();
        int currentTerm = node.getTerm();
        String selfId = node.getSelfId();
        int oldVotes = cluster.inOldConfig(selfId) ? 1 : 0;
        int newVotes = cluster.inNewConfig(selfId) ? 1 : 0;
        if (cluster.hasVotingMajority(oldVotes, newVotes)) {
            int lastIndex = dataManager.getIndexOfLastLog();
            if (canAdvanceCommitIndex(lastIndex, currentTerm)) {
                dataManager.advanceCommitIndex(lastIndex);
                advanceLastApplied(lastIndex);
            }
        }
        cluster.getAllEndpointExceptSelf().forEach(endpoint -> {
            // If the log is not being transmitted, the heartbeat detection information will be sent every time
            // the scheduled task is executed, otherwise the message will be sent only when a certain time has passed.
            // Doing so will cause a problem that the results of the slave processing log snapshot messages may not be
            // returned in time, causing the master to resend the last message because it does not receive a reply. If
            // the slave does not handle it, an unknown error will occur.
            if (!endpoint.isReplicating() || System.currentTimeMillis() - endpoint.getLastHeartBeat() >= properties
                    .getMinElectionTimeout()) {
                doLogReplication(endpoint, currentTerm);
            }
        });
    }

    public void doLogReplication(Endpoint endpoint, int currentTerm) {
        Message message = dataManager.createAppendLogEntriesMessage(currentTerm, endpoint, properties.getMaxTransferLogs());
        if (message == null) {
            // start snapshot replication
            message = dataManager
                    .createInstallSnapshotMessage(currentTerm, endpoint.getSnapshotOffset(), properties.getMaxTransferSize());
        }
        if (message == null) {
            // The leader may be compacting its first log while a follower is
            // catching up.  There is no valid snapshot to send yet; retry on
            // the next replication round instead of sending null (or an
            // empty 0_0 snapshot).
            endpoint.setReplicating(false);
            return;
        }
        sendMessage(message, endpoint);
        endpoint.setReplicating(true);
        endpoint.setLastHeartBeat(System.currentTimeMillis());
    }

    public void sendMessageToOthers(Message message) {
        cluster.getAllEndpointExceptSelf().stream()
                .filter(endpoint -> cluster.isVoter(endpoint.getNodeId()))
                .forEach(endpoint -> sendMessage(message, endpoint));
    }

    public void sendMessage(Message message, String nodeId) {
        if (cluster == null) {
            logger.warn("cannot send message[{}] before cluster is initialized", message);
            return;
        }
        Endpoint endpoint = leaderEndpoint != null && leaderEndpoint.getNodeId().equals(nodeId)
                && node.getRole() instanceof Follower follower && nodeId.equals(follower.getLeaderId())
                ? leaderEndpoint : cluster.find(nodeId);
        if (endpoint == null) {
            // Configuration changes and delayed election packets can race. A
            // response for a node that is no longer in the active config must
            // be discarded rather than taking down the core executor with an
            // NPE.
            logger.warn("cannot send message[{}] to unknown node[{}]", message, nodeId);
            return;
        }
        sendMessage(message, endpoint);
    }

    public void sendMessage(Message message, Endpoint endpoint) {
        if (message == null || endpoint == null || connector == null) {
            logger.warn("cannot send message[{}], endpoint or connector is unavailable", message);
            return;
        }
        message.setSourceId(node.getSelfId());
        connector.send(message, endpoint.getMetaData());
    }

    public void setProperty(String fieldName, Object value) {
        Field field;
        try {
            field = properties.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(properties, value);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            logger.error("fail to set property[filed={}, value={}], error detail is {}.", fieldName, value, e.getStackTrace());
        }
    }

    public void advanceLastApplied(int newCommitIndex) {
        int applied = stateMachine.getApplied();
        int lastIncludeIndex = dataManager.getLastIncludeIndex();
        if (applied < lastIncludeIndex) {
            applySnapshot(lastIncludeIndex);
            applied = lastIncludeIndex;
        }
        applyLogs(dataManager.range(applied + 1, newCommitIndex + 1));
        logger.debug("advanceLastApplied, newCommitIndex is {}.", newCommitIndex);
        if (dataManager.shouldGenerateSnapshot(properties.getSnapshotGenerateThreshold())) {
            generateSnapshot();
        }
    }

    private void generateSnapshot() {
        if (!stateMachine.startGenerating()) {
            // Perhaps the threshold for log snapshot generation should be appropriately increased
            logger.debug("There is currently an executing task, reject this operation.");
            return;
        }
        int applied = stateMachine.getApplied();
        Log lastLog = dataManager.getLog(applied);
        if (lastLog == null) {
            stateMachine.stopGenerating();
            logger.debug("skip snapshot because log indexed {} is unavailable.", applied);
            return;
        }
        try {
            subTaskExecutor.execute(new GenerateSnapshotTask(this, applied, lastLog.getTerm(), committedConfiguration));
        } catch (RejectedExecutionException e) {
            stateMachine.stopGenerating();
            logger.debug("the snapshot task queue is full, retry on the next commit.");
        }
    }

    /** Restore voting membership from the snapshot and the entire local log before elections. */
    public void recoverCommittedLogs() {
        int snapshotIndex = dataManager.getLastIncludeIndex();
        if (snapshotIndex > 0) {
            applySnapshot(snapshotIndex);
        } else {
            restoreConfigurationSuffix(snapshotIndex);
        }
        int commitIndex = dataManager.getCommitIndex();
        if (commitIndex > stateMachine.getApplied()) {
            advanceLastApplied(commitIndex);
        }
    }

    public boolean canAdvanceCommitIndex(int newCommitIndex, int term) {

        if (newCommitIndex <= dataManager.getCommitIndex()) {
            logger.debug("newCommitIndex[{}]<=commitIndex[{}], can not advance commitIndex", newCommitIndex, dataManager.getCommitIndex());
            return false;
        }
        Log log = dataManager.getLog(newCommitIndex);
        if (log == null) {
            logger.debug("not found a log for index[{}].", newCommitIndex);
            return false;
        }
        /*
            Raft 有一条强约束：
            1. Leader 不能主动提交任何不属于自己当前任期的日志条目。
            只能提交当前 Term 自己产生的日志。
            2. 但往期日志会被 “顺带提交”
            当 Leader 提交一条当前任期的日志时，
            Raft 会根据日志匹配特性，把这条日志之前所有已经复制到多数节点的旧任期日志，一并认定为 committed。
            3. 为什么要这么设计？
            为了保证 Leader Completeness 特性（Leader 完整性）：
            如果允许直接提交旧 Term 日志，可能出现旧日志被提交后又被覆盖的情况；
            只有通过当前 Term 日志 “带提交”，才能保证已提交的日志永远不会丢失、不会被回滚。
         */
        if (node.isLeader() && log.getTerm() != term) {
            logger.debug("Log[{}] is not term[{}], unmatched.", log, term);
            return false;
        }
        return true;
    }

    public void rememberLeaderEndpoint(String leaderId, int term) {
        if (leaderEndpoint != null && leaderEndpoint.getNodeId().equals(leaderId) && term == leaderEndpointTerm) {
            return;
        }
        Endpoint sender = cluster.find(leaderId);
        if (sender != null) {
            // A snapshot or log prefix can describe a configuration that predates its sender.
            leaderEndpoint = new Endpoint(sender.getMetaData());
            leaderEndpointTerm = term;
        }
    }

    public void applySnapshot(int lastIncludeIndex) {
        ByteBuffer byteBuffer = dataManager.getSnapshotData();
        try {
            Log snapshotConfiguration = Snapshot.readConfiguration(byteBuffer, lastIncludeIndex);
            if (cluster != null) {
                // An incoming snapshot can replace the local log suffix.
                restoreCommittedConfiguration(snapshotConfiguration == null
                        ? committedConfiguration : snapshotConfiguration);
                restoreConfigurationSuffix(lastIncludeIndex);
            }
            if (stateMachine.getApplied() < lastIncludeIndex) {
                stateMachine.applySnapshotData(byteBuffer.slice(), lastIncludeIndex);
            }
            discardPendingCommandsThrough(lastIncludeIndex);
        } finally {
            byteBufferPool.recycle(byteBuffer);
        }
    }

    private void restoreCommittedConfiguration(Log configuration) {
        jointConfigurationIndex = 0;
        newConfigurationIndex = 0;
        if (configuration.getType() == Log.OLD_NEW) {
            installConfiguration(configuration);
        } else {
            NewConfig stable = cluster.createNewConfig(configuration.getCommand());
            List<EndpointMetaData> members = Optional.ofNullable(stable.getNewConfigs()).orElse(Collections.emptyList());
            cluster.replaceOldConfig(Set.copyOf(members));
            cluster.clearNewConfig();
            cluster.setPhase(Phase.STABLE);
        }
        committedConfiguration = configuration;
    }

    private void restoreConfigurationSuffix(int snapshotIndex) {
        int lastIndex = dataManager.getIndexOfLastLog();
        int from = snapshotIndex + 1;
        while (from <= lastIndex) {
            int to = from + Math.min(CONFIGURATION_RESTORE_BATCH_SIZE, lastIndex - from + 1);
            for (Log log : dataManager.range(from, to)) {
                installConfiguration(log);
            }
            from = to;
        }
        completeCommittedConfiguration();
    }

    public void applyLogs(List<Log> logs) {
        if (cluster != null) {
            completeCommittedConfiguration();
        }
        for (Log log : Optional.ofNullable(logs).orElse(Collections.emptyList())) {
            if (cluster != null && (log.getType() == Log.OLD_NEW || log.getType() == Log.NEW)) {
                committedConfiguration = log;
            }
            applyLog(log);
        }
        if (cluster != null) {
            advanceMembershipChange();
        }
    }

    private void completeCommittedConfiguration() {
        if (currentPhase() == Phase.NEW && newConfigurationIndex <= dataManager.getCommitIndex()) {
            enterStablePhase();
            jointConfigurationIndex = 0;
            newConfigurationIndex = 0;
        }
    }

    /**
     * Calculate the new commitIndex based on the current phase of the cluster: 1. If the cluster is in the STABLE phase, only the
     * majority of nodes in oldConfig need to agree to submit the log. 2. If the cluster is in the NEW phase, only the majority of
     * nodes in newConfig need to agree to submit the log. 3. If the cluster is in the OLD_NEW phase, you need to agree to the
     * majority of nodes in newConfig and oldConfig before you can submit the log
     *
     * @return index needed to be committed
     */
    public int getNewCommitIndex() {
        int lastIndex = dataManager.getIndexOfLastLog();
        return switch (currentPhase()) {
            case STABLE, SYNCING -> Math.min(lastIndex, cluster.getNewCommitIndexFromOldConfig());
            case OLD_NEW -> Math.min(lastIndex, Math.min(cluster.getNewCommitIndexFromOldConfig(),
                    cluster.getNewCommitIndexFromNewConfig()));
            case NEW -> Math.min(lastIndex, cluster.getNewCommitIndexFromNewConfig());
        };
    }

    public Endpoint getEndpoint(String nodeId) {
        return cluster.find(nodeId);
    }

    public boolean syncingPhaseCompleted(String nodeId) {
        return Phase.SYNCING == cluster.getPhase() && isSyncingNode(nodeId) && synHasComplete();
    }

    public boolean isSyncingNode(String nodeId) {
        Phase phase = currentPhase();
        if (phase != Phase.SYNCING) {
            throw new UnsupportedOperationException(String.format(ErrorMessage.NOT_SYNCING_PHASE, phase));
        }
        boolean res = cluster.inNewConfig(nodeId) && !cluster.inOldConfig(nodeId);
        if (res) {
            logger.info("{} is syncing node", nodeId);
        }
        return res;
    }

    /**
     * The SYNCING phase is added based on the original joint consensus. The task of this phase is to synchronize the logs of the
     * newly added nodes. Only after the synchronization is completed can the OLD_NEW phase be entered. Therefore, this phase can
     * be skipped directly if there is no new node. Only when all the newly added nodes have copied the expected set log (index =
     * logSynCompleteState) is the synchronization completed.
     *
     * @return Is it done
     */
    public boolean synHasComplete() {
        Phase phase = currentPhase();
        if (phase != Phase.SYNCING) {
            throw new UnsupportedOperationException(String.format(ErrorMessage.NOT_SYNCING_PHASE, phase));
        }
        return cluster.syncingCompleted();
    }

    public Phase currentPhase() {
        return cluster.getPhase();
    }

    public void enterSyncingPhase() {
        Phase phase = currentPhase();
        if (phase != Phase.STABLE) {
            logger.warn("current phase[{}] is not STABLE.", phase);
            return;
        }
        int logSynCompleteState = getNewCommitIndex();
        cluster.setLogSynCompleteState(logSynCompleteState);
        logger.info("logSynCompleteState is {}", logSynCompleteState);
        cluster.setPhase(Phase.SYNCING);
        logger.info("enter SYNCING phase");

        cluster.getAllEndpointExceptSelf().parallelStream().forEach(endpoint -> {
            if (cluster.inNewConfig(endpoint.getNodeId())) {
                SyncingCommand syncingCommand = SyncingCommand.builder().id(UUID.randomUUID().toString())
                        .leaderMetaData(cluster.find(node.getSelfId()).getMetaData())
                        .followerMetaData(endpoint.getMetaData())
                        .term(node.getTerm()).build();
                connector.send(syncingCommand, endpoint.getMetaData());
            }
        });
    }

    public void cancelUnloggedMembershipChange() {
        if (currentPhase() == Phase.SYNCING) {
            cluster.clearNewConfig();
            cluster.setPhase(Phase.STABLE);
            failClusterChangeTask(ErrorMessage.CLUSTER_CHANGE_CANCELLED);
        }
    }

    /** Start joint consensus after the new members have caught up. */
    public void enterOldNewPhase() {
        Phase phase = currentPhase();
        if (node.isLeader() && (phase == Phase.STABLE || phase == Phase.SYNCING)) {
            pendingLog(Log.OLD_NEW, cluster.getOldNewConfigBytes());
        }
    }

    /** Used both on election and when the commit index advances. */
    public void advanceMembershipChange() {
        if (node.isLeader() && currentPhase() == Phase.OLD_NEW
                && jointConfigurationIndex > 0 && jointConfigurationIndex <= dataManager.getCommitIndex()) {
            pendingLog(Log.NEW, cluster.getNewConfigBytes());
        }
    }

    private void enterStablePhase() {
        cluster.exchangeConfig();
        cluster.setPhase(Phase.STABLE);
        if (node.isLeader() && !cluster.inOldConfig(node.getSelfId())) {
            node.changeToFollower(node.getTerm(), null, null, 0, 0, 0L);
        }
    }

    public void updateConfigurationAfterAppend(int firstChangedIndex, List<Log> entries) {
        if (jointConfigurationIndex >= firstChangedIndex) {
            cluster.clearNewConfig();
            cluster.setPhase(Phase.STABLE);
            jointConfigurationIndex = 0;
            newConfigurationIndex = 0;
            failClusterChangeTask(ErrorMessage.CLUSTER_CHANGE_CANCELLED);
        } else if (newConfigurationIndex >= firstChangedIndex) {
            newConfigurationIndex = 0;
            cluster.setPhase(Phase.OLD_NEW);
        }
        for (Log entry : entries) {
            if (entry.getIndex() >= firstChangedIndex) {
                installConfiguration(entry);
            }
        }
    }

    private void installConfiguration(Log log) {
        if (log.getType() == Log.OLD_NEW) {
            OldNewConfig joint = cluster.createOldNewConfig(log.getCommand());
            cluster.replaceOldConfig(joint.getOldConfigs());
            updateNewConfig(joint.getNewConfigs());
            jointConfigurationIndex = log.getIndex();
            newConfigurationIndex = 0;
            cluster.setPhase(Phase.OLD_NEW);
        } else if (log.getType() == Log.NEW) {
            NewConfig config = cluster.createNewConfig(log.getCommand());
            updateNewConfig(Set.copyOf(config.getNewConfigs()));
            newConfigurationIndex = log.getIndex();
            cluster.setPhase(Phase.NEW);
        }
    }

    public boolean updateNewConfig(Set<EndpointMetaData> metaData) {
        AtomicInteger count = new AtomicInteger();
        Map<String, Endpoint> newConfigMap = new HashMap<>();
        Map<String, Endpoint> previousConfigMap = cluster.getNewConfigMap();
        metaData.forEach(endpointMetaData -> {
            String nodeId = endpointMetaData.getNodeId();
            Endpoint oldEndpoint = cluster.findFromOldConfig(nodeId);
            Endpoint endpoint = previousConfigMap.get(nodeId);
            if (oldEndpoint == null) {
                count.getAndIncrement();
            } else if (oldEndpoint.getMetaData().toString().equals(endpointMetaData.toString())) {
                endpoint = oldEndpoint;
            }
            if (endpoint == null || !endpoint.getMetaData().toString().equals(endpointMetaData.toString())) {
                endpoint = new Endpoint(endpointMetaData);
                endpoint.resetReplicationState(dataManager.getLastIncludeIndex(), dataManager.getNextIndex());
            }
            newConfigMap.put(endpointMetaData.getNodeId(), endpoint);
        });
        cluster.setNewConfigMap(newConfigMap);
        logger.debug("updateNewConfigMap {}", metaData);
        return count.get() == 0;
    }

    public void applyLog(Log log) {
        if (log.getIndex() <= stateMachine.getApplied()) {
            return;
        }
        int type = log.getType();
        if (type == Log.SET) {
            replySetResult(log);
        } else if (type == Log.NEW) {
            replyClusterChangeResult();
        } else {
            logger.debug("log[{}] can not be applied, skip.", log);
        }
        replyGetResult(log.getIndex());
        stateMachine.setApplied(log.getIndex());
    }

    private void replyClusterChangeResult() {
        if (clusterChangeCommand != null) {
            String id = clusterChangeCommand.getId();
            channelPool.reply(id, ClusterChangeResultCommand.builder().id(id).done(true).build());
            clusterChangeCommand = null;
        }
    }

    private void replySetResult(Log log) {
        KeyValuePair keyValuePair = dataManager.getCachedKeyValuePair(log);
        if (keyValuePair == null) {
            byte[] command = log.getCommand();
            keyValuePair = kvEntrySerializer.deserialize(command, command.length);
        }
        stateMachine.set(keyValuePair.getKey(), keyValuePair.getValue());
        // The reply is correlated with the request that created this index,
        // but the state that is applied always comes from the committed log
        // entry.  A leader that lost an uncommitted entry may still hold the
        // request in the pending map while the index carries another command.
        SetCommand setCmd = pendingSetCommandMap.remove(log.getIndex());
        if (setCmd == null || setCmd.getId() == null) {
            return;
        }
        String requestId = setCmd.getId();
        channelPool.reply(requestId, SetResultCommand.builder().id(requestId).result(true).build());
    }

    private void replyGetResult(int index) {
        List<GetCommand> commands = pendingGetCommandMap.get(index);
        if (commands == null) {
            return;
        }
        List<GetCommand> remaining = new ArrayList<>();
        for (GetCommand cmd : commands) {
            ReadRequest request = pendingReads.get(cmd.getId());
            if (request == null || request.confirmed) {
                pendingReads.remove(cmd.getId());
                channelPool.reply(cmd.getId(), GetResultCommand.builder().id(cmd.getId())
                        .value(stateMachine.get(cmd.getKey())).build());
            } else {
                remaining.add(cmd);
            }
        }
        if (remaining.isEmpty()) {
            pendingGetCommandMap.remove(index);
        } else {
            pendingGetCommandMap.put(index, remaining);
        }
    }

    public void replyGetResult(GetCommand cmd) {
        channelPool.reply(cmd.getId(), GetResultCommand.builder().id(cmd.getId()).value(stateMachine.get(cmd.getKey())).build());
    }

    public void replyGetClusterInfoResult(String requestId) {
        RunMode mode = node.getMode();
        String leaderId = node.isLeader() ? node.getSelfId() : null;
        if (!node.isLeader() && node.isFollower()) {
            leaderId = ((Follower) node.getRole()).getLeaderId();
        }
        GetClusterInfoResultCommand respCommand = GetClusterInfoResultCommand.builder()
                .id(requestId)
                .leader(leaderId)
                .mode(mode.toString())
                .size(stateMachine.getPairs())
                .build();
        if (mode == RunMode.CLUSTER) {
            respCommand.setPhase(cluster.getPhase().toString());
            respCommand.setNewConfig(cluster.getNewConfigStr());
            respCommand.setOldConfig(cluster.getOldConfigStr());
        }
        channelPool.reply(requestId, respCommand);
    }

    public void addGetTasks(int index, GetCommand cmd) {
        if (index > stateMachine.getApplied()) {
            List<GetCommand> getCommands = pendingGetCommandMap.computeIfAbsent(index, k -> new ArrayList<>());
            getCommands.add(cmd);
        } else {
            channelPool
                    .reply(cmd.getId(), GetResultCommand.builder().id(cmd.getId()).value(stateMachine.get(cmd.getKey())).build());
        }
    }

    /**
     * Register a linearizable read.  The leader must receive an AppendEntries
     * response from a quorum after the probe round carrying this request was
     * sent before the local value can be returned.  Reads arriving while a
     * probe round is in flight are grouped into the next round.
     */
    public void registerRead(GetCommand command) {
        int term = node.getTerm();
        int index = dataManager.getNextIndex() - 1;
        ReadRequest request = new ReadRequest(command, index, term, 0);
        pendingReads.put(command.getId(), request);
        pendingGetCommandMap.computeIfAbsent(index, key -> new ArrayList<>()).add(command);
        if (pendingReadBatch == null) {
            pendingReadBatch = new ReadBatch();
        }
        pendingReadBatch.requests.add(request);
        dispatchReadBatch();
    }

    private void dispatchReadBatch() {
        if (closed || cluster == null || !node.isLeader()
                || inFlightReadBatch != null || pendingReadBatch == null
                || pendingReadBatch.requests.isEmpty()) {
            return;
        }
        ReadBatch batch = pendingReadBatch;
        pendingReadBatch = null;
        batch.round = ++readRoundCounter;
        batch.term = node.getTerm();
        for (ReadRequest request : batch.requests) {
            request.round = batch.round;
            request.term = batch.term;
        }
        inFlightReadBatch = batch;
        sendReadProbe(batch.round, batch.term);
        scheduleReadProbeRetry(batch);
    }

    private long readProbeRetryTimeoutMillis() {
        return Math.max(20L, Math.min(1000L, properties.getMinElectionTimeout() / 2L));
    }

    private void scheduleReadProbeRetry(ReadBatch batch) {
        if (closed || scheduler == null) {
            return;
        }
        try {
            readProbeRetryFuture = scheduler.scheduleOnce(
                    () -> retryReadProbe(batch), readProbeRetryTimeoutMillis());
        } catch (RejectedExecutionException e) {
            readProbeRetryFuture = null;
        }
    }

    private void retryReadProbe(ReadBatch batch) {
        if (closed || !node.isLeader() || batch != inFlightReadBatch) {
            return;
        }
        if (batch.term != node.getTerm()) {
            clearInFlightReadBatch();
            return;
        }
        sendReadProbe(batch.round, batch.term);
        scheduleReadProbeRetry(batch);
    }

    private void clearInFlightReadBatch() {
        inFlightReadBatch = null;
        if (readProbeRetryFuture != null) {
            readProbeRetryFuture.cancel(false);
            readProbeRetryFuture = null;
        }
    }

    private void sendReadProbe(int round, int term) {
        for (Endpoint endpoint : cluster.getAllEndpointExceptSelf()) {
            if (!cluster.isVoter(endpoint.getNodeId())) {
                continue;
            }
            AppendLogEntriesMessage probe = AppendLogEntriesMessage.builder()
                    .term(term)
                    .leaderCommitIndex(dataManager.getCommitIndex())
                    .matchComplete(true)
                    .preLogIndex(dataManager.getIndexOfLastLog())
                    .preLogTerm(0)
                    .readRound(round)
                    .build();
            sendMessage(probe, endpoint);
        }
    }

    public void tryConfirmReads() {
        if (closed || !node.isLeader() || inFlightReadBatch == null) {
            return;
        }
        ReadBatch batch = inFlightReadBatch;
        int currentTerm = node.getTerm();
        if (batch.term != currentTerm) {
            clearInFlightReadBatch();
            return;
        }
        if (!cluster.hasReplicationQuorum(endpoint -> endpoint.getLastReadRound() >= batch.round)) {
            return;
        }
        clearInFlightReadBatch();
        Set<Integer> replyIndexes = new java.util.HashSet<>();
        int applied = stateMachine.getApplied();
        for (ReadRequest request : batch.requests) {
            if (request.removed || request.term != currentTerm) {
                continue;
            }
            request.confirmed = true;
            if (applied >= request.index) {
                replyIndexes.add(request.index);
            }
        }
        replyIndexes.forEach(this::replyGetResult);
        dispatchReadBatch();
    }

    public void failUnconfirmedReads() {
        clearInFlightReadBatch();
        pendingReadBatch = null;
        List<ReadRequest> failed = new ArrayList<>();
        for (ReadRequest request : pendingReads.values()) {
            if (!request.confirmed && !request.removed) {
                failed.add(request);
            }
        }
        for (ReadRequest request : failed) {
            removePendingRead(request);
            replyRequestFailed(request.command.getId(), ErrorMessage.LOG_ENTRY_TRUNCATED);
        }
    }

    private void removePendingRead(ReadRequest request) {
        request.removed = true;
        pendingReads.remove(request.command.getId());
        List<GetCommand> commands = pendingGetCommandMap.get(request.index);
        if (commands != null) {
            commands.remove(request.command);
            if (commands.isEmpty()) {
                pendingGetCommandMap.remove(request.index);
            }
        }
    }

    public boolean setCurrentClusterChangeTask(ClusterChangeCommand command) {
        if (clusterChangeCommand != null) {
            logger.info("clusterChangeCommand is not null");
            return false;
        }
        clusterChangeCommand = command;
        logger.info("update clusterChangeCommand success.");
        return true;
    }

    public void removeClusterChangeTask() {
        clusterChangeCommand = null;
    }

    /**
     * Drop the in-flight membership change and answer the client that issued
     * it.  The change has not reached the log, so no result will ever be
     * produced for it; without an explicit failure the client can only wait
     * for its request to time out.
     */
    private void failClusterChangeTask(String message) {
        ClusterChangeCommand task = clusterChangeCommand;
        clusterChangeCommand = null;
        if (task == null || task.getId() == null) {
            return;
        }
        channelPool.reply(task.getId(),
                RequestFailedCommand.builder().id(task.getId()).failedMessage(message).build());
    }

    public int pendingLog(int type, byte[] cmd) {
        Log log = LogFactory.createEntry(type, node.getTerm(), 0, cmd);
        int index = dataManager.pendingLog(log);
        if (cluster != null) {
            installConfiguration(log);
        }
        return index;
    }

    public int pendingSetLog(SetCommand setCommand, boolean deferMetadata) {
        KeyValuePair keyValuePair = setCommand.getKeyValuePair();
        byte[] command = kvEntrySerializer.serialize(keyValuePair);
        Log log = LogFactory.createEntry(Log.SET, node.getTerm(), 0, command);
        int index = deferMetadata
                ? dataManager.pendingLogDeferred(log, keyValuePair)
                : dataManager.pendingLog(log, keyValuePair);
        if (cluster != null) {
            installConfiguration(log);
        }
        return index;
    }

    public void flushLogFileMetadata() {
        dataManager.flushLogMetadata();
    }

    public void addPendingCommand(int index, SetCommand cmd) {
        pendingSetCommandMap.put(index, cmd);
    }

    /**
     * Fail every request that waits for a log index at or after {@code fromIndex}.
     *
     * <p>The caller is about to replace that suffix with entries from another
     * leader, so the original command will never be applied.  Keeping the
     * request registered would reply with another command's result and hold
     * the pending-request budget after the client has gone.</p>
     */
    public void discardPendingCommands(int fromIndex) {
        discardPendingCommands(index -> index >= fromIndex);
    }

    /**
     * Fail requests whose log index is already covered by a snapshot.  Their
     * commands can no longer be applied or answered from the live log.
     */
    public void discardPendingCommandsThrough(int lastIncludeIndex) {
        discardPendingCommands(index -> index <= lastIncludeIndex);
    }

    private void discardPendingCommands(IntPredicate matches) {
        List<Integer> setIndexes = new ArrayList<>();
        for (Integer index : pendingSetCommandMap.keySet()) {
            if (matches.test(index)) {
                setIndexes.add(index);
            }
        }
        for (Integer index : setIndexes) {
            SetCommand cmd = pendingSetCommandMap.remove(index);
            replyRequestFailed(cmd.getId(), ErrorMessage.LOG_ENTRY_TRUNCATED);
        }
        List<Integer> getIndexes = new ArrayList<>();
        for (Integer index : pendingGetCommandMap.keySet()) {
            if (matches.test(index)) {
                getIndexes.add(index);
            }
        }
        for (Integer index : getIndexes) {
            for (GetCommand cmd : pendingGetCommandMap.remove(index)) {
                pendingReads.remove(cmd.getId());
                replyRequestFailed(cmd.getId(), ErrorMessage.LOG_ENTRY_TRUNCATED);
            }
        }
    }

    private void replyRequestFailed(String requestId, String message) {
        if (requestId == null) {
            return;
        }
        channelPool.reply(requestId,
                RequestFailedCommand.builder().id(requestId).failedMessage(message).build());
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        logReplicationScheduled = false;
        if (logReplicationScheduledFuture != null) {
            logReplicationScheduledFuture.cancel(false);
        }
        if (readProbeRetryFuture != null) {
            readProbeRetryFuture.cancel(false);
            readProbeRetryFuture = null;
        }
        if (scheduler != null) {
            scheduler.close();
        }
        channelPool.close();
        // Let in-flight snapshot/file tasks finish before closing their
        // channels.  Interrupting FileChannel.force() during teardown causes
        // noisy ClosedByInterruptException and can leave metadata half-swapped.
        subTaskExecutor.shutdown();
        executor.shutdown();
        awaitTermination(subTaskExecutor);
        awaitTermination(executor);
        if (!subTaskExecutor.isTerminated()) {
            subTaskExecutor.shutdownNow();
        }
        if (!executor.isTerminated()) {
            executor.shutdownNow();
        }
        if (boss != null) {
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
        if (worker != null) {
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
        dataManager.close();
    }

    private void awaitTermination(ThreadPoolExecutor pool) {
        try {
            pool.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class ReadBatch {
        private final List<ReadRequest> requests = new ArrayList<>();
        private int round;
        private int term;
    }

    private static final class ReadRequest {
        private final GetCommand command;
        private final int index;
        private int term;
        private int round;
        private boolean confirmed;
        private boolean removed;

        private ReadRequest(GetCommand command, int index, int term, int round) {
            this.command = command;
            this.index = index;
            this.term = term;
            this.round = round;
        }
    }

}
