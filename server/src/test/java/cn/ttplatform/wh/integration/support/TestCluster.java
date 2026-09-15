package cn.ttplatform.wh.integration.support;

import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.config.RunMode;
import cn.ttplatform.wh.group.FaultyTransport;
import cn.ttplatform.wh.config.ServerProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public final class TestCluster {

    private static final String[] NODE_IDS = {"A", "B", "C"};

    private TestCluster() {
    }

    public static List<Node> startThreeNodes(Path root, int baseClientPort, int baseConnectorPort) {
        return startThreeNodes(root, baseClientPort, baseConnectorPort, 1024 * 1024, 10240);
    }

    public static List<Node> startThreeNodes(Path root, int baseClientPort, int baseConnectorPort,
                                             int snapshotGenerateThreshold, int maxTransferSize) {
        String clusterInfo = IntStream.range(0, NODE_IDS.length)
            .mapToObj(index -> String.format("%s,127.0.0.1,%d,%d", NODE_IDS[index],
                baseClientPort + index * 10, baseConnectorPort + index * 10))
            .collect(Collectors.joining(" "));

        List<Node> nodes = new ArrayList<>();
        for (int index = 0; index < NODE_IDS.length; index++) {
            nodes.add(createNode(root, NODE_IDS[index], baseClientPort + index * 10,
                baseConnectorPort + index * 10, clusterInfo, snapshotGenerateThreshold, maxTransferSize));
        }
        nodes.forEach(Node::start);
        return nodes;
    }

    public static Node restartNode(Node stoppedNode) {
        ServerProperties properties = stoppedNode.getProperties();
        properties.setMode(RunMode.CLUSTER);
        Path base = properties.getBase().toPath();
        String nodeId = stoppedNode.getSelfId();
        Node node = new Node(TestCluster.createProperties(base.getParent(), nodeId,
            properties.getPort(), properties.getConnectorPort(), properties.getClusterInfo(),
            properties.getSnapshotGenerateThreshold(), properties.getMaxTransferSize()));
        node.start();
        return node;
    }

    /**
     * Start a node in bootstrap/singleton mode. A member-change command sends
     * a {@code SyncingCommand} to this node's client port; the command switches
     * it into cluster mode before any Raft traffic is exchanged.
     */
    public static Node startSingletonNode(Path root, String nodeId, int clientPort,
                                          int connectorPort) {
        ServerProperties properties = createProperties(root, nodeId, clientPort, connectorPort, null);
        properties.setMode(RunMode.SINGLETON);
        properties.setClusterInfo(null);
        Node node = new Node(properties);
        node.start();
        return node;
    }

    public static ServerProperties createProperties(Path root, String nodeId, int clientPort,
                                                    int connectorPort, String clusterInfo) {
        return createProperties(root, nodeId, clientPort, connectorPort, clusterInfo,
            1024 * 1024, 10240);
    }

    public static ServerProperties createProperties(Path root, String nodeId, int clientPort,
                                                    int connectorPort, String clusterInfo,
                                                    int snapshotGenerateThreshold, int maxTransferSize) {
        try {
            Path base = root.resolve(nodeId);
            Files.createDirectories(base);
            ServerProperties properties = new ServerProperties();
            properties.setNodeId(nodeId);
            properties.setMode(RunMode.CLUSTER);
            properties.setHost("127.0.0.1");
            properties.setPort(clientPort);
            properties.setConnectorHost("127.0.0.1");
            properties.setConnectorPort(connectorPort);
            properties.setClusterInfo(clusterInfo);
            properties.setBase(base.toFile());
            properties.setMinElectionTimeout(150);
            properties.setMaxElectionTimeout(300);
            properties.setLogReplicationDelay(20);
            properties.setLogReplicationInterval(20);
            properties.setLogReplicationCoalesceInterval(10);
            properties.setSynLogFlush(true);
            properties.setSnapshotGenerateThreshold(snapshotGenerateThreshold);
            properties.setMaxTransferSize(maxTransferSize);
            return properties;
        } catch (IOException e) {
            throw new UncheckedIOException("failed to create test data directory", e);
        }
    }

    private static Node createNode(Path root, String nodeId, int clientPort,
                                   int connectorPort, String clusterInfo) {
        ServerProperties properties = createProperties(root, nodeId, clientPort, connectorPort, clusterInfo);
        return new Node(properties);
    }

    private static Node createNode(Path root, String nodeId, int clientPort,
                                   int connectorPort, String clusterInfo,
                                   int snapshotGenerateThreshold, int maxTransferSize) {
        ServerProperties properties = createProperties(root, nodeId, clientPort, connectorPort, clusterInfo,
            snapshotGenerateThreshold, maxTransferSize);
        return new Node(properties);
    }

    public static FaultyTransport installFaultyTransport(Node node) {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "faulty-transport-" + node.getSelfId());
            thread.setDaemon(true);
            return thread;
        });
        FaultyTransport transport = new FaultyTransport(node.getSelfId(), node.getContext().getConnector(), scheduler);
        node.getContext().setConnector(transport);
        return transport;
    }

    public static List<FaultyTransport> installFaultyTransports(List<Node> nodes) {
        return nodes.stream().map(TestCluster::installFaultyTransport).collect(Collectors.toList());
    }

    public static void partition(List<FaultyTransport> transports, Set<String> left, Set<String> right) {
        transports.forEach(transport -> transport.partition(left, right));
    }

    public static void closeTransport(FaultyTransport transport) {
        transport.close();
    }
}
