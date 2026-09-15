package cn.ttplatform.wh.integration;

import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitExactlyOneLeader;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitStateValue;
import static cn.ttplatform.wh.integration.support.ClusterConditions.leader;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.RaftKVClient;
import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.integration.support.TestCluster;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ClusterElectionIT {

    private static final int BASE_CLIENT_PORT = 18000;
    private static final int BASE_CONNECTOR_PORT = 18100;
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
    public void shouldElectExactlyOneLeaderOnColdStart() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
            BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        assertTrue(leader.getTerm() > 0);
    }

    @Test
    public void shouldElectNewLeaderAfterLeaderStopsAndCatchUpOldLeader() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
            BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        awaitExactlyOneLeader(nodes, WAIT);

        Node oldLeader = leader(nodes).orElseThrow();
        oldLeader.stop();
        Node newLeader = awaitExactlyOneLeader(nodes.stream().filter(node -> node != oldLeader).toList(), WAIT);
        assertNotEquals(oldLeader.getSelfId(), newLeader.getSelfId());

        RaftKVClient client = new DefaultRaftKVClient();
        client.connect("127.0.0.1", newLeader.getProperties().getPort());
        try {
            assertTrue(client.setSync("election-recovery", "ok", 5, TimeUnit.SECONDS));
        } finally {
            client.close();
        }

        awaitStateValue(newLeader, "election-recovery", "ok", WAIT);
        nodes.stream()
            .filter(node -> node != oldLeader && node != newLeader)
            .forEach(node -> awaitStateValue(node, "election-recovery", "ok", WAIT));

        Node recovered = TestCluster.restartNode(oldLeader);
        nodes.set(nodes.indexOf(oldLeader), recovered);
        awaitStateValue(recovered, "election-recovery", "ok", WAIT);
        assertFalse(recovered.isLeader());
    }
}
