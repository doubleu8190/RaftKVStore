package cn.ttplatform.wh.integration;

import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitAllStateValues;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitExactlyOneLeader;
import static cn.ttplatform.wh.integration.support.ClusterConditions.leader;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.RaftKVClient;
import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.integration.support.TestCluster;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ClusterReplicationIT {

    private static final int BASE_CLIENT_PORT = 18200;
    private static final int BASE_CONNECTOR_PORT = 18300;
    private static final Duration WAIT = Duration.ofSeconds(10);

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private List<Node> nodes;

    @After
    public void tearDown() {
        if (nodes != null) {
            nodes.forEach(Node::stop);
        }
    }

    @Test
    public void shouldReplicateSetAndGetAcrossAllNodes() throws Exception {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        awaitExactlyOneLeader(nodes, WAIT);

        Node leader = leader(nodes).orElseThrow();
        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", leader.getProperties().getPort());
            assertTrue(client.setSync("user:1", "alice", 5, TimeUnit.SECONDS));
        }

        awaitAllStateValues(nodes, "user:1", "alice", WAIT);
        for (Node node : nodes) {
            assertTrue(node.getContext().getDataManager().getCommitIndex() >= 1);
        }

        ExecutorService readers = Executors.newFixedThreadPool(8);
        try (RaftKVClient readClient = new DefaultRaftKVClient()) {
            readClient.connect("127.0.0.1", leader.getProperties().getPort());
            List<Future<String>> reads = new ArrayList<>();
            for (int i = 0; i < 48; i++) {
                reads.add(readers.submit(() -> readClient.getSync("user:1", 5, TimeUnit.SECONDS)));
            }
            for (Future<String> read : reads) {
                assertEquals("alice", read.get(10, TimeUnit.SECONDS));
            }
        } finally {
            readers.shutdownNow();
        }
    }

    @Test
    public void shouldContinueWritesAfterFollowerStopsAndCatchesUp() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(), BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        awaitExactlyOneLeader(nodes, WAIT);
        Node follower = nodes.stream().filter(node -> !node.isLeader()).findFirst().orElseThrow();
        follower.stop();
        Node leader = leader(nodes).orElseThrow();
        RaftKVClient client = new DefaultRaftKVClient();
        try (client) {
            client.connect("127.0.0.1", leader.getProperties().getPort());
            assertTrue(client.setSync("follower-recovery", "ok", 5, TimeUnit.SECONDS));
        }

        awaitAllStateValues(nodes.stream().filter(node -> node != follower).toList(),
                "follower-recovery", "ok", WAIT);
        Node recovered = cn.ttplatform.wh.integration.support.TestCluster.restartNode(follower);
        nodes.set(nodes.indexOf(follower), recovered);
        awaitAllStateValues(nodes, "follower-recovery", "ok", WAIT);
    }
}
