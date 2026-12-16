package cn.ttplatform.wh.integration;

import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitAllStateValues;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitCommitIndex;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitExactlyOneLeader;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitLastIncludedIndex;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitMode;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitPhase;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.RaftKVClient;
import cn.ttplatform.wh.cmd.Command;
import cn.ttplatform.wh.cmd.KeyValuePair;
import cn.ttplatform.wh.config.RunMode;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.data.DataManager;
import cn.ttplatform.wh.group.Cluster;
import cn.ttplatform.wh.group.Endpoint;
import cn.ttplatform.wh.group.EndpointMetaData;
import cn.ttplatform.wh.group.FaultyTransport;
import cn.ttplatform.wh.group.NodeTransport;
import cn.ttplatform.wh.group.Phase;
import cn.ttplatform.wh.support.Message;
import cn.ttplatform.wh.support.ResponseFuture;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.data.log.LogFactory;
import cn.ttplatform.wh.integration.support.TestCluster;
import cn.ttplatform.wh.message.AppendLogEntriesMessage;
import cn.ttplatform.wh.message.AppendLogEntriesResultMessage;
import cn.ttplatform.wh.message.handler.AppendLogEntriesMessageHandler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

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
            int jointConfigIndex = findLog(oldLeader, Log.OLD_NEW).getIndex();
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

    @Test
    public void shouldRestoreOldConfigurationOnFollowerWhenJointEntryIsOverwritten() {
        String oldConfig = IntStream.range(0, 5).mapToObj(index ->
                "%s,127.0.0.1,%d,%d".formatted((char) ('A' + index),
                        BASE_CLIENT_PORT + index * 10, BASE_CONNECTOR_PORT + index * 10))
                .collect(Collectors.joining(" "));
        nodes = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            Node node = new Node(TestCluster.createProperties(temporaryFolder.getRoot().toPath(),
                    String.valueOf((char) ('A' + index)), BASE_CLIENT_PORT + index * 10,
                    BASE_CONNECTOR_PORT + index * 10, oldConfig));
            nodes.add(node);
            node.start();
        }
        Node oldLeader = awaitExactlyOneLeader(nodes, WAIT);
        int jointIndex = oldLeader.getContext().getDataManager().getNextIndex();
        awaitAllCommitIndexes(nodes, jointIndex - 1);
        Node followerWithJoint = nodes.stream().filter(node -> node != oldLeader).findFirst().orElseThrow();
        List<Node> oldMajority = nodes.stream().filter(node -> node != oldLeader && node != followerWithJoint).toList();
        int joiningClientPort = BASE_CLIENT_PORT + 50;
        int joiningConnectorPort = BASE_CONNECTOR_PORT + 50;
        Node joining = TestCluster.startSingletonNode(temporaryFolder.getRoot().toPath(), "F",
                joiningClientPort, joiningConnectorPort);
        nodes.add(joining);

        FaultyTransport transport = TestCluster.installFaultyTransport(oldLeader);
        transports.add(transport);
        for (Node node : nodes) {
            if (node != oldLeader && node != followerWithJoint) {
                transport.dropAppendEntriesAtOrAfter(oldLeader.getSelfId(), node.getSelfId(), jointIndex);
            }
        }
        try (DefaultRaftKVClient client = new DefaultRaftKVClient()) {
            client.connect("127.0.0.1", oldLeader.getProperties().getPort());
            client.addNode("F", "127.0.0.1", joiningClientPort, joiningConnectorPort, 20_000L);
            awaitPhase(followerWithJoint, Phase.OLD_NEW, WAIT);
            assertTrue(followerWithJoint.getContext().getDataManager().getCommitIndex() < jointIndex);
            assertEquals(6, followerWithJoint.getContext().getCluster().getNewConfigSize());
            assertTrue(oldMajority.stream().allMatch(node -> node.getContext().currentPhase() == Phase.STABLE));
            oldLeader.stop();
        }

        Node replacement = awaitExactlyOneLeader(oldMajority, WAIT);
        awaitPhase(followerWithJoint, Phase.STABLE, WAIT);
        awaitCommitIndex(followerWithJoint, jointIndex, WAIT);
        assertEquals(replacement.getTerm(), followerWithJoint.getContext().getDataManager().getLog(jointIndex).getTerm());
        assertEquals(5, followerWithJoint.getContext().getCluster().getOldConfigSize());
        assertEquals(0, followerWithJoint.getContext().getCluster().getNewConfigSize());
    }

    @Test
    public void shouldReplyToLeaderWhileReplayingConfigurationsThatPredateIt() throws Exception {
        String leaderAddress = "C,127.0.0.1,19020,19120";
        Node follower = new Node(TestCluster.createProperties(temporaryFolder.getRoot().toPath(),
                "D", BASE_CLIENT_PORT + 30, BASE_CONNECTOR_PORT + 30, leaderAddress));
        nodes = new ArrayList<>(List.of(follower));
        follower.start();

        ServerProperties historicalProperties = new ServerProperties();
        historicalProperties.setNodeId("A");
        historicalProperties.setClusterInfo("A,127.0.0.1,19000,19100 B,127.0.0.1,19010,19110");
        Cluster historicalCluster = new Cluster(GlobalContext.builder().properties(historicalProperties)
                .linkedBufferPool(follower.getContext().getLinkedBufferPool()).build());
        historicalCluster.setNewConfigMap(Map.of("B", new Endpoint("B,127.0.0.1,19010,19110")));

        List<Integer> acknowledged = new ArrayList<>();
        follower.getContext().setConnector(new NodeTransport() {
            @Override
            public void send(Message message, EndpointMetaData metadata) {
                if (message instanceof AppendLogEntriesResultMessage result) {
                    assertEquals(leaderAddress, metadata.toString());
                    assertTrue(result.isSuccess());
                    acknowledged.add(result.getLastLogIndex());
                }
            }

            @Override
            public void send(Command command, EndpointMetaData metadata) {
                throw new AssertionError("unexpected command during log replay");
            }
        });

        appendToFollower(follower, "C", 2, 0, 0, 1,
                LogFactory.createEntry(Log.OLD_NEW, 1, 1, historicalCluster.getOldNewConfigBytes()));
        assertTrue(!follower.getContext().getCluster().isVoter("C"));
        appendToFollower(follower, "C", 2, 1, 1, 2,
                LogFactory.createEntry(Log.NEW, 1, 2, historicalCluster.getNewConfigBytes()));
        appendToFollower(follower, "C", 2, 2, 1, 2,
                LogFactory.createEntry(Log.NO_OP_TYPE, 2, 3, new byte[0]));
        assertEquals(List.of(1, 2, 3), acknowledged);
    }

    @Test
    public void shouldRestoreJointConfigurationFromSnapshotWhenNewEntryIsOverwritten() throws Exception {
        String oldConfig = "A,127.0.0.1,19000,19100 B,127.0.0.1,19010,19110 C,127.0.0.1,19020,19120";
        Node follower = new Node(TestCluster.createProperties(temporaryFolder.getRoot().toPath(),
                "B", BASE_CLIENT_PORT + 10, BASE_CONNECTOR_PORT + 10, oldConfig, 1, 10240));
        nodes = new ArrayList<>(List.of(follower));
        follower.start();
        var cluster = follower.getContext().getCluster();
        byte[] jointConfig = follower.getContext().getExecutor().submit(() -> {
            follower.getContext().updateNewConfig(Set.of(
                    cluster.findFromOldConfig("A").getMetaData(), cluster.findFromOldConfig("B").getMetaData()));
            return cluster.getOldNewConfigBytes();
        }).get(5, TimeUnit.SECONDS);

        appendToFollower(follower, "A", 1, 0, 0, 1, LogFactory.createEntry(Log.OLD_NEW, 1, 1, jointConfig));
        awaitLastIncludedIndex(follower, 1, WAIT);
        byte[] setCommand = follower.getContext().getKvEntrySerializer().serialize(new KeyValuePair("k", "v"));
        assertTrue("the synchronous log record must have alignment padding", setCommand.length % Integer.BYTES != 0);
        appendToFollower(follower, "A", 1, 1, 1, 1, LogFactory.createEntry(Log.SET, 1, 2, setCommand));
        int lastDataIndex = 260;
        Log[] noOps = IntStream.rangeClosed(3, lastDataIndex)
                .mapToObj(index -> LogFactory.createEntry(Log.NO_OP_TYPE, 1, index, new byte[0]))
                .toArray(Log[]::new);
        appendToFollower(follower, "A", 1, 2, 1, 1, noOps);
        byte[] newConfig = cluster.getNewConfigBytes();
        appendToFollower(follower, "A", 1, lastDataIndex, 1, 1,
                LogFactory.createEntry(Log.NEW, 1, lastDataIndex + 1, newConfig));
        assertEquals(Phase.NEW, follower.getContext().currentPhase());
        assertEquals(1, follower.getContext().getDataManager().getCommitIndex());

        follower.stop();
        Node restarted = TestCluster.restartNode(follower);
        nodes.set(0, restarted);
        assertEquals(Phase.NEW, restarted.getContext().currentPhase());
        appendToFollower(restarted, "C", 2, lastDataIndex, 1, 1);
        assertEquals(Phase.NEW, restarted.getContext().currentPhase());
        appendToFollower(restarted, "C", 2, lastDataIndex, 1, 1,
                LogFactory.createEntry(Log.NO_OP_TYPE, 2, lastDataIndex + 1, new byte[0]));
        assertEquals(Phase.OLD_NEW, restarted.getContext().currentPhase());
        assertEquals(3, restarted.getContext().getCluster().getOldConfigSize());
        assertEquals(2, restarted.getContext().getCluster().getNewConfigSize());
        assertEquals(1, restarted.getContext().getDataManager().getCommitIndex());
    }

    private static void appendToFollower(Node follower, String leaderId, int term, int previousIndex,
                                         int previousTerm, int commitIndex, Log... entries) throws Exception {
        AppendLogEntriesMessage message = AppendLogEntriesMessage.builder()
                .sourceId(leaderId).term(term).preLogIndex(previousIndex).preLogTerm(previousTerm)
                .leaderCommitIndex(commitIndex).matchComplete(true).logs(List.of(entries)).build();
        follower.getContext().getExecutor()
                .submit(() -> new AppendLogEntriesMessageHandler(follower.getContext()).doHandleInClusterMode(message))
                .get(5, TimeUnit.SECONDS);
    }

    /**
     * Once C_old,new is committed, a new leader must not wait for an apply
     * callback that can never happen again.  It should emit C_new and finish
     * the change under the new quorum.
     */
    @Test
    public void shouldAppendNewWhenElectedWithOnlyTheJointEntry() {
        verifyTakeoverAfterJointCommit(false);
    }

    @Test
    public void shouldKeepExistingNewWhenElectedWithAnUncommittedNewEntry() {
        verifyTakeoverAfterJointCommit(true);
    }

    private void verifyTakeoverAfterJointCommit(boolean replicateNew) {
        nodes = new ArrayList<>(TestCluster.startThreeNodes(
                temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT));
        Node oldLeader = awaitExactlyOneLeader(nodes, WAIT);
        awaitCommitIndex(oldLeader, oldLeader.getContext().getDataManager().getIndexOfLastLog(), WAIT);
        int initialLastLogIndex = oldLeader.getContext().getDataManager().getIndexOfLastLog();
        startJoiningNode();
        withholdAppendResultsAtOrAfter(oldLeader, nodes, initialLastLogIndex + 2);
        int originalNewTerm = oldLeader.getTerm();
        if (!replicateNew) {
            FaultyTransport transport = TestCluster.installFaultyTransport(oldLeader);
            transports.add(transport);
            for (Node node : nodes) {
                if (node != oldLeader) {
                    transport.dropAppendEntriesAtOrAfter(oldLeader.getSelfId(), node.getSelfId(),
                            initialLastLogIndex + 2);
                }
            }
        }

        DefaultRaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", oldLeader.getProperties().getPort());
            client.addNode("D", "127.0.0.1", BASE_CLIENT_PORT + 30,
                    BASE_CONNECTOR_PORT + 30, 20_000L);
            awaitPhase(oldLeader, Phase.NEW, WAIT);
            int jointConfigIndex = findLog(oldLeader, Log.OLD_NEW).getIndex();
            assertTrue(oldLeader.getContext().getDataManager().getCommitIndex() >= jointConfigIndex);
            for (Node node : nodes.stream().filter(node -> node != oldLeader).toList()) {
                awaitPhase(node, replicateNew ? Phase.NEW : Phase.OLD_NEW, WAIT);
                if (replicateNew) {
                    assertEquals(jointConfigIndex, node.getContext().getDataManager().getCommitIndex());
                } else {
                    assertEquals(jointConfigIndex, node.getContext().getDataManager().getIndexOfLastLog());
                }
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
        for (Node node : nodes) {
            int newTerm = findLog(node, Log.NEW).getTerm();
            if (replicateNew) {
                assertEquals(originalNewTerm, newTerm);
            } else {
                assertTrue(newTerm > originalNewTerm);
            }
        }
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
            List<Log> logs = retainedLogs(node);
            assertTrue("duplicate OLD_NEW entries on " + node.getSelfId(),
                    logs.stream().filter(log -> log.getType() == Log.OLD_NEW).count() <= 1);
            assertTrue("duplicate NEW entries on " + node.getSelfId(),
                    logs.stream().filter(log -> log.getType() == Log.NEW).count() <= 1);
        }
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

    private static Log findLog(Node node, int type) {
        for (Log log : retainedLogs(node)) {
            if (log.getType() == type) {
                return log;
            }
        }
        throw new AssertionError("log type " + type + " was not found");
    }

    private static List<Log> retainedLogs(Node node) {
        DataManager dataManager = node.getContext().getDataManager();
        return dataManager.range(dataManager.getLastIncludeIndex() + 1, dataManager.getIndexOfLastLog() + 1);
    }
}
