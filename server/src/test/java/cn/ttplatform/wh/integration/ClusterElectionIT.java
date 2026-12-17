package cn.ttplatform.wh.integration;

import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitExactlyOneLeader;
import static cn.ttplatform.wh.integration.support.ClusterConditions.awaitStateValue;
import static cn.ttplatform.wh.integration.support.ClusterConditions.leader;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.RaftKVClient;
import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.data.DataManager;
import cn.ttplatform.wh.group.FaultyTransport;
import cn.ttplatform.wh.integration.support.TestCluster;
import cn.ttplatform.wh.message.RequestVoteMessage;
import cn.ttplatform.wh.role.Follower;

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
        try (client) {
            client.connect("127.0.0.1", newLeader.getProperties().getPort());
            assertTrue(client.setSync("election-recovery", "ok", 5, TimeUnit.SECONDS));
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

    @Test
    public void shouldKeepGrantedVoteForTheRestOfTheTerm() {
        nodes = TestCluster.startThreeNodes(temporaryFolder.getRoot().toPath(),
                BASE_CLIENT_PORT, BASE_CONNECTOR_PORT);
        Node leader = awaitExactlyOneLeader(nodes, WAIT);
        Node voter = nodes.stream().filter(node -> node != leader).findFirst().orElseThrow();
        Node otherCandidate = nodes.stream()
                .filter(node -> node != leader && node != voter)
                .findFirst().orElseThrow();

        leader.stop();
        otherCandidate.stop();
        FaultyTransport transport = TestCluster.installFaultyTransport(voter);
        transport.dropAllMessages();
        try {
            // Let the heartbeat guard of the voter expire.  No peer is
            // running, and the pre-vote phase never advances the term.
            sleep(voter.getProperties().getMinElectionTimeout() + 100L);
            // The voter may already hold a vote of its own for the current
            // term.  A higher term starts a fresh election record, so the
            // result does not depend on which votes happened earlier.
            int term = voter.getTerm() + 1;
            injectVoteRequest(voter, leader.getSelfId(), term);
            awaitVoteTo(voter, leader.getSelfId(), WAIT);
            assertEquals(term, voter.getTerm());
            assertEquals("the vote must be durable, not only held in memory",
                    leader.getSelfId(), voter.getPersistedVoteTo());

            // An election timeout runs the pre-vote phase, which must not
            // clear a vote that was already granted in the same term.
            voter.getContext().electionTimeoutTask();
            sleep(voter.getProperties().getMaxElectionTimeout() * 2L);
            assertEquals(term, voter.getTerm());
            assertEquals("pre-vote must keep the recorded vote",
                    leader.getSelfId(), grantedVote(voter));

            voter.stop();
            Node restarted = TestCluster.restartNode(voter);
            nodes.set(nodes.indexOf(voter), restarted);
            FaultyTransport restartedTransport = TestCluster.installFaultyTransport(restarted);
            restartedTransport.dropAllMessages();
            try {
                assertEquals("a restart must restore the vote of the current term",
                        leader.getSelfId(), restarted.getPersistedVoteTo());
                assertEquals(leader.getSelfId(), grantedVote(restarted));

                injectVoteRequest(restarted, otherCandidate.getSelfId(), restarted.getTerm());
                sleep(500L);
                assertEquals("one term must not grant a second vote to another candidate",
                        leader.getSelfId(), grantedVote(restarted));
                assertEquals(leader.getSelfId(), restarted.getPersistedVoteTo());
            } finally {
                restartedTransport.close();
            }
        } finally {
            transport.close();
        }
    }

    @Test
    public void shouldReplaceLongerVoteWithShorterNodeIdAcrossRestart() throws Exception {
        ServerProperties properties = TestCluster.createProperties(temporaryFolder.getRoot().toPath(),
                "A", 19300, 19310,
                "A,127.0.0.1,19300,19310 B-long,127.0.0.1,1,1 A-long,127.0.0.1,1,1");
        properties.setMinElectionTimeout(60_000);
        properties.setMaxElectionTimeout(61_000);
        Node node = new Node(properties);
        nodes = new java.util.ArrayList<>(List.of(node));
        node.start();
        try {
            injectVoteRequest(node, "B-long", 5);
            awaitVoteTo(node, "B-long", WAIT);
            assertEquals("B-long", node.getPersistedVoteTo());

            node.getContext().getExecutor().submit(() -> {
                node.getContext().startElection(6);
                return null;
            }).get(5, TimeUnit.SECONDS);
            assertTrue(node.isCandidate());
            assertEquals("A", node.getPersistedVoteTo());
        } finally {
            node.stop();
        }

        Node restarted = new Node(properties);
        nodes.set(0, restarted);
        restarted.start();
        try {
            assertEquals(6, restarted.getTerm());
            assertEquals("A", grantedVote(restarted));
            assertEquals("the shorter node id must replace the old bytes on disk",
                    "A", restarted.getPersistedVoteTo());

            injectVoteRequest(restarted, "A-long", 6);
            sleep(500L);
            assertEquals("a stale longer id with the same prefix must not match the new vote",
                    "A", grantedVote(restarted));
            assertEquals("A", restarted.getPersistedVoteTo());
        } finally {
            restarted.stop();
        }
    }

    private static void injectVoteRequest(Node voter, String candidateId, int term) {
        DataManager dataManager = voter.getContext().getDataManager();
        RequestVoteMessage message = RequestVoteMessage.builder()
                .term(term)
                .lastLogIndex(dataManager.getIndexOfLastLog())
                .lastLogTerm(dataManager.getTermOfLastLog())
                .build();
        message.setSourceId(candidateId);
        voter.getContext().getDistributor().distribute(message);
    }

    private static void awaitVoteTo(Node node, String expected, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (expected.equals(grantedVote(node))) {
                return;
            }
            sleep(20L);
        }
        fail("the vote was not recorded as " + expected + ", current vote is " + grantedVote(node));
    }

    private static String grantedVote(Node node) {
        return node.isFollower() ? ((Follower) node.getRole()).getVoteTo() : null;
    }

    private static void sleep(long millis) {
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("election test was interrupted", e);
        }
    }
}
