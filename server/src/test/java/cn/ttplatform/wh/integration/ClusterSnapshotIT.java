package cn.ttplatform.wh.integration;

import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitAllStateValues;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitExactlyOneLeader;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitLastIncludedIndex;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitStateValue;
import static cn.ttplatform.wh.constant.DistributableType.INSTALL_SNAPSHOT;
import static cn.ttplatform.wh.constant.DistributableType.INSTALL_SNAPSHOT_RESULT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.RaftKVClient;
import cn.ttplatform.wh.group.FaultyTransport;
import cn.ttplatform.wh.integration.support.TestCluster;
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
        client.connect("127.0.0.1", leader.getProperties().getPort());
        try {
            for (int index = 0; index < 8; index++) {
                String key = "snapshot:" + index;
                keys.add(key);
                assertTrue(client.setSync(key, "value:" + index, 5, TimeUnit.SECONDS));
            }
        } finally {
            client.close();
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
        client.connect("127.0.0.1", leader.getProperties().getPort());
        try {
            for (int index = 0; index < 8; index++) {
                assertTrue(client.setSync("snapshot-retry:" + index, "value:" + index,
                    5, TimeUnit.SECONDS));
            }
        } finally {
            client.close();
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
        client.connect("127.0.0.1", leader.getProperties().getPort());
        try {
            for (int index = 0; index < 8; index++) {
                assertTrue(client.setSync("snapshot-response-retry:" + index, "value:" + index,
                    5, TimeUnit.SECONDS));
            }
        } finally {
            client.close();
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

    private static void awaitStateValues(Node follower, Node leader) {
        for (int index = 0; index < 8; index++) {
            awaitAllStateValues(List.of(leader, follower), "snapshot-retry:" + index,
                "value:" + index, WAIT);
        }
    }
}
