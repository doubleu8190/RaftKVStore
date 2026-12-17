package cn.ttplatform.wh.config;

import static org.junit.Assert.assertThrows;

import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.group.EndpointMetaData;
import cn.ttplatform.wh.integration.support.TestCluster;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ConfigValidationTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void shouldAcceptDefaultProperties() {
        new ServerProperties().validate();
    }

    @Test
    public void shouldAcceptTestClusterConfiguration() {
        Path root = temporaryFolder.getRoot().toPath();
        String clusterInfo = "A,127.0.0.1,19000,19100 B,127.0.0.1,19010,19110 C,127.0.0.1,19020,19120";
        TestCluster.createProperties(root, "A", 19000, 19100, clusterInfo).validate();
        TestCluster.createProperties(root, "B", 19010, 19110, clusterInfo).validate();
        TestCluster.createProperties(root, "C", 19020, 19120, clusterInfo).validate();
    }

    @Test
    public void shouldAcceptProcessClusterConfiguration() throws IOException {
        File config = temporaryFolder.newFile("process-cluster.properties");
        Files.writeString(config.toPath(), String.join("\n",
            "nodeId=A",
            "mode=cluster",
            "host=127.0.0.1",
            "port=6666",
            "connectorHost=127.0.0.1",
            "connectorPort=6665",
            "clusterInfo=A,127.0.0.1,6666,6665 B,127.0.0.1,6676,6675 C,127.0.0.1,6686,6685",
            "minElectionTimeout=250",
            "maxElectionTimeout=450",
            "logReplicationDelay=25",
            "logReplicationInterval=25",
            "logReplicationCoalesceInterval=10",
            "snapshotGenerateThreshold=100000000",
            "maxTransferLogs=500",
            "maxTransferSize=10240",
            "synLogFlush=true",
            "tcpNoDelay=true"), StandardCharsets.UTF_8);

        new ServerProperties(config.getAbsolutePath()).validate();
    }

    @Test
    public void shouldAcceptSingletonWithoutClusterInfo() {
        ServerProperties properties = new ServerProperties();
        properties.setMode(RunMode.SINGLETON);
        properties.setClusterInfo(null);
        properties.validate();
    }

    @Test
    public void shouldAcceptAuditClusterInfoWithSharedPorts() {
        clusterProperties("A", "A,127.0.0.1,19000,19100 B,127.0.0.1,1,1 C,127.0.0.1,1,1").validate();
    }

    @Test
    public void shouldAcceptNodeIdMissingFromClusterInfo() {
        clusterProperties("D", "C,127.0.0.1,19020,19120").validate();
    }

    @Test
    public void shouldAcceptPortBoundariesAndZeroSnapshotThreshold() {
        ServerProperties properties = new ServerProperties();
        properties.setPort(1);
        properties.setConnectorPort(65535);
        properties.setSnapshotGenerateThreshold(0);
        properties.setReadIdleTimeout(0);
        properties.setWriteIdleTimeout(0);
        properties.setAllIdleTimeout(0);
        properties.setLogReplicationDelay(0);
        properties.setLogReplicationCoalesceInterval(0);
        properties.setMaxTransferSize(2);
        properties.setMaxPendingSetCommands(1);
        properties.validate();

        ServerProperties otherBoundary = new ServerProperties();
        otherBoundary.setPort(65535);
        otherBoundary.setConnectorPort(1);
        otherBoundary.setMinElectionTimeout(60_000);
        otherBoundary.setMaxElectionTimeout(61_000);
        otherBoundary.validate();
    }

    @Test
    public void shouldAcceptNodeIdBoundaryAndUtf8Bytes() {
        ServerProperties ascii = new ServerProperties();
        ascii.setNodeId("a".repeat(120));
        ascii.validate();

        ServerProperties chinese = new ServerProperties();
        chinese.setNodeId("中".repeat(40));
        chinese.validate();
    }

    @Test
    public void shouldRejectInvalidNodeId() {
        assertInvalid(nodeIdProperties(null));
        assertInvalid(nodeIdProperties(""));
        assertInvalid(nodeIdProperties("   "));
        assertInvalid(nodeIdProperties("A B"));
        assertInvalid(nodeIdProperties("A\tB"));
        assertInvalid(nodeIdProperties("A,B"));
        assertInvalid(nodeIdProperties("a".repeat(121)));
        assertInvalid(nodeIdProperties("中".repeat(41)));
    }

    @Test
    public void shouldRejectInvalidPorts() {
        for (int port : new int[] {-1, 0, 65536}) {
            ServerProperties properties = new ServerProperties();
            properties.setPort(port);
            assertInvalid(properties);

            ServerProperties connector = new ServerProperties();
            connector.setConnectorPort(port);
            assertInvalid(connector);
        }
        assertInvalid(clusterProperties("A", "A,127.0.0.1,0,19100"));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,19000,65536"));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,-1,19100"));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,19000,x"));
    }

    @Test
    public void shouldRejectInvalidElectionTimeouts() {
        ServerProperties minZero = new ServerProperties();
        minZero.setMinElectionTimeout(0);
        assertInvalid(minZero);

        ServerProperties maxZero = new ServerProperties();
        maxZero.setMaxElectionTimeout(0);
        assertInvalid(maxZero);

        ServerProperties equal = new ServerProperties();
        equal.setMinElectionTimeout(4000);
        equal.setMaxElectionTimeout(4000);
        assertInvalid(equal);

        ServerProperties reversed = new ServerProperties();
        reversed.setMinElectionTimeout(4000);
        reversed.setMaxElectionTimeout(3000);
        assertInvalid(reversed);
    }

    @Test
    public void shouldRejectInvalidThreadAndPoolSettings() {
        for (String field : new String[] {"bossThreads", "workerThreads", "backlog", "linkedBuffPoolSize",
            "byteBufferPoolSize"}) {
            for (int value : new int[] {-1, 0}) {
                ServerProperties properties = new ServerProperties();
                switch (field) {
                    case "bossThreads" -> properties.setBossThreads(value);
                    case "workerThreads" -> properties.setWorkerThreads(value);
                    case "backlog" -> properties.setBacklog(value);
                    case "linkedBuffPoolSize" -> properties.setLinkedBuffPoolSize(value);
                    case "byteBufferPoolSize" -> properties.setByteBufferPoolSize(value);
                    default -> throw new IllegalStateException(field);
                }
                assertInvalid(properties);
            }
        }
    }

    @Test
    public void shouldRejectInvalidReplicationAndStorageSettings() {
        ServerProperties maxTransferLogs = new ServerProperties();
        maxTransferLogs.setMaxTransferLogs(0);
        assertInvalid(maxTransferLogs);

        ServerProperties maxTransferSizeZero = new ServerProperties();
        maxTransferSizeZero.setMaxTransferSize(0);
        assertInvalid(maxTransferSizeZero);

        ServerProperties maxTransferSizeNegative = new ServerProperties();
        maxTransferSizeNegative.setMaxTransferSize(-1);
        assertInvalid(maxTransferSizeNegative);

        ServerProperties maxTransferSizeTooLarge = new ServerProperties();
        maxTransferSizeTooLarge.setMaxTransferSize(ServerProperties.MAX_TRANSFER_SIZE + 1);
        assertInvalid(maxTransferSizeTooLarge);

        ServerProperties blockSize = new ServerProperties();
        blockSize.setBlockSize(0);
        assertInvalid(blockSize);

        ServerProperties blockCacheSize = new ServerProperties();
        blockCacheSize.setBlockCacheSize(0);
        assertInvalid(blockCacheSize);

        ServerProperties byteBufferSizeLimit = new ServerProperties();
        byteBufferSizeLimit.setByteBufferSizeLimit(0);
        assertInvalid(byteBufferSizeLimit);

        ServerProperties blockFlushInterval = new ServerProperties();
        blockFlushInterval.setBlockFlushInterval(0);
        assertInvalid(blockFlushInterval);

        ServerProperties logIndexCacheSize = new ServerProperties();
        logIndexCacheSize.setLogIndexCacheSize(0);
        assertInvalid(logIndexCacheSize);

        ServerProperties logReplicationInterval = new ServerProperties();
        logReplicationInterval.setLogReplicationInterval(0);
        assertInvalid(logReplicationInterval);

        ServerProperties logReplicationDelay = new ServerProperties();
        logReplicationDelay.setLogReplicationDelay(-1);
        assertInvalid(logReplicationDelay);

        ServerProperties coalesceInterval = new ServerProperties();
        coalesceInterval.setLogReplicationCoalesceInterval(-1);
        assertInvalid(coalesceInterval);

        ServerProperties snapshotThreshold = new ServerProperties();
        snapshotThreshold.setSnapshotGenerateThreshold(-1);
        assertInvalid(snapshotThreshold);

        ServerProperties lazyFlushInterval = new ServerProperties();
        lazyFlushInterval.setLazyFlushInterval(0);
        assertInvalid(lazyFlushInterval);

        for (double threshold : new double[] {0D, -0.1D, Double.NaN, Double.POSITIVE_INFINITY}) {
            ServerProperties lazyFlushThreshold = new ServerProperties();
            lazyFlushThreshold.setLazyFlushThreshold(threshold);
            assertInvalid(lazyFlushThreshold);
        }

        ServerProperties pendingSetCommands = new ServerProperties();
        pendingSetCommands.setMaxPendingSetCommands(0);
        assertInvalid(pendingSetCommands);

        ServerProperties negativeIdleTimeout = new ServerProperties();
        negativeIdleTimeout.setReadIdleTimeout(-1);
        assertInvalid(negativeIdleTimeout);

        ServerProperties zeroIdleTimeout = new ServerProperties();
        zeroIdleTimeout.setWriteIdleTimeout(0);
        zeroIdleTimeout.setAllIdleTimeout(0);
        zeroIdleTimeout.validate();
    }

    @Test
    public void shouldRejectInvalidHostModeAndBase() {
        for (String host : new String[] {null, "", "  ", "bad host", "a,b"}) {
            ServerProperties properties = new ServerProperties();
            properties.setHost(host);
            assertInvalid(properties);

            ServerProperties connector = new ServerProperties();
            connector.setConnectorHost(host);
            assertInvalid(connector);
        }

        ServerProperties mode = new ServerProperties();
        mode.setMode(null);
        assertInvalid(mode);

        ServerProperties base = new ServerProperties();
        base.setBase(null);
        assertInvalid(base);

        ServerProperties blankBase = new ServerProperties();
        blankBase.setBase(new File(""));
        assertInvalid(blankBase);
    }

    @Test
    public void shouldRejectMissingOrMalformedClusterInfo() {
        assertInvalid(clusterProperties("A", null));
        assertInvalid(clusterProperties("A", ""));
        assertInvalid(clusterProperties("A", " "));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,19000"));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,19000,19100,1"));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,19000,19100,"));
        assertInvalid(clusterProperties("A", "A,,19000,19100"));
        assertInvalid(clusterProperties("A", ",127.0.0.1,19000,19100"));
        assertInvalid(clusterProperties("A", " A,127.0.0.1,19000,19100"));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,19000,19100 "));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,19000,19100  B,127.0.0.1,19010,19110"));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,19000,19100 B,127.0.0.1,19010,19110 A,127.0.0.1,19020,19120"));
        assertInvalid(clusterProperties("A", "A X,127.0.0.1,19000,19100"));
        assertInvalid(clusterProperties("A", "A,127.0.0.1,19000,19100 " + "b".repeat(121) + ",127.0.0.1,19010,19110"));
    }

    @Test
    public void shouldRejectInvalidEndpointMetaData() {
        assertInvalidEndpoint(null);
        assertInvalidEndpoint("");
        assertInvalidEndpoint("A,127.0.0.1,19000");
        assertInvalidEndpoint("A,127.0.0.1,19000,19100,1");
        assertInvalidEndpoint("A,127.0.0.1,19000,19100,");
        assertInvalidEndpoint("A,,19000,19100");
        assertInvalidEndpoint("A,127.0.0.1,0,19100");
        assertInvalidEndpoint("A,127.0.0.1,19000,65536");
        assertInvalidEndpoint("A,127.0.0.1,x,19100");
        assertInvalidEndpoint(",127.0.0.1,19000,19100");
        assertInvalidEndpoint("A B,127.0.0.1,19000,19100");
        assertInvalidEndpoint("A,B,127.0.0.1,19000,19100");
        assertInvalidEndpoint("a".repeat(121) + ",127.0.0.1,19000,19100");
        assertInvalidEndpoint("中".repeat(41) + ",127.0.0.1,19000,19100");

        new EndpointMetaData("B,127.0.0.1,1,1").toString();
        new EndpointMetaData("A,127.0.0.1,1,65535").toString();
        new EndpointMetaData("a".repeat(120) + ",127.0.0.1,19000,19100").toString();
        new EndpointMetaData("中".repeat(40) + ",127.0.0.1,19000,19100").toString();
    }

    @Test
    public void shouldValidateLoadedConfigFile() throws IOException {
        File validConfig = temporaryFolder.newFile("cluster.properties");
        Files.writeString(validConfig.toPath(),
            "nodeId=A\nmode=cluster\nclusterInfo=A,127.0.0.1,8190,1013\n", StandardCharsets.UTF_8);
        new ServerProperties(validConfig.getAbsolutePath()).validate();

        File missingClusterInfo = temporaryFolder.newFile("missing-cluster.properties");
        Files.writeString(missingClusterInfo.toPath(), "nodeId=A\nmode=cluster\n", StandardCharsets.UTF_8);
        assertInvalid(new ServerProperties(missingClusterInfo.getAbsolutePath()));
    }

    @Test
    public void shouldRejectInvalidConfigurationDuringNodeConstruction() {
        ServerProperties invalidPort = new ServerProperties();
        invalidPort.setPort(70000);
        assertThrows(IllegalArgumentException.class, () -> new Node(invalidPort));

        ServerProperties invalidClusterInfo = clusterProperties("A", "A,127.0.0.1,19000");
        assertThrows(IllegalArgumentException.class, () -> new Node(invalidClusterInfo));
    }

    private void assertInvalidEndpoint(String metaData) {
        assertThrows(IllegalArgumentException.class, () -> new EndpointMetaData(metaData));
    }

    private ServerProperties nodeIdProperties(String nodeId) {
        ServerProperties properties = new ServerProperties();
        properties.setNodeId(nodeId);
        return properties;
    }

    private ServerProperties clusterProperties(String nodeId, String clusterInfo) {
        ServerProperties properties = new ServerProperties();
        properties.setNodeId(nodeId);
        properties.setMode(RunMode.CLUSTER);
        properties.setClusterInfo(clusterInfo);
        return properties;
    }

    private void assertInvalid(ServerProperties properties) {
        assertThrows(IllegalArgumentException.class, properties::validate);
    }
}
