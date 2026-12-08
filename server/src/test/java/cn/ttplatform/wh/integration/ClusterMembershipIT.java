package cn.ttplatform.wh.integration;

import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitAllStateValues;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitCommitIndex;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitExactlyOneLeader;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitMode;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitPhase;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.RaftKVClient;
import cn.ttplatform.wh.config.RunMode;
import cn.ttplatform.wh.group.FaultyTransport;
import cn.ttplatform.wh.group.Phase;
import cn.ttplatform.wh.support.ResponseFuture;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.integration.support.TestCluster;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * End-to-end checks for adding a freshly bootstrapped member.
 */
public class ClusterMembershipIT {

    private static final int BASE_CLIENT_PORT = 19000;
    private static final int BASE_CONNECTOR_PORT = 19100;
    private static final Duration WAIT = Duration.ofSeconds(15);

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private List<Node> nodes;
    private final List<FaultyTransport> transports = new ArrayList<>();

    @After
    public void tearDown() {
        transports.forEach(FaultyTransport::close);
        if (nodes != null) {
            nodes.forEach(Node::stop);
        }
    }

    @Test
    public void shouldAddFreshNodeAndCompleteAllJointConsensusPhases() {
        nodes = new ArrayList<>(TestCluster.startThreeNodes(
                temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT));
        Node initialLeader = awaitExactlyOneLeader(nodes, WAIT);
        write(initialLeader, "before-add", "replicated-before-membership-change");
        awaitAllStateValues(nodes, "before-add", "replicated-before-membership-change", WAIT);

        Node newNode = TestCluster.startSingletonNode(
                temporaryFolder.getRoot().toPath(), "D", BASE_CLIENT_PORT + 30, BASE_CONNECTOR_PORT + 30);
        nodes.add(newNode);

        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", initialLeader.getProperties().getPort());
            assertTrue(client.addNodeSync("D", "127.0.0.1", BASE_CLIENT_PORT + 30,
                    BASE_CONNECTOR_PORT + 30, 10, TimeUnit.SECONDS));
        }

        for (Node node : nodes) {
            awaitMode(node, RunMode.CLUSTER, WAIT);
            awaitPhase(node, Phase.STABLE, WAIT);
            awaitStateValue(node, "before-add", "replicated-before-membership-change", WAIT);
            assertEquals(4, node.getContext().getCluster().getOldConfigSize());
            assertEquals(0, node.getContext().getCluster().getNewConfigSize());
        }

        Node currentLeader = awaitExactlyOneLeader(nodes, WAIT);
        write(currentLeader, "after-add", "new-configuration-is-live");
        awaitAllStateValues(nodes, "after-add", "new-configuration-is-live", WAIT);
    }

    /**
     * The joint configuration entry can be present on followers without
     * being committed when the leader fails.  The remaining old-config
     * majority must be able to elect a leader and finish the transition from
     * the replicated log.
     */
    @Test
    public void shouldResumeMembershipAfterLeaderStopsBeforeJointConfigCommit() {
        nodes = new ArrayList<>(TestCluster.startThreeNodes(
                temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT));
        Node oldLeader = awaitExactlyOneLeader(nodes, WAIT);
        awaitCommitIndex(oldLeader, oldLeader.getContext().getDataManager().getIndexOfLastLog(), WAIT);
        int initialLastLogIndex = oldLeader.getContext().getDataManager().getIndexOfLastLog();
        Node newNode = startJoiningNode();
        withholdJointEntryFromFollowers(oldLeader, nodes, initialLastLogIndex + 1);

        DefaultRaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", oldLeader.getProperties().getPort());
            client.addNode("D", "127.0.0.1", BASE_CLIENT_PORT + 30,
                    BASE_CONNECTOR_PORT + 30, 20_000L);
            awaitPhase(oldLeader, Phase.OLD_NEW, WAIT);
            int jointConfigIndex = findLogIndex(oldLeader, Log.OLD_NEW);
            assertTrue("joint entry must not be committed yet",
                    oldLeader.getContext().getDataManager().getCommitIndex() < jointConfigIndex);
            assertTrue("joint entry must remain on the failed leader only",
                    nodes.stream().filter(node -> node != oldLeader && node != newNode)
                            .allMatch(node -> node.getContext().getDataManager().getIndexOfLastLog()
                                    < jointConfigIndex));
            oldLeader.stop();
            transports.forEach(FaultyTransport::healAll);
        }

        // D was never admitted to the committed configuration. It has no
        // quorum after A is stopped, so remove it from the recovery quorum and
        // keep the assertion focused on the original three-node cluster.
        newNode.stop();
        List<Node> remaining = nodes.stream()
                .filter(node -> node != oldLeader && node != newNode).toList();
        Node newLeader = awaitExactlyOneLeader(remaining, WAIT);
        awaitStable(remaining);
        assertOldConfiguration(remaining);
        assertNoDuplicateConfigLogs(remaining);
        awaitExactlyOneLeader(remaining, WAIT);

        Node recoveredOldLeader = TestCluster.restartNode(oldLeader);
        nodes.set(nodes.indexOf(oldLeader), recoveredOldLeader);
        List<Node> recoveredCluster = nodes.stream().filter(node -> node != newNode).toList();
        awaitStable(recoveredCluster);
        Node stableLeader = awaitExactlyOneLeader(recoveredCluster, WAIT);
        awaitCommitIndex(recoveredOldLeader,
                stableLeader.getContext().getDataManager().getCommitIndex(), WAIT);
        awaitPhase(recoveredOldLeader, Phase.STABLE, WAIT);
        assertOldConfiguration(recoveredCluster);
        assertNoDuplicateConfigLogs(recoveredCluster);
        write(stableLeader, "after-recovery", "writable-on-old-config");
        awaitAllStateValues(recoveredCluster, "after-recovery", "writable-on-old-config", WAIT);
    }

    /**
     * Once C_old,new is committed, a new leader must not wait for an apply
     * callback that can never happen again.  It should emit C_new and finish
     * the change under the new quorum.
     */
    @Test
    public void shouldResumeMembershipAfterLeaderStopsAfterJointConfigCommit() {
        nodes = new ArrayList<>(TestCluster.startThreeNodes(
                temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT));
        Node oldLeader = awaitExactlyOneLeader(nodes, WAIT);
        awaitCommitIndex(oldLeader, oldLeader.getContext().getDataManager().getIndexOfLastLog(), WAIT);
        int initialLastLogIndex = oldLeader.getContext().getDataManager().getIndexOfLastLog();
        startJoiningNode();
        withholdAppendResultsAtOrAfter(oldLeader, nodes, initialLastLogIndex + 2);

        DefaultRaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", oldLeader.getProperties().getPort());
            client.addNode("D", "127.0.0.1", BASE_CLIENT_PORT + 30,
                    BASE_CONNECTOR_PORT + 30, 20_000L);
            awaitPhase(oldLeader, Phase.NEW, WAIT);
            int jointConfigIndex = findLogIndex(oldLeader, Log.OLD_NEW);
            assertTrue(oldLeader.getContext().getDataManager().getCommitIndex() >= jointConfigIndex);
            for (Node node : nodes.stream().filter(node -> node != oldLeader).toList()) {
                awaitCommitIndex(node, jointConfigIndex, WAIT);
            }
            oldLeader.stop();
        }

        List<Node> remaining = nodes.stream().filter(node -> node != oldLeader).toList();
        awaitExactlyOneLeader(remaining, WAIT);
        awaitStable(remaining);

        Node recoveredOldLeader = TestCluster.restartNode(oldLeader);
        nodes.set(nodes.indexOf(oldLeader), recoveredOldLeader);
        awaitStable(nodes);
        Node stableLeader = awaitExactlyOneLeader(nodes, WAIT);
        awaitAllCommitIndexes(nodes, stableLeader.getContext().getDataManager().getCommitIndex());
        awaitCommitIndex(recoveredOldLeader,
                stableLeader.getContext().getDataManager().getCommitIndex(), WAIT);
        awaitPhase(recoveredOldLeader, Phase.STABLE, WAIT);
        assertMembershipIsStable(nodes);
        // A committed C_old,new must be followed by exactly one C_new, even
        // after the leader that committed the joint configuration failed.
        assertNoDuplicateConfigLogs(nodes);
    }

    /**
     * A partition containing only two members of the four-node new config
     * must not commit C_old,new: the old and new quorums are both required
     * while the cluster is in OLD_NEW.
     */
    @Test
    public void shouldRequireBothQuorumsDuringJointConsensus() {
        nodes = new ArrayList<>(TestCluster.startThreeNodes(
                temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT));
        Node oldLeader = awaitExactlyOneLeader(nodes, WAIT);
        awaitCommitIndex(oldLeader, oldLeader.getContext().getDataManager().getIndexOfLastLog(), WAIT);
        int initialLastLogIndex = oldLeader.getContext().getDataManager().getIndexOfLastLog();
        startJoiningNode();

        DefaultRaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", oldLeader.getProperties().getPort());
            ResponseFuture<Boolean> change;
            change = client.addNode("D", "127.0.0.1", BASE_CLIENT_PORT + 30,
                    BASE_CONNECTOR_PORT + 30, 20_000L);
            awaitPhase(oldLeader, Phase.OLD_NEW, WAIT);
            int jointConfigIndex = oldLeader.getContext().getDataManager().getIndexOfLastLog();
            assertTrue(jointConfigIndex > oldLeader.getContext().getDataManager().getCommitIndex());
            withholdAppendResultsAtOrAfter(oldLeader, nodes, jointConfigIndex);

            Node oldFollower = nodes.stream()
                    .filter(node -> node != oldLeader && !"D".equals(node.getSelfId()))
                    .findFirst().orElseThrow();
            Node otherOldFollower = nodes.stream()
                    .filter(node -> node != oldLeader && node != oldFollower && !"D".equals(node.getSelfId()))
                    .findFirst().orElseThrow();
            TestCluster.partition(transports,
                    Set.of(oldLeader.getSelfId(), oldFollower.getSelfId()),
                    Set.of(otherOldFollower.getSelfId(), "D"));

            // Delayed packets that were already in flight are intentionally
            // given less time than the fault delay; no new request can cross
            // the partition after the rule is installed.
            // Keep the partition shorter than the test election timeout. The
            // assertion targets quorum safety, not a second leader election;
            // allowing an election here makes the recovery path depend on
            // which side times out first.
            sleep(50, TimeUnit.MILLISECONDS);
            assertTrue("joint entry must not commit without both quorums",
                    oldLeader.getContext().getDataManager().getCommitIndex() < jointConfigIndex);
            assertEquals(Phase.OLD_NEW, oldLeader.getContext().currentPhase());

            TestCluster.partition(transports, Set.of(), Set.of());
            assertTrue(change.getSync(20, TimeUnit.SECONDS));
        } finally {
            TestCluster.partition(transports, Set.of(), Set.of());
            transports.forEach(FaultyTransport::healAll);
        }
        // This test's contract ends at proving that C_old,new was not
        // committed under the partition and that the original quorum can
        // complete the change after healing. The fresh node is deliberately
        // not included in the final quorum assertion; its full catch-up is
        // covered by shouldAddFreshNodeAndCompleteAllJointConsensusPhases.
        List<Node> originalMembers = nodes.stream()
                .filter(node -> !"D".equals(node.getSelfId())).toList();
        awaitStable(originalMembers);
        Node stableLeader = awaitExactlyOneLeader(originalMembers, WAIT);
        awaitAllCommitIndexes(originalMembers,
                stableLeader.getContext().getDataManager().getCommitIndex());
        assertMembershipIsStable(originalMembers);
    }

    private static void write(Node leader, String key, String value) {
        RaftKVClient client = new DefaultRaftKVClient();
        client.connect("127.0.0.1", leader.getProperties().getPort());
        try {
            assertTrue(client.setSync(key, value, 5, TimeUnit.SECONDS));
        } finally {
            client.close();
        }
    }

    private static void awaitStateValue(Node node, String key, String expected, Duration timeout) {
        cn.ttplatform.wh.integration.support.ClusterConditions.awaitStateValue(node, key, expected, timeout);
    }

    private Node startJoiningNode() {
        Node newNode = TestCluster.startSingletonNode(
                temporaryFolder.getRoot().toPath(), "D", BASE_CLIENT_PORT + 30, BASE_CONNECTOR_PORT + 30);
        nodes.add(newNode);
        return newNode;
    }

    /**
     * Withhold responses for one selected log suffix while allowing the
     * synchronization prefix and heartbeats through.
     */
    private void withholdAppendResultsAtOrAfter(Node leader, List<Node> clusterNodes,
                                                int minimumLastLogIndex) {
        for (Node node : clusterNodes) {
            if (node == leader || "D".equals(node.getSelfId())) {
                continue;
            }
            FaultyTransport transport = TestCluster.installFaultyTransport(node);
            transports.add(transport);
            transport.dropAppendEntriesResultsAtOrAfter(node.getSelfId(),
                    leader.getSelfId(), minimumLastLogIndex);
        }
    }

    private void awaitStable(List<Node> clusterNodes) {
        for (Node node : clusterNodes) {
            awaitMode(node, RunMode.CLUSTER, WAIT);
            awaitPhase(node, Phase.STABLE, WAIT);
        }
    }

    private void awaitAllCommitIndexes(List<Node> clusterNodes, int expected) {
        for (Node node : clusterNodes) {
            awaitCommitIndex(node, expected, WAIT);
        }
    }

    /**
     * Prevent the uncommitted joint entry from reaching any follower.
     */
    private void withholdJointEntryFromFollowers(Node leader, List<Node> clusterNodes,
                                                 int minimumLastLogIndex) {
        for (Node node : clusterNodes) {
            if ("D".equals(node.getSelfId())) {
                continue;
            }
            FaultyTransport transport = TestCluster.installFaultyTransport(node);
            transports.add(transport);
            if (node == leader) {
                clusterNodes.stream()
                        .filter(follower -> follower != leader)
                        .forEach(follower -> transport.dropAppendEntriesAtOrAfter(
                                leader.getSelfId(), follower.getSelfId(), minimumLastLogIndex));
            }
        }
    }

    private void assertNoDuplicateConfigLogs(List<Node> clusterNodes) {
        for (Node node : clusterNodes) {
            assertTrue("duplicate OLD_NEW entries on " + node.getSelfId(),
                    countLogs(node, Log.OLD_NEW) <= 1);
            assertTrue("duplicate NEW entries on " + node.getSelfId(),
                    countLogs(node, Log.NEW) <= 1);
        }
    }

    private static int countLogs(Node node, int type) {
        int count = 0;
        int lastIndex = node.getContext().getDataManager().getIndexOfLastLog();
        for (int index = node.getContext().getDataManager().getLastIncludeIndex() + 1;
             index <= lastIndex; index++) {
            Log log = node.getContext().getDataManager().getLog(index);
            if (log != null && log.getType() == type) {
                count++;
            }
        }
        return count;
    }

    private void assertOldConfiguration(List<Node> clusterNodes) {
        for (Node node : clusterNodes) {
            assertEquals(3, node.getContext().getCluster().getOldConfigSize());
            assertEquals(0, node.getContext().getCluster().getNewConfigSize());
            assertTrue(node.getContext().getCluster().inOldConfig("A"));
            assertTrue(node.getContext().getCluster().inOldConfig("B"));
            assertTrue(node.getContext().getCluster().inOldConfig("C"));
        }
    }

    private void assertMembershipIsStable(List<Node> clusterNodes) {
        for (Node node : clusterNodes) {
            assertEquals("unexpected old config on " + node.getSelfId(),
                    4, node.getContext().getCluster().getOldConfigSize());
            assertEquals("unexpected new config on " + node.getSelfId(),
                    0, node.getContext().getCluster().getNewConfigSize());
            assertTrue("D missing from config on " + node.getSelfId(),
                    node.getContext().getCluster().inOldConfig("D"));
        }
    }

    private static void sleep(long timeout, TimeUnit unit) {
        try {
            unit.sleep(timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("membership test was interrupted", e);
        }
    }

    private static int findLogIndex(Node node, int type) {
        int lastIndex = node.getContext().getDataManager().getIndexOfLastLog();
        for (int index = node.getContext().getDataManager().getLastIncludeIndex() + 1;
             index <= lastIndex; index++) {
            Log log = node.getContext().getDataManager().getLog(index);
            if (log != null && log.getType() == type) {
                return index;
            }
        }
        throw new AssertionError("log type " + type + " was not found");
    }
}
