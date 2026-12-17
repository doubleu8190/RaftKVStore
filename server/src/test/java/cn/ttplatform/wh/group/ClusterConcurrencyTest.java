package cn.ttplatform.wh.group;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.support.FixedSizeLinkedBufferPool;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class ClusterConcurrencyTest {

    @Test(timeout = 20_000L)
    public void shouldReadMembershipTablesWhileConfigurationsChange() throws Exception {
        ServerProperties properties = new ServerProperties();
        properties.setNodeId("A");
        properties.setClusterInfo("A,127.0.0.1,20000,20100 B,127.0.0.1,20010,20110 C,127.0.0.1,20020,20120");
        GlobalContext context = GlobalContext.builder()
                .properties(properties)
                .linkedBufferPool(new FixedSizeLinkedBufferPool(16))
                .build();
        Cluster cluster = new Cluster(context);
        EndpointMetaData a = new EndpointMetaData("A,127.0.0.1,20000,20100");
        EndpointMetaData b = new EndpointMetaData("B,127.0.0.1,20010,20110");
        EndpointMetaData c = new EndpointMetaData("C,127.0.0.1,20020,20120");
        EndpointMetaData d = new EndpointMetaData("D,127.0.0.1,20030,20130");
        Map<String, Endpoint> first = Map.of("A", new Endpoint(a), "B", new Endpoint(b), "C", new Endpoint(c));
        Map<String, Endpoint> second = Map.of("A", new Endpoint(a), "B", new Endpoint(b), "D", new Endpoint(d));

        ExecutorService readers = Executors.newFixedThreadPool(4);
        AtomicBoolean running = new AtomicBoolean(true);
        List<Future<?>> tasks = new ArrayList<>();
        for (int reader = 0; reader < 4; reader++) {
            tasks.add(readers.submit(() -> {
                while (running.get()) {
                    assertNotNull(cluster.find("A"));
                    assertNotNull(cluster.getAllEndpointExceptSelf());
                    assertNotNull(cluster.getAllEndpointMetaData());
                    assertNotNull(cluster.getNewConfigMap());
                    assertNotNull(cluster.getOldConfigStr());
                    assertNotNull(cluster.getNewConfigStr());
                    cluster.isVoter("B");
                    cluster.hasVotingMajority(1, 1);
                    cluster.hasReplicationQuorum(endpoint -> true);
                    cluster.getNewCommitIndexFromOldConfig();
                    cluster.getNewCommitIndexFromNewConfig();
                }
            }));
        }
        try {
            for (int iteration = 0; iteration < 5_000; iteration++) {
                int slot = iteration % 4;
                if (slot == 0) {
                    cluster.setPhase(Phase.OLD_NEW);
                    cluster.setNewConfigMap(first);
                } else if (slot == 1) {
                    cluster.setPhase(Phase.NEW);
                    cluster.setNewConfigMap(second);
                } else if (slot == 2) {
                    cluster.setPhase(Phase.STABLE);
                    cluster.replaceOldConfig(Set.of(a, b, c, d));
                    cluster.clearNewConfig();
                } else {
                    cluster.setPhase(Phase.OLD_NEW);
                    cluster.setNewConfigMap(second);
                    cluster.exchangeConfig();
                }
            }
            cluster.setPhase(Phase.STABLE);
            cluster.setNewConfigMap(first);
            cluster.exchangeConfig();
            assertEquals(Phase.STABLE, cluster.getPhase());
            assertTrue(cluster.inOldConfig("A"));
            assertTrue(cluster.inOldConfig("B"));
            assertTrue(cluster.inOldConfig("C"));
        } finally {
            running.set(false);
            readers.shutdownNow();
            readers.awaitTermination(5, TimeUnit.SECONDS);
        }
        for (Future<?> task : tasks) {
            task.get(5, TimeUnit.SECONDS);
        }
    }
}
