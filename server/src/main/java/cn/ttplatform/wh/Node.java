package cn.ttplatform.wh;

import cn.ttplatform.wh.config.RunMode;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.exception.OperateFileException;
import cn.ttplatform.wh.role.*;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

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
    private boolean start;
    private final Server server;

    public Node(ServerProperties properties) {
        this.properties = properties;
        this.selfId = properties.getNodeId();
        this.mode = properties.getMode();
        this.roleCache = new RoleCache();
        this.context = new GlobalContext(this);
        this.nodeState = new NodeState();
        this.server = new Server(context);
    }

    public synchronized void start() {
        if (!start) {
            if (mode == RunMode.SINGLETON) {
                startInSingleMode();
            } else {
                startInClusterMode();
            }
        }
        start = true;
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
        this.server.listen();
        log.info("mode is singleton");
    }

    private void startInClusterMode() {
        context.enableClusterComponent();
        this.role = Follower.builder()
                .scheduledFuture(context.electionTimeoutTask())
                .term(nodeState.getCurrentTerm())
                .voteTo(nodeState.getVoteTo())
                .preVoteCounts(1)
                .build();
        context.recoverCommittedLogs();
        this.server.listen();
        log.info("mode is cluster");
    }

    public int getTerm() {
        return role.getTerm();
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
                return newVoteCounts;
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
        int voteCounts = getVoteCounts(oldVoteCounts, newVoteCounts);
        Follower follower;
        if (role.getType() != RoleType.FOLLOWER) {
            nodeState.setCurrentTerm(term);
            nodeState.setVoteTo(voteTo);
            roleCache.recycle(role);
            follower = roleCache.getFollower();
        } else {
            if (term != role.getTerm()) {
                nodeState.setCurrentTerm(term);
                nodeState.setVoteTo(voteTo);
            }
            follower = (Follower) role;
            role.cancelTask();
        }
        follower.setTerm(term);
        follower.setScheduledFuture(context.electionTimeoutTask());
        follower.setLeaderId(leaderId);
        follower.setPreVoteCounts(voteCounts);
        follower.setVoteTo(voteTo);
        follower.setLastHeartBeat(lastHeartBeat);
        this.role = follower;
        log.info("node[{}] become follower in term[{}], leaderId[{}]", selfId, term, leaderId);
    }

    public void changeToCandidate(int term, int oldVoteCounts, int newVoteCounts) {
        if (!start || context.isClosed()) {
            return;
        }
        int voteCounts = getVoteCounts(oldVoteCounts, newVoteCounts);
        Candidate candidate;
        if (role.getType() != RoleType.CANDIDATE) {
            nodeState.setCurrentTerm(term);
            nodeState.setVoteTo(null);
            roleCache.recycle(role);
            candidate = roleCache.getCandidate();

        } else {
            if (term != role.getTerm()) {
                nodeState.setCurrentTerm(term);
                nodeState.setVoteTo(null);
            }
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
        Leader leader;
        if (role.getType() != RoleType.LEADER) {
            nodeState.setCurrentTerm(term);
            nodeState.setVoteTo(null);
            roleCache.recycle(role);
            leader = roleCache.getLeader();
        } else {
            if (term != role.getTerm()) {
                nodeState.setCurrentTerm(term);
                nodeState.setVoteTo(null);
            }
            leader = (Leader) role;
            leader.cancelTask();
        }
        leader.setTerm(term);
        this.role = leader;
        int index = context.pendingLog(Log.NO_OP_TYPE, new byte[0]);
        context.getCluster().resetReplicationStates(context.getDataManager().getLastIncludeIndex() + 1, index);
        // If the previous leader committed C_old,new and then failed before
        // C_new, this node may still be in OLD_NEW after replaying the
        // committed prefix. Its in-memory phase alone is not enough: a node
        // that was in OLD_NEW while the joint entry was still uncommitted must
        // not assume the entry was committed. Only continue when the last
        // committed entry is actually C_old,new.
        if (context.currentPhase() == cn.ttplatform.wh.group.Phase.OLD_NEW
                && context.hasCommittedLogType(Log.OLD_NEW)) {
            context.enterNewPhase();
        }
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
            mappedByteBuffer.putInt(TERM_POSITION, term);
            mappedByteBuffer.force();
            this.term = term;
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
            if (voteTo == null || voteTo.isEmpty()) {
                spaceSize = VOTE_TO_POSITION;
                mappedByteBuffer.putInt(SIZE_POSITION, spaceSize);
                this.voteTo = null;
                mappedByteBuffer.force();
                return;
            }
            byte[] voteToBytes = voteTo.getBytes(StandardCharsets.UTF_8);
            if (voteToBytes.length > NODE_STATE_SPACE_SIZE - VOTE_TO_POSITION) {
                throw new IllegalArgumentException("the length of node id can not be greater than 120 bytes.");
            }
            mappedByteBuffer.position(VOTE_TO_POSITION);
            mappedByteBuffer.put(voteToBytes);
            int newSpaceSize = Math.max(spaceSize, VOTE_TO_POSITION + voteToBytes.length);
            updateSpaceSize(newSpaceSize - spaceSize);
            mappedByteBuffer.force();
            this.voteTo = voteTo;
        }

        /**
         * Get {@code voteTo} from file, memory etc, when node restart
         *
         * @return the node id that vote for
         */
        public String getVoteTo() {
            if (voteTo != null) {
                return voteTo;
            }
            if (spaceSize < VOTE_TO_POSITION) {
                return null;
            }
            byte[] voteToBytes = new byte[spaceSize - VOTE_TO_POSITION];
            mappedByteBuffer.position(VOTE_TO_POSITION);
            mappedByteBuffer.get(voteToBytes);
            voteTo = new String(voteToBytes, StandardCharsets.UTF_8);
            return voteTo;
        }

        public void close() {
            mappedByteBuffer.force();
        }
    }
}
