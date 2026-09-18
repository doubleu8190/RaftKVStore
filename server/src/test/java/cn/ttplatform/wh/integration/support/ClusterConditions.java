package cn.ttplatform.wh.integration.support;

import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.config.RunMode;
import cn.ttplatform.wh.group.Phase;
import cn.ttplatform.wh.role.Follower;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.Assert;

public final class ClusterConditions {

    private static final long POLL_INTERVAL_MS = 20L;
    private static final long LEADER_STABILITY_WINDOW_MS = 200L;

    private ClusterConditions() {
    }

    public static Optional<Node> leader(List<Node> nodes) {
        return nodes.stream().filter(Node::isLeader).findFirst();
    }

    public static void awaitLeader(List<Node> nodes, Duration timeout) {
        await("a single leader", nodes, timeout, cluster -> leader(cluster).isPresent());
    }

    public static void awaitNoLeader(List<Node> nodes, Duration timeout) {
        await("no leader", nodes, timeout, cluster -> leader(cluster).isEmpty());
    }

    public static Node awaitExactlyOneLeader(List<Node> nodes, Duration timeout) {
        long deadline = deadline(timeout);
        Node observedLeader = null;
        int observedTerm = -1;
        long stableSince = 0L;
        while (System.nanoTime() < deadline) {
            Node candidate = stableLeader(nodes);
            if (candidate == null) {
                observedLeader = null;
                observedTerm = -1;
                stableSince = 0L;
                sleep();
                continue;
            }
            if (candidate != observedLeader || candidate.getTerm() != observedTerm) {
                observedLeader = candidate;
                observedTerm = candidate.getTerm();
                stableSince = System.nanoTime();
            } else if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stableSince)
                    >= LEADER_STABILITY_WINDOW_MS) {
                return candidate;
            }
            sleep();
        }
        throw enrich(null, "a stable single leader", nodes);
    }

    /**
     * A single leader observation is not enough during cold start: two
     * elections can overlap for a few milliseconds and a test may otherwise
     * send its first command to the leader from the superseded term.  Require
     * all live nodes to agree on the term and leader id before accepting the
     * observation.
     */
    private static Node stableLeader(List<Node> nodes) {
        List<Node> leaders = nodes.stream().filter(Node::isLeader).toList();
        if (leaders.size() != 1) {
            return null;
        }
        Node candidate = leaders.getFirst();
        for (Node node : nodes) {
            if (!node.isStart() || node.getTerm() != candidate.getTerm()) {
                return null;
            }
            if (node != candidate) {
                if (!node.isFollower() || !candidate.getSelfId().equals(((Follower) node.getRole()).getLeaderId())) {
                    return null;
                }
            }
        }
        return candidate;
    }

    public static void awaitStateValue(Node node, String key, String expected, Duration timeout) {
        long deadline = deadline(timeout);
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                Assert.assertEquals(expected, node.getContext().getStateMachine().get(key));
                return;
            } catch (AssertionError e) {
                lastError = e;
                sleep();
            }
        }
        throw enrich(lastError, "state value on node " + node.getSelfId(), node);
    }

    public static void awaitCommitIndex(Node node, int expected, Duration timeout) {
        long deadline = deadline(timeout);
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                Assert.assertTrue(node.getContext().getDataManager().getCommitIndex() >= expected);
                return;
            } catch (AssertionError e) {
                lastError = e;
                sleep();
            }
        }
        throw enrich(lastError, "commit index on node " + node.getSelfId(), node);
    }

    public static void awaitLastIncludedIndex(Node node, int expected, Duration timeout) {
        long deadline = deadline(timeout);
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                Assert.assertTrue(node.getContext().getDataManager().getLastIncludeIndex() >= expected);
                return;
            } catch (AssertionError e) {
                lastError = e;
                sleep();
            }
        }
        throw enrich(lastError, "snapshot lastIncludedIndex on node " + node.getSelfId(), node);
    }

    public static void awaitPhase(Node node, Phase expected, Duration timeout) {
        long deadline = deadline(timeout);
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                Assert.assertEquals(expected, node.getContext().currentPhase());
                return;
            } catch (AssertionError e) {
                lastError = e;
                sleep();
            }
        }
        throw enrich(lastError, "phase " + expected + " on node " + node.getSelfId(), node);
    }

    public static void awaitMode(Node node, RunMode expected, Duration timeout) {
        long deadline = deadline(timeout);
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                Assert.assertEquals(expected, node.getMode());
                return;
            } catch (AssertionError e) {
                lastError = e;
                sleep();
            }
        }
        throw enrich(lastError, "mode " + expected + " on node " + node.getSelfId(), node);
    }

    public static void awaitAllStateValues(List<Node> nodes, String key, String expected, Duration timeout) {
        for (Node node : nodes) {
            awaitStateValue(node, key, expected, timeout);
        }
    }

    private static void await(String description, List<Node> nodes, Duration timeout,
                              ClusterPredicate predicate) {
        long deadline = deadline(timeout);
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                Assert.assertTrue(predicate.test(nodes));
                return;
            } catch (AssertionError e) {
                lastError = e;
                sleep();
            }
        }
        throw enrich(lastError, description, nodes);
    }

    private static long deadline(Duration timeout) {
        return System.nanoTime() + TimeUnit.NANOSECONDS.convert(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static void sleep() {
        try {
            TimeUnit.MILLISECONDS.sleep(POLL_INTERVAL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("waiting for cluster condition was interrupted", e);
        }
    }

    private static AssertionError enrich(AssertionError cause, String description, List<Node> nodes) {
        AssertionError error = new AssertionError("Timed out waiting for " + description + dump(nodes), cause);
        return error;
    }

    private static AssertionError enrich(AssertionError cause, String description, Node node) {
        AssertionError error = new AssertionError("Timed out waiting for " + description + dump(List.of(node)), cause);
        return error;
    }

    private static String dump(List<Node> nodes) {
        return ClusterDumper.dump(nodes);
    }

    private interface ClusterPredicate {
        boolean test(List<Node> nodes);
    }
}
