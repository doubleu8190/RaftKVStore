package cn.ttplatform.wh.integration;

import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitAllStateValues;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitExactlyOneLeader;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitLastIncludedIndex;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitStateValue;
import static cn.ttplatform.wh.constant.DistributableType.INSTALL_SNAPSHOT;
import static cn.ttplatform.wh.constant.DistributableType.INSTALL_SNAPSHOT_RESULT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.RaftKVClient;
import cn.ttplatform.wh.StateMachine;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.data.log.LogFactory;
import cn.ttplatform.wh.group.FaultyTransport;
import cn.ttplatform.wh.integration.support.TestCluster;
import cn.ttplatform.wh.message.InstallSnapshotMessage;
import cn.ttplatform.wh.support.ClientException;
import cn.ttplatform.wh.support.ResponseFuture;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Snapshot catch-up tests. The lagging node is stopped before writes so that
 * the leader must use InstallSnapshot rather than ordinary log replication.
 */
public class ClusterSnapshotIT {

    private static final int BASE_CLIENT_PORT = 18600;
    private static final int BASE_CONNECTOR_PORT = 18700;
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
    public void shouldInstallSnapshotOnFollowerThatMissedCompactedLogs() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
                BASE_CLIENT_PORT, BASE_CONNECTOR_PORT, 1, 32);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        Node lagging = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        Node currentFollower = nodes.stream()
                .filter(node -> node != leader && node != lagging)
                .findFirst()
                .orElseThrow();

        lagging.stop();

        List<String> keys = new ArrayList<>();
        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", leader.getProperties().getPort());
            for (int index = 0; index < 8; index++) {
                String key = "snapshot:" + index;
                keys.add(key);
                assertTrue(client.setSync(key, "value:" + index, 5, TimeUnit.SECONDS));
            }
        }

        for (int index = 0; index < keys.size(); index++) {
            awaitAllStateValues(List.of(leader, currentFollower), keys.get(index),
                    "value:" + index, WAIT);
        }

        // At least one user log must be in the snapshot. This also waits for
        // the asynchronous snapshot compaction task to finish.
        awaitLastIncludedIndex(leader, 2, WAIT);
        assertTrue(leader.getContext().getDataManager().getIndexOfLastLog()
                >= leader.getContext().getDataManager().getLastIncludeIndex());

        Node recovered = TestCluster.restartNode(lagging);
        nodes.set(nodes.indexOf(lagging), recovered);
        for (int index = 0; index < keys.size(); index++) {
            awaitAllStateValues(List.of(recovered), keys.get(index), "value:" + index, WAIT);
        }
        assertTrue(recovered.getContext().getDataManager().getLastIncludeIndex() >= 1);
    }

    @Test
    public void shouldRetrySnapshotWhenFirstChunkIsDropped() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
                BASE_CLIENT_PORT, BASE_CONNECTOR_PORT, 1, 32);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        Node lagging = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        Node currentFollower = nodes.stream()
                .filter(node -> node != leader && node != lagging)
                .findFirst()
                .orElseThrow();

        lagging.stop();
        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", leader.getProperties().getPort());
            for (int index = 0; index < 8; index++) {
                assertTrue(client.setSync("snapshot-retry:" + index, "value:" + index,
                        5, TimeUnit.SECONDS));
            }
        }
        awaitStateValues(currentFollower, leader);
        awaitLastIncludedIndex(leader, 2, WAIT);

        FaultyTransport transport = TestCluster.installFaultyTransport(leader);
        transports.add(transport);
        transport.dropNextMessage(leader.getSelfId(), lagging.getSelfId(), INSTALL_SNAPSHOT);

        Node recovered = TestCluster.restartNode(lagging);
        nodes.set(nodes.indexOf(lagging), recovered);
        for (int index = 0; index < 8; index++) {
            awaitStateValue(recovered, "snapshot-retry:" + index, "value:" + index, WAIT);
        }
        assertTrue(recovered.getContext().getDataManager().getLastIncludeIndex() >= 1);
    }

    @Test
    public void shouldRetrySnapshotWhenChunkResponseIsDropped() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
                BASE_CLIENT_PORT, BASE_CONNECTOR_PORT, 1, 32);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        Node lagging = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        Node currentFollower = nodes.stream()
                .filter(node -> node != leader && node != lagging)
                .findFirst()
                .orElseThrow();

        lagging.stop();
        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", leader.getProperties().getPort());
            for (int index = 0; index < 8; index++) {
                assertTrue(client.setSync("snapshot-response-retry:" + index, "value:" + index,
                        5, TimeUnit.SECONDS));
            }
        }
        for (int index = 0; index < 8; index++) {
            awaitAllStateValues(List.of(leader, currentFollower), "snapshot-response-retry:" + index,
                    "value:" + index, WAIT);
        }
        awaitLastIncludedIndex(leader, 2, WAIT);

        // Keep the restarted follower isolated from snapshot traffic until its
        // response-loss rule is installed. This prevents a startup race from
        // accidentally acknowledging the first chunk before injection begins.
        FaultyTransport leaderTransport = TestCluster.installFaultyTransport(leader);
        transports.add(leaderTransport);
        leaderTransport.dropMessage(leader.getSelfId(), lagging.getSelfId(), INSTALL_SNAPSHOT);

        Node recovered = TestCluster.restartNode(lagging);
        nodes.set(nodes.indexOf(lagging), recovered);
        FaultyTransport recoveredTransport = TestCluster.installFaultyTransport(recovered);
        transports.add(recoveredTransport);
        recoveredTransport.dropNextMessage(recovered.getSelfId(), leader.getSelfId(),
                INSTALL_SNAPSHOT_RESULT);

        leaderTransport.clearSnapshotAttempts();
        leaderTransport.healAll();
        for (int index = 0; index < 8; index++) {
            awaitStateValue(recovered, "snapshot-response-retry:" + index, "value:" + index, WAIT);
        }

        List<Long> offsets = leaderTransport.snapshotOffsets(leader.getSelfId(), recovered.getSelfId());
        assertTrue("snapshot must span multiple chunks", offsets.stream().anyMatch(offset -> offset > 0L));
        assertTrue("lost first chunk acknowledgement must cause a retry", offsets.size() >= 2);
        assertEquals(Long.valueOf(0L), offsets.get(0));
        assertEquals(Long.valueOf(0L), offsets.get(1));
        assertTrue(recovered.getContext().getStateMachine().getApplied()
                <= recovered.getContext().getDataManager().getIndexOfLastLog());
        assertTrue(recovered.getContext().getDataManager().getLastIncludeIndex() >= 1);
    }

    @Test
    public void shouldFailPendingRequestsCoveredByInstalledSnapshot() {
        ServerProperties properties = TestCluster.createProperties(temporaryFolder.getRoot().toPath(),
                "A", 19600, 19700,
                "A,127.0.0.1,19600,19700 B,127.0.0.1,1,1 C,127.0.0.1,1,1");
        properties.setMinElectionTimeout(60_000);
        properties.setMaxElectionTimeout(61_000);
        properties.setMaxPendingSetCommands(1);
        Node node = new Node(properties);
        nodes = new ArrayList<>(List.of(node));
        node.start();
        try (DefaultRaftKVClient client = new DefaultRaftKVClient()) {
            var context = node.getContext();
            node.getContext().getExecutor().submit(() -> {
                node.changeToLeader(1);
                return null;
            }).get(5, TimeUnit.SECONDS);
            client.connect("127.0.0.1", properties.getPort());
            ResponseFuture<Boolean> pendingWrite = client.set("snapshot-pending", "old", 20_000L);
            ResponseFuture<String> pendingRead = client.get("snapshot-pending", 20_000L);
            awaitPendingRequests(node, 2, WAIT);
            assertFalse("the pending write must occupy the configured write budget",
                    context.canAcceptPendingCommand());

            StateMachine replacement = new StateMachine(context.getLinkedBufferPool());
            replacement.set("snapshot-pending", "new");
            InstallSnapshotMessage snapshot = InstallSnapshotMessage.builder()
                    .sourceId("B").term(2).offset(0).done(true)
                    .lastIncludeIndex(3).lastIncludeTerm(2)
                    .chunk(replacement.generateSnapshotData())
                    .build();
            context.getDistributor().distribute(snapshot);

            long deadline = System.nanoTime() + WAIT.toNanos();
            while (System.nanoTime() < deadline
                    && (context.getStateMachine().getApplied() < 3
                    || context.getDataManager().getLastIncludeIndex() < 3)) {
                sleep(20L);
            }
            assertEquals(3, context.getDataManager().getLastIncludeIndex());
            assertEquals("new", context.getStateMachine().get("snapshot-pending"));
            assertTrue("snapshot-covered SET requests must leave the pending map",
                    context.getPendingSetCommandMap().isEmpty());
            assertTrue("snapshot-covered GET requests must leave the pending map",
                    context.getPendingGetCommandMap().isEmpty());
            assertTrue("the failed SET request must release its budget slot",
                    context.canAcceptPendingCommand());

            ClientException writeFailure = assertThrows(ClientException.class,
                    () -> pendingWrite.getSync(3, TimeUnit.SECONDS));
            assertTrue(writeFailure.getMessage().contains("replaced"));
            ClientException readFailure = assertThrows(ClientException.class,
                    () -> pendingRead.getSync(3, TimeUnit.SECONDS));
            assertTrue(readFailure.getMessage().contains("replaced"));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    public void shouldConvergeWithoutRepeatingSnapshotWhenFollowerSnapshotIsAhead() throws Exception {
        Path root = temporaryFolder.getRoot().toPath();
        String clusterInfo = "A,127.0.0.1,19650,19750 B,127.0.0.1,19660,19760";
        ServerProperties leaderProperties = TestCluster.createProperties(root, "A", 19650, 19750, clusterInfo);
        ServerProperties followerProperties = TestCluster.createProperties(root, "B", 19660, 19760, clusterInfo);
        for (ServerProperties properties : List.of(leaderProperties, followerProperties)) {
            properties.setMinElectionTimeout(60_000);
            properties.setMaxElectionTimeout(61_000);
        }
        leaderProperties.setMaxTransferSize(2);
        Node leader = new Node(leaderProperties);
        Node follower = new Node(followerProperties);
        nodes = new ArrayList<>(List.of(leader, follower));
        leader.start();
        follower.start();
        FaultyTransport transport = TestCluster.installFaultyTransport(leader);
        transports.add(transport);

        seedSnapshot(leader, 3);
        seedSnapshot(follower, 4);
        leader.getContext().getExecutor().submit(() -> {
            leader.getContext().getDataManager().pendingLog(
                    LogFactory.createEntry(Log.NO_OP_TYPE, 5, 4, new byte[0]));
            leader.getContext().getDataManager().advanceCommitIndex(4);
            leader.getContext().advanceLastApplied(4);
            leader.changeToLeader(6);
            return null;
        }).get(5, TimeUnit.SECONDS);

        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            Integer matchIndex = leader.getContext().getExecutor()
                    .submit(() -> leader.getContext().getEndpoint("B").getMatchIndex())
                    .get(5, TimeUnit.SECONDS);
            if (matchIndex != null && matchIndex >= 5) {
                break;
            }
            sleep(20L);
        }
        assertEquals(5, leader.getContext().getEndpoint("B").getMatchIndex());
        assertEquals(5, leader.getContext().getDataManager().getCommitIndex());
        assertEquals(4, follower.getContext().getDataManager().getLastIncludeIndex());
        assertEquals(5, follower.getContext().getStateMachine().getApplied());

        List<Long> offsets = transport.snapshotOffsets("A", "B");
        assertTrue("matching committed prefixes must not require repeated snapshots from offset zero",
                offsets.size() <= 1);
        sleep(500L);
        assertEquals("snapshot attempts must stop after the follower matches the leader",
                offsets.size(), transport.snapshotOffsets("A", "B").size());
    }

    private static void seedSnapshot(Node node, int index) throws Exception {
        var context = node.getContext();
        context.getExecutor().submit(() -> {
            context.getStateMachine().set("snapshot-key", "snapshot-value");
            InstallSnapshotMessage snapshot = InstallSnapshotMessage.builder()
                    .sourceId("A").term(5).offset(0).done(true)
                    .lastIncludeIndex(index).lastIncludeTerm(5)
                    .chunk(context.getStateMachine().generateSnapshotData())
                    .build();
            if (!context.getDataManager().installSnapshot(snapshot, () -> context.applySnapshot(index))) {
                throw new AssertionError("snapshot installation was rejected");
            }
            return null;
        }).get(5, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            Integer installed = context.getExecutor()
                    .submit(() -> context.getDataManager().getLastIncludeIndex())
                    .get(5, TimeUnit.SECONDS);
            if (installed != null && installed == index && context.getStateMachine().getApplied() >= index) {
                return;
            }
            sleep(20L);
        }
        throw new AssertionError("snapshot[" + index + "] was not installed on " + node.getSelfId());
    }

    private static void awaitPendingRequests(Node node, int index, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            var context = node.getContext();
            if (context.getPendingSetCommandMap().containsKey(index)
                    && context.getPendingGetCommandMap().containsKey(index)) {
                return;
            }
            sleep(20L);
        }
        throw new AssertionError("requests at index " + index + " did not become pending");
    }

    private static void sleep(long millis) {
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("snapshot test was interrupted", e);
        }
    }

    private static void awaitStateValues(Node follower, Node leader) {
        for (int index = 0; index < 8; index++) {
            awaitAllStateValues(List.of(leader, follower), "snapshot-retry:" + index,
                    "value:" + index, WAIT);
        }
    }
}
