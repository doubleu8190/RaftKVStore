package cn.ttplatform.wh.integration.process;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.DefaultRaftKVClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Process-level crash and restart tests.
 *
 * <p>This integration test is slower than the in-process suite and starts
 * real JVMs. Failsafe's 30 second default timeout is too short for cold CI
 * machines, so the harness owns its own bounded waits and Failsafe uses a
 * generous global timeout configured in {@code server/pom.xml}.</p>
 */
public class ProcessClusterIT {

    private static final Duration LEADER_WAIT = Duration.ofSeconds(20);

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void shouldRestartFollowerAndLeaderWithoutLosingCommittedWrites() throws Exception {
        Path root = temporaryFolder.getRoot().toPath().resolve("process-cluster");
        try (ProcessCluster cluster = ProcessCluster.start(root)) {
            String firstLeader = cluster.awaitLeader(LEADER_WAIT);
            write(cluster, firstLeader, "process:follower", "before");
            awaitValueOnAllLiveNodes(cluster, "process:follower", "before");

            String follower = List.of("A", "B", "C").stream()
                .filter(nodeId -> !nodeId.equals(firstLeader))
                .findFirst()
                .orElseThrow();
            cluster.killNode(follower);
            write(cluster, firstLeader, "process:restart", "follower-crash");
            cluster.restartNode(follower);
            cluster.awaitLeader(LEADER_WAIT);
            awaitValueOnAllLiveNodes(cluster, "process:restart", "follower-crash");

            String secondLeader = cluster.awaitLeader(LEADER_WAIT);
            write(cluster, secondLeader, "process:leader", "leader-crash");
            awaitValueOnAllLiveNodes(cluster, "process:leader", "leader-crash");

            cluster.killNode(secondLeader);
            String thirdLeader = cluster.awaitLeader(LEADER_WAIT);
            write(cluster, thirdLeader, "process:after-leader-crash", "committed");
            cluster.restartNode(secondLeader);
            cluster.awaitLeader(LEADER_WAIT);
            awaitValueOnAllLiveNodes(cluster, "process:after-leader-crash", "committed");
        }
    }

    private void write(ProcessCluster cluster, String nodeId, String key, String value) throws Exception {
        try (DefaultRaftKVClient client = new DefaultRaftKVClient()) {
            client.connect("127.0.0.1", cluster.node(nodeId).clientPort());
            assertTrue(client.setSync(key, value, 5, TimeUnit.SECONDS));
        }
    }

    private void awaitValueOnAllLiveNodes(ProcessCluster cluster, String key, String expected)
        throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                for (ProcessCluster.ProcessNode node : cluster.nodes()) {
                    if (!node.isAlive()) {
                        continue;
                    }
                    assertEquals(expected, readLocal(node, key));
                }
                return;
            } catch (AssertionError | RuntimeException e) {
                lastError = e instanceof AssertionError assertionError
                    ? assertionError
                    : new AssertionError(e.getMessage(), e);
                TimeUnit.MILLISECONDS.sleep(100L);
            }
        }
        throw lastError == null
            ? new AssertionError("timed out waiting for " + key)
            : lastError;
    }

    private String readLocal(ProcessCluster.ProcessNode node, String key) {
        try (DefaultRaftKVClient client = new DefaultRaftKVClient()) {
            client.connect("127.0.0.1", node.clientPort());
            return client.getLocalSync(key, 2, TimeUnit.SECONDS);
        }
    }
}
