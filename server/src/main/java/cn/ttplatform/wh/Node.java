package cn.ttplatform.wh;

import cn.ttplatform.wh.config.RunMode;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.exception.OperateFileException;
import cn.ttplatform.wh.group.Connector;
import cn.ttplatform.wh.role.*;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

import java.util.Objects;
import java.util.concurrent.ScheduledFuture;

import static cn.ttplatform.wh.data.FileConstant.*;
import static java.nio.file.StandardOpenOption.*;

/**
 * @author : wang hao
 * @date :  2020/8/15 23:16
 **/
@Getter
@Setter
@Slf4j
public class Node {

    private String selfId;
    private Role role;
    private RunMode mode;
    private final RoleCache roleCache;
    private final ServerProperties properties;
    private final GlobalContext context;
    private final NodeState nodeState;
    private volatile boolean start;
    private final Server server;

    public Node(ServerProperties properties) {
        properties.validate();
        this.properties = properties;
        this.selfId = properties.getNodeId();
        this.mode = properties.getMode();
        this.roleCache = new RoleCache();
        this.context = new GlobalContext(this);
        this.nodeState = new NodeState();
        this.server = new Server(context);
    }

    public synchronized void start() {
        if (start) {
            return;
        }
        try {
            if (mode == RunMode.SINGLETON) {
                startInSingleMode();
            } else {
                startInClusterMode();
            }
        } catch (RuntimeException e) {
            start = false;
            throw e;
        }
    }

    public synchronized void stop() {
        if (start) {
            start = false;
            if (role != null) {
                role.cancelTask();
            }
            server.stop();
            nodeState.close();
            context.close();
        }
    }

    private void startInSingleMode() {
        int term = nodeState.getCurrentTerm() + 1;
        this.role = Leader.builder().term(term).build();
        int index = context.pendingLog(Log.NO_OP_TYPE, new byte[0]);
        if (context.canAdvanceCommitIndex(index, term)) {
            context.getDataManager().advanceCommitIndex(index);
            context.advanceLastApplied(index);
        }
        start = true;
        this.server.listen();
        log.info("mode is singleton");
    }

    private void startInClusterMode() {
        Connector connector = context.enableClusterComponent();
        Follower follower = Follower.builder()
                .term(nodeState.getCurrentTerm())
                .voteTo(nodeState.getVoteTo())
                .preVoteCounts(1)
                .build();
        this.role = follower;
        context.recoverCommittedLogs();
        start = true;
        follower.setScheduledFuture(context.electionTimeoutTask());
        context.listenClusterConnector(connector);
        this.server.listen();
        log.info("mode is cluster");
    }

    public int getTerm() {
        return role.getTerm();
    }

    /**
     * The vote recorded for the current term on disk.  Exposed so callers can
     * distinguish the durable election record from the in-memory role.
     */
    public String getPersistedVoteTo() {
        return nodeState.getVoteTo();
    }

    public boolean isLeader() {
        return role instanceof Leader;
    }

    public boolean isFollower() {
        return role instanceof Follower;
    }

    public boolean isCandidate() {
        return role instanceof Candidate;
    }

    private int getVoteCounts(int oldVoteCounts, int newVoteCounts) {
        switch (context.getCluster().getPhase()) {
            case NEW:
                return newVoteCounts << 16;
            case OLD_NEW:
                return oldVoteCounts | (newVoteCounts << 16);
            default:
                return oldVoteCounts;
        }
    }

    public void changeToFollower(int term, String leaderId, String voteTo, int oldVoteCounts, int newVoteCounts,
                                 long lastHeartBeat) {
        if (!start || context.isClosed()) {
            return;
        }
        if (isLeader()) {
            context.flushLogFileMetadata();
            context.cancelUnloggedMembershipChange();
            context.failUnconfirmedReads();
        }
        int voteCounts = getVoteCounts(oldVoteCounts, newVoteCounts);
        // Within one term a follower must keep the vote it already granted.
        // Clearing it here (or losing it across a restart) lets the same term
        // grant a second vote to a different candidate.
        String nextVoteTo = voteTo;
        if (nextVoteTo == null && term == role.getTerm()) {
            nextVoteTo = nodeState.getVoteTo();
        }
        persistNodeState(term, nextVoteTo);
        if (role.getType() == RoleType.FOLLOWER) {
            Follower current = (Follower) role;
            if (lastHeartBeat > 0 && current.getTerm() == term
                    && Objects.equals(current.getLeaderId(), leaderId)) {
                current.setVoteTo(nextVoteTo);
                current.setPreVoteCounts(voteCounts);
                current.setLastHeartBeat(lastHeartBeat);
                current.setElectionDeadline(lastHeartBeat + context.randomElectionTimeout());
                ScheduledFuture<?> electionTask = current.getScheduledFuture();
                if (electionTask == null || electionTask.isDone() || electionTask.isCancelled()) {
                    long delay = Math.max(1L, current.getElectionDeadline() - System.currentTimeMillis());
                    current.setScheduledFuture(context.scheduleElectionTimeout(delay));
                }
                return;
            }
        }
        Follower follower;
        if (role.getType() != RoleType.FOLLOWER) {
            roleCache.recycle(role);
            follower = roleCache.getFollower();
        } else {
            follower = (Follower) role;
            role.cancelTask();
        }
        follower.setTerm(term);
        long electionDelay = context.randomElectionTimeout();
        follower.setElectionDeadline(System.currentTimeMillis() + electionDelay);
        follower.setScheduledFuture(context.scheduleElectionTimeout(electionDelay));
        follower.setLeaderId(leaderId);
        follower.setPreVoteCounts(voteCounts);
        follower.setVoteTo(nextVoteTo);
        follower.setLastHeartBeat(lastHeartBeat);
        this.role = follower;
        log.info("node[{}] become follower in term[{}], leaderId[{}]", selfId, term, leaderId);
    }

    /**
     * Write {@code term} and {@code voteTo} before the new role becomes
     * visible.  Both fields form one election record, so a restart must never
     * observe a term without the vote that was granted in it.
     */
    private void persistNodeState(int term, String voteTo) {
        boolean termChanged = term != nodeState.getCurrentTerm();
        if (!termChanged && Objects.equals(voteTo, nodeState.getVoteTo())) {
            return;
        }
        nodeState.setState(term, voteTo);
    }

    public void changeToCandidate(int term, int oldVoteCounts, int newVoteCounts) {
        if (!start || context.isClosed()) {
            return;
        }
        int voteCounts = getVoteCounts(oldVoteCounts, newVoteCounts);
        persistNodeState(term, selfId);
        Candidate candidate;
        if (role.getType() != RoleType.CANDIDATE) {
            roleCache.recycle(role);
            candidate = roleCache.getCandidate();

        } else {
            candidate = (Candidate) role;
            candidate.cancelTask();
        }
        candidate.setTerm(term);
        candidate.setScheduledFuture(context.electionTimeoutTask());
        candidate.setVoteCounts(voteCounts);
        this.role = candidate;
        log.info("node[{}] become candidate in term[{}]", selfId, term);
    }

    public void changeToLeader(int term) {
        if (!start || context.isClosed()) {
            return;
        }
        persistNodeState(term, selfId);
        Leader leader;
        if (role.getType() != RoleType.LEADER) {
            roleCache.recycle(role);
            leader = roleCache.getLeader();
        } else {
            leader = (Leader) role;
            leader.cancelTask();
        }
        leader.setTerm(term);
        this.role = leader;
        context.invalidateElectionTimeout();
        int index = context.pendingLog(Log.NO_OP_TYPE, new byte[0]);
        context.getCluster().resetReplicationStates(context.getDataManager().getLastIncludeIndex() + 1, index);
        context.advanceMembershipChange();
        leader.setScheduledFuture(context.logReplicationTask(true));
        if (log.isInfoEnabled()) {
            log.info("node[{}] become leader in term[{}]", selfId, term);
            log.info("reset all node replication state with nextIndex[{}]", index);
            log.info("pending first no op log in this term, then start log replicating");
        }
    }

    class NodeState {

        private static final int SIZE_POSITION = 0;
        private static final int TERM_POSITION = 4;
        private static final int VOTE_TO_POSITION = 8;
        private final MappedByteBuffer mappedByteBuffer;
        private int spaceSize;
        private int term;
        private String voteTo;

        public NodeState() {
            File stateFile = new File(properties.getBase(), METADATA_FILE_NAME);
            try (FileChannel fileChannel = FileChannel.open(stateFile.toPath(), READ, WRITE, CREATE, DSYNC)) {
                this.mappedByteBuffer = fileChannel.map(FileChannel.MapMode.READ_WRITE, NODE_STATE_SPACE_POSITION,
                        NODE_STATE_SPACE_SIZE);
                this.spaceSize = mappedByteBuffer.getInt();
                if (spaceSize < 0 || spaceSize > NODE_STATE_SPACE_SIZE) {
                    throw new OperateFileException("invalid node state space size: " + spaceSize);
                }
                if (spaceSize < VOTE_TO_POSITION) {
                    updateSpaceSize(VOTE_TO_POSITION - spaceSize);
                }
                this.term = mappedByteBuffer.getInt(TERM_POSITION);
                if (term < 0) {
                    throw new OperateFileException("invalid node state term: " + term);
                }
                this.voteTo = getVoteTo();
            } catch (IOException e) {
                throw new OperateFileException(
                        String.format("failed to map a memory region[%d,%d].", 0, NODE_STATE_SPACE_SIZE - 1), e);
            }

        }

        private void updateSpaceSize(int increment) {
            if (increment == 0) {
                return;
            }
            spaceSize += increment;
            mappedByteBuffer.putInt(SIZE_POSITION, spaceSize);
        }

        /**
         * Write {@code term} into file, memory etc.
         *
         * @param term Current node's term
         */
        public void setCurrentTerm(int term) {
            writeTermAndVote(term, getVoteTo());
        }

        /**
         * Get term from file, memory etc, when node restart
         *
         * @return currentTerm
         */
        public int getCurrentTerm() {
            if (term != 0) {
                return term;
            }
            term = mappedByteBuffer.getInt(TERM_POSITION);
            return term;
        }

        /**
         * if node's role is {@link Follower} then it's {@code voteTo} should be recorded， otherwise there may be a problem of
         * repeating voting.
         *
         * @param voteTo the node id that vote for
         */
        public void setVoteTo(String voteTo) {
            writeTermAndVote(getCurrentTerm(), voteTo);
        }

        public void setState(int term, String voteTo) {
            writeTermAndVote(term, voteTo);
        }

        private void writeTermAndVote(int newTerm, String voteTo) {
            byte[] voteToBytes = voteTo == null || voteTo.isEmpty()
                    ? new byte[0] : voteTo.getBytes(StandardCharsets.UTF_8);
            if (voteToBytes.length > NODE_STATE_SPACE_SIZE - VOTE_TO_POSITION) {
                throw new IllegalArgumentException("the length of node id can not be greater than 120 bytes.");
            }
            int oldVoteLength = Math.max(0, spaceSize - VOTE_TO_POSITION);
            for (int index = voteToBytes.length; index < oldVoteLength; index++) {
                mappedByteBuffer.put(VOTE_TO_POSITION + index, (byte) 0);
            }
            mappedByteBuffer.putInt(TERM_POSITION, newTerm);
            if (voteToBytes.length > 0) {
                mappedByteBuffer.position(VOTE_TO_POSITION);
                mappedByteBuffer.put(voteToBytes);
            }
            int newSpaceSize = VOTE_TO_POSITION + voteToBytes.length;
            mappedByteBuffer.putInt(SIZE_POSITION, newSpaceSize);
            mappedByteBuffer.force();
            this.spaceSize = newSpaceSize;
            this.term = newTerm;
            this.voteTo = voteToBytes.length == 0 ? null : voteTo;
        }

        /**
         * Get {@code voteTo} from file, memory etc, when node restart
         *
         * @return the node id that vote for, null when no vote was recorded
         */
        public String getVoteTo() {
            if (voteTo != null) {
                return voteTo;
            }
            if (spaceSize <= VOTE_TO_POSITION) {
                return null;
            }
            byte[] voteToBytes = new byte[spaceSize - VOTE_TO_POSITION];
            mappedByteBuffer.position(VOTE_TO_POSITION);
            mappedByteBuffer.get(voteToBytes);
            int length = voteToBytes.length;
            while (length > 0 && voteToBytes[length - 1] == 0) {
                length--;
            }
            String recorded = new String(voteToBytes, 0, length, StandardCharsets.UTF_8);
            voteTo = recorded.isEmpty() ? null : recorded;
            return voteTo;
        }

        public void close() {
            mappedByteBuffer.force();
        }
    }
}
