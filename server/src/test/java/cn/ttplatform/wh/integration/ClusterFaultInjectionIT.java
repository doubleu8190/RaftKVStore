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
import cn.ttplatform.wh.data.DataManager;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.group.FaultyTransport;
import cn.ttplatform.wh.group.Phase;
import cn.ttplatform.wh.support.ClientException;
import cn.ttplatform.wh.support.ResponseFuture;
import cn.ttplatform.wh.integration.support.TestCluster;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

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
        DataManager oldLeaderData = oldLeader.getContext().getDataManager();
        boolean foundNewValue = false;
        boolean foundOldValue = true;
        while (System.nanoTime() < deadline) {
            foundOldValue = false;
            foundNewValue = false;
            for (Log candidate : oldLeaderData.range(conflictingIndex, oldLeaderData.getIndexOfLastLog() + 1)) {
                if (candidate.getType() != Log.SET) {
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

    /**
     * An uncommitted suffix that is replaced by another leader's entries used
     * to be applied from the pending request map, which still held the old
     * command.  The state machine and the log then disagreed permanently.  The
     * requests waiting on that suffix must be failed instead of answered with
     * another command's effect.
     */
    @Test
    public void shouldApplyReplacedSuffixFromLogNotFromPendingRequests() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node oldLeader = awaitExactlyOneLeader(nodes, WAIT);
        transports.addAll(TestCluster.installFaultyTransports(nodes));
        int firstConflictIndex = oldLeader.getContext().getDataManager().getNextIndex();

        Set<String> majorityIds = nodes.stream()
                .filter(node -> node != oldLeader)
                .map(Node::getSelfId)
                .collect(Collectors.toSet());
        TestCluster.partition(transports, Set.of(oldLeader.getSelfId()), majorityIds);

        DefaultRaftKVClient isolatedClient = new DefaultRaftKVClient();
        ResponseFuture<String> staleRead;
        try {
            isolatedClient.connect("127.0.0.1", oldLeader.getProperties().getPort());
            assertThrows(ClientException.class, () ->
                    isolatedClient.setSync("stale-key", "old-1", 500, TimeUnit.MILLISECONDS));
            assertThrows(ClientException.class, () ->
                    isolatedClient.setSync("stale-key", "old-2", 500, TimeUnit.MILLISECONDS));
            staleRead = isolatedClient.get("stale-key", 30_000L);

            awaitPendingRead(oldLeader);
            assertEquals(2, oldLeader.getContext().getPendingSetCommandMap().size());
            assertEquals(firstConflictIndex + 1,
                    oldLeader.getContext().getPendingSetCommandMap().keySet().stream()
                            .mapToInt(Integer::intValue).max().orElse(-1));

            List<Node> majority = nodes.stream().filter(node -> node != oldLeader).toList();
            Node newLeader = awaitExactlyOneLeader(majority, WAIT);
            RaftKVClient majorityClient = new DefaultRaftKVClient();
            try {
                majorityClient.connect("127.0.0.1", newLeader.getProperties().getPort());
                assertTrue(majorityClient.setSync("stale-key", "new", 5, TimeUnit.SECONDS));
            } finally {
                majorityClient.close();
            }
            awaitAllStateValues(majority, "stale-key", "new", WAIT);

            transports.forEach(FaultyTransport::healAll);
            awaitAllStateValues(nodes, "stale-key", "new", WAIT);

            ExecutionException rejectedRead = assertThrows(ExecutionException.class,
                    () -> staleRead.get(10, TimeUnit.SECONDS));
            assertTrue(String.valueOf(rejectedRead.getCause().getMessage()).contains("replaced"));

            assertTrue("pending set requests must be released when the suffix is replaced",
                    oldLeader.getContext().getPendingSetCommandMap().isEmpty());
            assertTrue("pending read requests must be released when the suffix is replaced",
                    oldLeader.getContext().getPendingGetCommandMap().isEmpty());

            DataManager oldLeaderData = oldLeader.getContext().getDataManager();
            Log replaced = oldLeaderData.getLog(firstConflictIndex + 1);
            assertNotNull(replaced);
            assertEquals(Log.SET, replaced.getType());
            KeyValuePair value = oldLeader.getContext().getKvEntrySerializer()
                    .deserialize(replaced.getCommand(), replaced.getCommand().length);
            assertEquals("new", value.getValue());
        } finally {
            isolatedClient.close();
        }
    }

    private static void awaitPendingRead(Node node) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!node.getContext().getPendingGetCommandMap().isEmpty()) {
                return;
            }
            sleep(20);
        }
        fail("the isolated leader did not register the pending read");
    }

    @Test
    public void shouldNotServeStaleOrdinaryReadFromIsolatedLeader() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node oldLeader = awaitExactlyOneLeader(nodes, WAIT);
        transports.addAll(TestCluster.installFaultyTransports(nodes));
        List<Node> majority = nodes.stream().filter(node -> node != oldLeader).toList();

        DefaultRaftKVClient oldLeaderClient = new DefaultRaftKVClient();
        try {
            oldLeaderClient.connect("127.0.0.1", oldLeader.getProperties().getPort());
            assertTrue(oldLeaderClient.setSync("linearizable-read", "old", 5, TimeUnit.SECONDS));
            awaitAllStateValues(nodes, "linearizable-read", "old", WAIT);

            TestCluster.partition(transports, Set.of(oldLeader.getSelfId()),
                    majority.stream().map(Node::getSelfId).collect(Collectors.toSet()));
            Node newLeader = awaitExactlyOneLeader(majority, WAIT);
            try (DefaultRaftKVClient majorityClient = new DefaultRaftKVClient()) {
                majorityClient.connect("127.0.0.1", newLeader.getProperties().getPort());
                assertTrue(majorityClient.setSync("linearizable-read", "new", 5, TimeUnit.SECONDS));
            }
            awaitAllStateValues(majority, "linearizable-read", "new", WAIT);

            ResponseFuture<String> staleRead = oldLeaderClient.get("linearizable-read", 1_000L);
            assertThrows(ClientException.class, () -> staleRead.getSync(3, TimeUnit.SECONDS));

            transports.forEach(FaultyTransport::healAll);
            awaitAllStateValues(nodes, "linearizable-read", "new", WAIT);
            assertEquals("a read after the former leader steps down must be redirected to the new leader",
                    "new", oldLeaderClient.getSync("linearizable-read", 5, TimeUnit.SECONDS));
        } finally {
            oldLeaderClient.close();
        }
    }

    @Test
    public void shouldRetryReadProbeAfterRequestsAreDroppedAndHealed() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        try (DefaultRaftKVClient setup = new DefaultRaftKVClient()) {
            setup.connect("127.0.0.1", leader.getProperties().getPort());
            assertTrue(setup.setSync("retry-read", "value", 5, TimeUnit.SECONDS));
        }
        FaultyTransport transport = TestCluster.installFaultyTransport(leader);
        transports.add(transport);
        for (Node node : nodes) {
            if (node != leader) {
                transport.dropMessage(leader.getSelfId(), node.getSelfId(), APPEND_LOG_ENTRIES);
            }
        }
        DefaultRaftKVClient client = new DefaultRaftKVClient();
        try {
            client.connect("127.0.0.1", leader.getProperties().getPort());
            ResponseFuture<String> firstRead = client.get("retry-read", 5_000L);
            ResponseFuture<String> queuedRead = client.get("retry-read", 5_000L);
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (System.nanoTime() < deadline) {
                int pending = leader.getContext().getPendingGetCommandMap().values().stream()
                        .mapToInt(List::size).sum();
                if (pending >= 2) {
                    break;
                }
                sleep(5);
            }
            sleep(20);
            transport.healAll();
            assertEquals("value", firstRead.getSync(3, TimeUnit.SECONDS));
            assertEquals("value", queuedRead.getSync(3, TimeUnit.SECONDS));
        } finally {
            client.close();
        }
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
