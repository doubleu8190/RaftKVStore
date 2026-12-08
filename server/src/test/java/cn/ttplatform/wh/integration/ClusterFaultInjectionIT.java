package cn.ttplatform.wh.integration;

import static cn.ttplatform.wh.constant.DistributableType.APPEND_LOG_ENTRIES;
import static cn.ttplatform.wh.constant.DistributableType.APPEND_LOG_ENTRIES_RESULT;
import static cn.ttplatform.wh.constant.DistributableType.SYNCING;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitAllStateValues;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitExactlyOneLeader;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitPhase;
import static cn.ttplatform.wh.integration.support.ClusterConditions.leader;
import static org.junit.Assert.*;

import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.RaftKVClient;
import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.cmd.KeyValuePair;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.group.FaultyTransport;
import cn.ttplatform.wh.group.Phase;
import cn.ttplatform.wh.support.ClientException;
import cn.ttplatform.wh.integration.support.TestCluster;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ClusterFaultInjectionIT {

    private static final int BASE_CLIENT_PORT = 18400;
    private static final int BASE_CONNECTOR_PORT = 18500;
    private static final Duration WAIT = Duration.ofSeconds(10);

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private List<Node> nodes;
    private final List<FaultyTransport> transports = new java.util.ArrayList<>();

    @After
    public void tearDown() {
        transports.forEach(FaultyTransport::close);
        if (nodes != null) {
            nodes.forEach(Node::stop);
        }
    }

    @Test
    public void shouldRecoverWhenLeaderAppendEntriesAreLostThenHealed() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        Node isolatedFollower = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        FaultyTransport transport = TestCluster.installFaultyTransport(leader);
        transports.add(transport);

        transport.dropMessage(
                leader.getSelfId(), isolatedFollower.getSelfId(), APPEND_LOG_ENTRIES);

        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", leader.getProperties().getPort());
            assertTrue(client.setSync("lost-append", "value", 5, TimeUnit.SECONDS));
        }

        transports.getFirst().healAll();
        RaftKVClient retryClient = new DefaultRaftKVClient();
        try (retryClient) {
            retryClient.connect("127.0.0.1", leader.getProperties().getPort());
            assertTrue(retryClient.setSync("lost-append", "value", 5, TimeUnit.SECONDS));
        }

        awaitAllStateValues(nodes, "lost-append", "value", WAIT);
        transports.forEach(FaultyTransport::healAll);
    }

    @Test
    public void shouldStillCommitWhenResultMessagesAreDroppedThenHealed() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        Node droppedFollower = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        FaultyTransport transport = TestCluster.installFaultyTransport(droppedFollower);
        transports.add(transport);

        // AppendEntries results originate at the follower.  Installing the
        // fault on the leader would never intercept this direction and would
        // make the test pass without exercising a dropped response.
        transport.dropMessage(droppedFollower.getSelfId(), leader.getSelfId(), APPEND_LOG_ENTRIES_RESULT);
        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", leader.getProperties().getPort());
            // The other follower still supplies a majority response, so the
            // write must commit even while one follower's acknowledgements are
            // permanently lost.
            assertTrue(client.setSync("dropped-result", "value", 5, TimeUnit.SECONDS));
        } finally {
            transport.healAll();
        }
        awaitAllStateValues(nodes, "dropped-result", "value", WAIT);
    }

    @Test
    public void shouldRetryAfterAppendEntriesRequestIsDelayed() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        Node delayedFollower = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        FaultyTransport transport = TestCluster.installFaultyTransport(leader);
        transports.add(transport);

        transport.delayMessage(leader.getSelfId(), delayedFollower.getSelfId(), APPEND_LOG_ENTRIES,
                50, TimeUnit.MILLISECONDS);

        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", leader.getProperties().getPort());
            assertTrue(client.setSync("delayed-append", "value", 5, TimeUnit.SECONDS));
        } finally {
            transport.healAll();
        }
        awaitAllStateValues(nodes, "delayed-append", "value", WAIT);
    }

    @Test
    public void shouldRemainConsistentWhenAppendEntriesAreDuplicated() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        Node duplicatedFollower = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        FaultyTransport transport = TestCluster.installFaultyTransport(leader);
        transports.add(transport);

        transport.duplicateMessage(leader.getSelfId(), duplicatedFollower.getSelfId(), APPEND_LOG_ENTRIES);
        RaftKVClient client = new DefaultRaftKVClient();
        client.connect("127.0.0.1", leader.getProperties().getPort());
        try {
            assertTrue(client.setSync("duplicated-append", "value", 5, TimeUnit.SECONDS));
        } finally {
            transport.healAll();
            client.close();
        }
        awaitAllStateValues(nodes, "duplicated-append", "value", WAIT);
    }

    @Test
    public void shouldRedirectFollowerWriteToLeader() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        awaitExactlyOneLeader(nodes, WAIT);
        Node follower = nodes.stream().filter(node -> !node.isLeader()).findFirst().orElseThrow();

        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", follower.getProperties().getPort());
            assertTrue(client.setSync("follower-write", "value", 5, TimeUnit.SECONDS));
        }
        awaitAllStateValues(nodes, "follower-write", "value", WAIT);
    }

    @Test
    public void shouldTruncateUncommittedLeaderLogAfterPartitionHeals() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node oldLeader = awaitExactlyOneLeader(nodes, WAIT);
        transports.addAll(TestCluster.installFaultyTransports(nodes));
        int conflictingIndex = oldLeader.getContext().getDataManager().getNextIndex();
        int oldLeaderTerm = oldLeader.getTerm();

        Set<String> majorityIds = nodes.stream()
                .filter(node -> node != oldLeader)
                .map(Node::getSelfId)
                .collect(java.util.stream.Collectors.toSet());
        TestCluster.partition(transports, Set.of(oldLeader.getSelfId()), majorityIds);

        RaftKVClient isolatedClient = new DefaultRaftKVClient();
        try (isolatedClient) {
            isolatedClient.connect("127.0.0.1", oldLeader.getProperties().getPort());
            assertThrows(ClientException.class, () ->
                    isolatedClient.setSync("conflict-key", "old", 300, TimeUnit.MILLISECONDS));
        }

        Log oldLog = null;
        long appendDeadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < appendDeadline) {
            oldLog = oldLeader.getContext().getDataManager().getLog(conflictingIndex);
            if (oldLog != null) {
                break;
            }
            sleep(20);
        }
        assertNotNull("isolated write must append an uncommitted entry", oldLog);
        assertEquals(Log.SET, oldLog.getType());
        assertEquals("isolated write must use the old leader's term", oldLeaderTerm, oldLog.getTerm());
        assertTrue("isolated write must remain uncommitted", oldLeader.getContext().getDataManager()
                .getCommitIndex() < conflictingIndex);
        KeyValuePair oldValue = oldLeader.getContext().getKvEntrySerializer()
                .deserialize(oldLog.getCommand(), oldLog.getCommand().length);
        assertEquals("old", oldValue.getValue());

        List<Node> majority = nodes.stream().filter(node -> node != oldLeader).toList();
        Node newLeader = awaitExactlyOneLeader(majority, WAIT);
        RaftKVClient majorityClient = new DefaultRaftKVClient();
        majorityClient.connect("127.0.0.1", newLeader.getProperties().getPort());
        try {
            assertTrue(majorityClient.setSync("conflict-key", "new", 5, TimeUnit.SECONDS));
        } finally {
            majorityClient.close();
        }
        awaitAllStateValues(majority, "conflict-key", "new", WAIT);

        transports.forEach(FaultyTransport::healAll);
        awaitAllStateValues(nodes, "conflict-key", "new", WAIT);

        // The old leader must not merely expose the majority's state-machine
        // value: its conflicting suffix must actually be replaced.  A new
        // leader may first append a term no-op at conflictingIndex, so the
        // replacement SET is allowed to occur at a later index.
        long deadline = System.nanoTime() + WAIT.toNanos();
        boolean foundNewValue = false;
        boolean foundOldValue = true;
        while (System.nanoTime() < deadline) {
            foundOldValue = false;
            foundNewValue = false;
            int lastIndex = oldLeader.getContext().getDataManager().getIndexOfLastLog();
            for (int index = conflictingIndex; index <= lastIndex; index++) {
                Log candidate = oldLeader.getContext().getDataManager().getLog(index);
                if (candidate == null || candidate.getType() != Log.SET) {
                    continue;
                }
                KeyValuePair value = oldLeader.getContext().getKvEntrySerializer()
                        .deserialize(candidate.getCommand(), candidate.getCommand().length);
                if ("old".equals(value.getValue())) {
                    foundOldValue = true;
                }
                if ("new".equals(value.getValue())) {
                    foundNewValue = true;
                }
            }
            if (foundNewValue && !foundOldValue) {
                break;
            }
            sleep(20);
        }
        assertTrue("old leader's replacement entry was not replicated", foundNewValue);
        assertFalse("old leader retained the conflicting uncommitted entry", foundOldValue);
        assertTrue(oldLeader.getContext().getDataManager().getCommitIndex() >= conflictingIndex);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("fault-injection test was interrupted", e);
        }
    }

    @Test
    public void shouldRejectSecondClusterChangeWhileFirstChangeIsSyncing() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        FaultyTransport transport = TestCluster.installFaultyTransport(leader);
        transports.add(transport);
        transport.dropCommand("D", SYNCING);

        RaftKVClient client = new DefaultRaftKVClient();
        client.connect("127.0.0.1", leader.getProperties().getPort());
        try {
            assertThrows(ClientException.class, () ->
                    client.addNodeSync("D", "127.0.0.1", 19990, 19991, 300, TimeUnit.MILLISECONDS));
            awaitPhase(leader, Phase.SYNCING, WAIT);
            assertNotNull(leader.getContext().getClusterChangeCommand());
            assertThrows(ClientException.class, () ->
                    client.addNodeSync("E", "127.0.0.1", 19992, 19993, 2, TimeUnit.SECONDS));
            assertEquals(Phase.SYNCING, leader.getContext().currentPhase());
            assertNotNull(leader.getContext().getClusterChangeCommand());
        } finally {
            client.close();
        }
    }

    @Test
    public void shouldElectNewLeaderWhenLeaderStopsDuringSyncing() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node oldLeader = awaitExactlyOneLeader(nodes, WAIT);
        FaultyTransport transport = TestCluster.installFaultyTransport(oldLeader);
        transports.add(transport);
        transport.dropCommand("D", SYNCING);

        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", oldLeader.getProperties().getPort());
            assertThrows(ClientException.class, () ->
                    client.addNodeSync("D", "127.0.0.1", 19994, 19995, 300, TimeUnit.MILLISECONDS));
        }
        awaitPhase(oldLeader, Phase.SYNCING, WAIT);

        oldLeader.stop();
        List<Node> remaining = nodes.stream().filter(node -> node != oldLeader).toList();
        awaitExactlyOneLeader(remaining, WAIT);
    }
}
