package cn.ttplatform.wh.integration.process;

import cn.ttplatform.wh.ClusterInfo;
import cn.ttplatform.wh.DefaultRaftKVClient;
import cn.ttplatform.wh.support.ClientException;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Test-only harness for running real Raft nodes in separate JVM processes.
 *
 * <p>The in-process tests are intentionally the fast feedback layer. This
 * harness exercises the boundaries that an in-process {@code Node.stop()}
 * cannot model: process termination, a fresh class loader, and recovery from
 * the files written by a previous JVM. It does not use shell commands to
 * kill processes, so it is portable across the local Unix test environments
 * used by the project.</p>
 */
public final class ProcessCluster implements AutoCloseable {

    private static final String SERVER_MAIN_CLASS = "cn.ttplatform.wh.ServerLauncher";
    private static final String LOOPBACK = "127.0.0.1";
    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration PROCESS_STOP_TIMEOUT = Duration.ofSeconds(5);
    private static final long POLL_INTERVAL_MILLIS = 50L;
    private static final long LEADER_STABILITY_MILLIS = 200L;
    private static final long DIAGNOSTIC_INTERVAL_MILLIS = 2000L;
    private static final String[] NODE_IDS = {"A", "B", "C"};

    private final Path root;
    private final String classpath;
    private final Map<String, ProcessNode> nodes;
    private volatile boolean closed;

    private ProcessCluster(Path root, List<PortPair> ports) {
        this.root = root.toAbsolutePath();
        Path configDirectory = this.root.resolve("config");
        Path outputDirectory = this.root.resolve("process-output");
        this.classpath = absoluteClasspath();
        this.nodes = new LinkedHashMap<>();
        try {
            Files.createDirectories(configDirectory);
            Files.createDirectories(outputDirectory);
            for (int i = 0; i < NODE_IDS.length; i++) {
                String nodeId = NODE_IDS[i];
                Path dataDirectory = this.root.resolve("data").resolve(nodeId);
                Files.createDirectories(dataDirectory);
                Path configFile = configDirectory.resolve(nodeId + ".properties");
                Path outputFile = outputDirectory.resolve(nodeId + ".log");
                nodes.put(nodeId, new ProcessNode(nodeId, ports.get(i).clientPort(),
                    ports.get(i).connectorPort(), dataDirectory, configFile, outputFile));
            }
            writeConfigurations();
        } catch (IOException e) {
            throw new UncheckedIOException("failed to initialize process cluster", e);
        }
    }

    /**
     * Start a three-node cluster using free loopback ports.
     *
     * @param root directory in which configuration, process output and node
     *             data are stored
     * @return a started process cluster
     */
    public static ProcessCluster start(Path root) {
        Objects.requireNonNull(root, "root");
        ProcessCluster cluster = new ProcessCluster(root, allocatePorts(NODE_IDS.length));
        try {
            cluster.startAll();
            return cluster;
        } catch (RuntimeException e) {
            cluster.close();
            throw e;
        }
    }

    public ProcessNode node(String nodeId) {
        ProcessNode node = nodes.get(nodeId);
        if (node == null) {
            throw new IllegalArgumentException("unknown process-cluster node: " + nodeId);
        }
        return node;
    }

    public Collection<ProcessNode> nodes() {
        return List.copyOf(nodes.values());
    }

    public void startNode(String nodeId) {
        ensureOpen();
        ProcessNode node = node(nodeId);
        synchronized (node) {
            if (node.isAlive()) {
                return;
            }
            node.startProcess();
        }
        awaitReady(node, STARTUP_TIMEOUT);
    }

    /** Start all JVMs before waiting for readiness, avoiding an artificial
     * election caused by sequential startup delays. */
    private void startAll() {
        ensureOpen();
        for (ProcessNode node : nodes.values()) {
            synchronized (node) {
                node.startProcess();
            }
        }
        for (ProcessNode node : nodes.values()) {
            awaitReady(node, STARTUP_TIMEOUT);
        }
    }

    /** Gracefully stop a process and fall back to SIGKILL if it does not exit. */
    public void stopNode(String nodeId) {
        stopNode(node(nodeId), false);
    }

    /** Abruptly terminate a process, bypassing the JVM shutdown hook. */
    public void killNode(String nodeId) {
        stopNode(node(nodeId), true);
    }

    public void restartNode(String nodeId) {
        ProcessNode node = node(nodeId);
        if (node.isAlive()) {
            killNode(nodeId);
        }
        startNode(nodeId);
    }

    /**
     * Wait for all currently live nodes to report one common leader through
     * the client protocol. A quorum of reports is not enough here: requiring
     * every live node to agree avoids returning during an in-flight election.
     */
    public String awaitLeader(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        long deadline = System.nanoTime() + timeout.toNanos();
        String observedLeader = null;
        long stableSince = 0L;
        long lastDiagnosticMillis = 0L;
        Map<String, String> lastReports = new LinkedHashMap<>();
        while (System.nanoTime() < deadline) {
            List<ProcessNode> liveNodes = nodes.values().stream()
                .filter(ProcessNode::isAlive)
                .toList();
            List<ProcessNode> queryableNodes = liveNodes.stream()
                .filter(node -> canConnect(node.clientPort()))
                .toList();
            if (queryableNodes.isEmpty()) {
                observedLeader = null;
                stableSince = 0L;
                sleep();
                continue;
            }
            lastReports.clear();
            for (ProcessNode node : queryableNodes) {
                ClusterInfo info = queryClusterInfo(node);
                if (info != null) {
                    lastReports.put(node.id(), info.getLeader());
                } else {
                    lastReports.put(node.id(), null);
                }
            }

            String candidate = commonLeader(queryableNodes, lastReports);
            if (candidate == null) {
                observedLeader = null;
                stableSince = 0L;
            } else if (!candidate.equals(observedLeader)) {
                observedLeader = candidate;
                stableSince = System.nanoTime();
            } else if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stableSince)
                >= LEADER_STABILITY_MILLIS) {
                return candidate;
            }
            if (System.currentTimeMillis() - lastDiagnosticMillis >= DIAGNOSTIC_INTERVAL_MILLIS) {
                lastDiagnosticMillis = System.currentTimeMillis();
                nodes.values().forEach(node -> {
                    try (DefaultRaftKVClient client = new DefaultRaftKVClient()) {
                        client.connect(LOOPBACK, node.clientPort());
                        ClusterInfo info = client.getClusterInfoSync(300, TimeUnit.MILLISECONDS);
                        System.err.printf("[process-cluster] %s leader=%s phase=%s mode=%s%n",
                            node.id(), info == null ? null : info.getLeader(),
                            info == null ? null : info.getPhase(),
                            info == null ? null : info.getMode());
                    } catch (RuntimeException e) {
                        System.err.printf("[process-cluster] %s query failed: %s%n",
                            node.id(), e.getMessage());
                    }
                });
            }
            if (nodes.values().stream().noneMatch(ProcessNode::isAlive)) {
                throw new IllegalStateException("all process-cluster nodes have exited"
                    + dumpOutput());
            }
            sleep();
        }
        throw new AssertionError("Timed out waiting for a stable process leader; reports="
            + lastReports + dumpOutput());
    }

    private String commonLeader(List<ProcessNode> liveNodes, Map<String, String> reports) {
        if (liveNodes.isEmpty() || reports.size() != liveNodes.size()) {
            return null;
        }
        String candidate = reports.values().iterator().next();
        if (candidate == null) {
            return null;
        }
        if (liveNodes.stream().noneMatch(node -> node.id().equals(candidate))) {
            return null;
        }
        if (liveNodes.stream().anyMatch(node -> !candidate.equals(reports.get(node.id())))) {
            return null;
        }
        return candidate;
    }

    private ClusterInfo queryClusterInfo(ProcessNode node) {
        if (closed) {
            return null;
        }
        try (DefaultRaftKVClient client = new DefaultRaftKVClient()) {
            client.connect(LOOPBACK, node.clientPort());
            return client.getClusterInfoSync(750, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            // A node can be between bind and election, or the client may have
            // followed a redirect while the old leader was being killed.
            return null;
        }
    }

    private void awaitReady(ProcessNode node, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!node.isAlive()) {
                throw new IllegalStateException("process for node " + node.id()
                    + " exited during startup: " + node.outputTail());
            }
            if (canConnect(node.clientPort()) && canConnect(node.connectorPort())) {
                return;
            }
            sleep();
        }
        throw new IllegalStateException("timed out waiting for node " + node.id()
            + " ports " + node.clientPort() + "/" + node.connectorPort()
            + " to become ready: " + node.outputTail());
    }

    private void stopNode(ProcessNode node, boolean forcibly) {
        synchronized (node) {
            Process process = node.process;
            if (process == null) {
                return;
            }
            if (process.isAlive()) {
                if (forcibly) {
                    process.destroyForcibly();
                } else {
                    process.destroy();
                }
                try {
                    if (!process.waitFor(PROCESS_STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly();
                        process.waitFor(PROCESS_STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                }
            }
            node.process = null;
        }
    }

    private void writeConfigurations() throws IOException {
        String clusterInfo = nodes.values().stream()
            .map(node -> String.format("%s,%s,%d,%d", node.id(), LOOPBACK,
                node.clientPort(), node.connectorPort()))
            .collect(Collectors.joining(" "));
        for (ProcessNode node : nodes.values()) {
            Properties properties = new Properties();
            properties.setProperty("nodeId", node.id());
            properties.setProperty("mode", "cluster");
            properties.setProperty("host", LOOPBACK);
            properties.setProperty("port", Integer.toString(node.clientPort()));
            properties.setProperty("connectorHost", LOOPBACK);
            properties.setProperty("connectorPort", Integer.toString(node.connectorPort()));
            properties.setProperty("clusterInfo", clusterInfo);
            properties.setProperty("basePath", node.dataDirectory().toString());
            properties.setProperty("minElectionTimeout", "250");
            properties.setProperty("maxElectionTimeout", "450");
            properties.setProperty("logReplicationDelay", "25");
            properties.setProperty("logReplicationInterval", "25");
            properties.setProperty("logReplicationCoalesceInterval", "10");
            properties.setProperty("snapshotGenerateThreshold", "100000000");
            properties.setProperty("maxTransferLogs", "500");
            properties.setProperty("maxTransferSize", "10240");
            properties.setProperty("synLogFlush", "true");
            properties.setProperty("tcpNoDelay", "true");
            properties.setProperty("log4j.rootLogger", "INFO, stdout");
            properties.setProperty("log4j.appender.stdout", "org.apache.log4j.ConsoleAppender");
            properties.setProperty("log4j.appender.stdout.layout", "org.apache.log4j.PatternLayout");
            properties.setProperty("log4j.appender.stdout.layout.ConversionPattern",
                "[%d{HH:mm:ss,SSS}] [%t] [%-5p] [%l]: %m%n");
            try (var writer = Files.newBufferedWriter(node.configFile(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
                properties.store(writer, "generated by ProcessCluster");
            }
        }
    }

    private static List<PortPair> allocatePorts(int count) {
        List<ServerSocket> reservations = new ArrayList<>(count * 2);
        try {
            for (int i = 0; i < count * 2; i++) {
                ServerSocket socket = new ServerSocket(0);
                socket.setReuseAddress(false);
                reservations.add(socket);
            }
            List<PortPair> result = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                result.add(new PortPair(reservations.get(i * 2).getLocalPort(),
                    reservations.get(i * 2 + 1).getLocalPort()));
            }
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException("failed to reserve process-cluster ports", e);
        } finally {
            reservations.forEach(ProcessCluster::closeQuietly);
        }
    }

    private static void closeQuietly(ServerSocket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Best effort release of a test port reservation.
        }
    }

    private static boolean canConnect(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(LOOPBACK, port), 200);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String absoluteClasspath() {
        String currentDirectory = System.getProperty("user.dir");
        return Arrays.stream(System.getProperty("java.class.path", "").split(
                java.util.regex.Pattern.quote(File.pathSeparator)))
            .map(entry -> {
                Path path = Path.of(entry);
                return path.isAbsolute() ? path.toString() : Path.of(currentDirectory).resolve(path).toString();
            })
            .collect(Collectors.joining(File.pathSeparator));
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("process cluster is closed");
        }
    }

    private void sleep() {
        try {
            TimeUnit.MILLISECONDS.sleep(POLL_INTERVAL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("waiting for process cluster was interrupted", e);
        }
    }

    private String dumpOutput() {
        return nodes.values().stream()
            .map(node -> "\n" + node.id() + ": " + node.outputTail())
            .collect(Collectors.joining());
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        nodes.values().forEach(node -> stopNode(node, false));
    }

    private record PortPair(int clientPort, int connectorPort) {
    }

    /** Metadata and lifecycle control for one child JVM. */
    public final class ProcessNode {

        private final String id;
        private final int clientPort;
        private final int connectorPort;
        private final Path dataDirectory;
        private final Path configFile;
        private final Path outputFile;
        private Process process;

        private ProcessNode(String id, int clientPort, int connectorPort, Path dataDirectory,
                            Path configFile, Path outputFile) {
            this.id = id;
            this.clientPort = clientPort;
            this.connectorPort = connectorPort;
            this.dataDirectory = dataDirectory;
            this.configFile = configFile;
            this.outputFile = outputFile;
        }

        public String id() {
            return id;
        }

        public int clientPort() {
            return clientPort;
        }

        public int connectorPort() {
            return connectorPort;
        }

        public Path dataDirectory() {
            return dataDirectory;
        }

        public Path configFile() {
            return configFile;
        }

        public Path outputFile() {
            return outputFile;
        }

        public synchronized boolean isAlive() {
            return process != null && process.isAlive();
        }

        private synchronized void startProcess() {
            if (isAlive()) {
                return;
            }
            try {
                Files.createDirectories(dataDirectory);
                Files.createDirectories(outputFile.getParent());
                ProcessBuilder builder = new ProcessBuilder(
                    javaExecutable(), "-cp", classpath, SERVER_MAIN_CLASS,
                    "-c", configFile.toString());
                builder.directory(root.toFile());
                builder.redirectErrorStream(true);
                builder.redirectOutput(outputFile.toFile());
                process = builder.start();
            } catch (IOException e) {
                throw new UncheckedIOException("failed to start process for node " + id, e);
            }
        }

        private synchronized String outputTail() {
            if (!Files.exists(outputFile)) {
                return "<no process output>";
            }
            try {
                List<String> lines = Files.readAllLines(outputFile, StandardCharsets.UTF_8);
                int from = Math.max(0, lines.size() - 20);
                return String.join("\\n", lines.subList(from, lines.size()));
            } catch (IOException e) {
                return "<failed to read process output: " + e.getMessage() + ">";
            }
        }
    }

    private static String javaExecutable() {
        Path executable = Path.of(System.getProperty("java.home"), "bin", "java");
        return Files.isExecutable(executable) ? executable.toString() : "java";
    }
}
