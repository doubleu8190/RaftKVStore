package cn.ttplatform.wh.config;

import cn.ttplatform.wh.exception.OperateFileException;
import cn.ttplatform.wh.group.EndpointMetaData;
import cn.ttplatform.wh.support.DistributableCodec;
import io.netty.channel.EventLoopGroup;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import lombok.Data;

/**
 * @author Wang Hao
 * @date 2020/6/30 下午9:30
 */
@Data
public class ServerProperties {

    // 单个快照分片帧需落在 64 MiB 内容上限内，配置上限取一半预留序列化元数据空间。
    public static final int MAX_TRANSFER_SIZE = DistributableCodec.MAX_FRAME_CONTENT_LENGTH / 2;

    /**
     * an unique id
     */
    private String nodeId;

    private RunMode mode;

    private String clusterInfo;

    /**
     * The service will listen for connections from this host
     */
    private String host;

    /**
     * The service will listen for connections from this port
     */
    private int port;

    private String connectorHost;

    private int connectorPort;

    /**
     * the number of thread used in server side {@link EventLoopGroup}
     */
    private int bossThreads;

    /**
     * the number of thread used in server side {@link EventLoopGroup}
     */
    private int workerThreads;

    private int backlog;

    private boolean tcpNoDelay;

    /**
     * Minimum election timeout
     */
    private int minElectionTimeout;

    /**
     * Maximum election timeout
     */
    private int maxElectionTimeout;

    /**
     * Replication log task will start in {@code logReplicationDelay} milliseconds
     */
    private long logReplicationDelay;

    /**
     * The task will be executed every {@code logReplicationInterval} milliseconds6
     */
    private long logReplicationInterval;

    /**
     * After receiving a SET command, the leader waits up to this many milliseconds
     * before triggering a log replication, allowing multiple SETs to coalesce into
     * a single batch replication.
     */
    private long logReplicationCoalesceInterval;

    /**
     * all the data will be stored in {@code basePath}
     */
    private File base;

    /**
     * Each {@code snapshotGenerateThreshold} logs added generates a snapshot of the logs
     */
    private int snapshotGenerateThreshold;

    /**
     * The maximum number of transmission logs
     */
    private int maxTransferLogs;

    /**
     * The maximum number of transmission byte size
     */
    private int maxTransferSize;

    /**
     * {@code linkedBuffPollSize} used for serialize/deserialize obj
     */
    private int linkedBuffPoolSize;

    private int readIdleTimeout;

    private int writeIdleTimeout;

    private int allIdleTimeout;

    private boolean useDirectByteBuffer;

    private int byteBufferPoolSize;

    private int byteBufferSizeLimit;

    private boolean synLogFlush;

    /**
     * only used when synLogFlush is false
     */
    private int blockCacheSize;
    /**
     * only used when synLogFlush is false
     */
    private int blockSize;
    /**
     * only used when synLogFlush is false
     */
    private long blockFlushInterval;

    private int logIndexCacheSize;

    private long lazyFlushInterval;

    private double lazyFlushThreshold;

    /**
     * Maximum number of pending SET commands before the leader starts rejecting
     * new SET requests to apply backpressure.
     */
    private int maxPendingSetCommands;

    public void validate() {
        EndpointMetaData.validateNodeId(nodeId);
        if (mode == null) {
            throw new IllegalArgumentException("mode must not be null");
        }
        EndpointMetaData.validateHost(host);
        EndpointMetaData.validatePort(port, "port");
        EndpointMetaData.validateHost(connectorHost);
        EndpointMetaData.validatePort(connectorPort, "connectorPort");
        requirePositive(bossThreads, "bossThreads");
        requirePositive(workerThreads, "workerThreads");
        requirePositive(backlog, "backlog");
        requirePositive(minElectionTimeout, "minElectionTimeout");
        requirePositive(maxElectionTimeout, "maxElectionTimeout");
        if (maxElectionTimeout <= minElectionTimeout) {
            throw new IllegalArgumentException("maxElectionTimeout must be greater than minElectionTimeout");
        }
        requireNonNegative(logReplicationDelay, "logReplicationDelay");
        requirePositive(logReplicationInterval, "logReplicationInterval");
        requireNonNegative(logReplicationCoalesceInterval, "logReplicationCoalesceInterval");
        if (base == null || base.getPath().isBlank()) {
            throw new IllegalArgumentException("base must not be blank");
        }
        requireNonNegative(snapshotGenerateThreshold, "snapshotGenerateThreshold");
        requirePositive(maxTransferLogs, "maxTransferLogs");
        if (maxTransferSize <= 0 || maxTransferSize > MAX_TRANSFER_SIZE) {
            throw new IllegalArgumentException(
                "maxTransferSize must be between 1 and " + MAX_TRANSFER_SIZE + ", got " + maxTransferSize);
        }
        requirePositive(linkedBuffPoolSize, "linkedBuffPoolSize");
        requireNonNegative(readIdleTimeout, "readIdleTimeout");
        requireNonNegative(writeIdleTimeout, "writeIdleTimeout");
        requireNonNegative(allIdleTimeout, "allIdleTimeout");
        requirePositive(byteBufferPoolSize, "byteBufferPoolSize");
        requirePositive(byteBufferSizeLimit, "byteBufferSizeLimit");
        requirePositive(blockCacheSize, "blockCacheSize");
        requirePositive(blockSize, "blockSize");
        requirePositive(blockFlushInterval, "blockFlushInterval");
        requirePositive(logIndexCacheSize, "logIndexCacheSize");
        requirePositive(lazyFlushInterval, "lazyFlushInterval");
        if (!Double.isFinite(lazyFlushThreshold) || lazyFlushThreshold <= 0) {
            throw new IllegalArgumentException(
                "lazyFlushThreshold must be a positive finite number, got " + lazyFlushThreshold);
        }
        if (maxPendingSetCommands < 1) {
            throw new IllegalArgumentException(
                "maxPendingSetCommands must be at least 1, got " + maxPendingSetCommands);
        }
        validateClusterInfo();
    }

    private void validateClusterInfo() {
        if (mode != RunMode.CLUSTER) {
            return;
        }
        if (clusterInfo == null || clusterInfo.isEmpty()) {
            throw new IllegalArgumentException("clusterInfo must not be empty in CLUSTER mode");
        }
        String[] entries = clusterInfo.split(" ", -1);
        Set<String> nodeIds = new HashSet<>();
        for (String entry : entries) {
            if (entry.isEmpty()) {
                throw new IllegalArgumentException("illegal clusterInfo [" + clusterInfo + "]: empty node entry");
            }
            EndpointMetaData metaData;
            try {
                metaData = new EndpointMetaData(entry);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                    "illegal clusterInfo [" + clusterInfo + "]: " + e.getMessage(), e);
            }
            if (!nodeIds.add(metaData.getNodeId())) {
                throw new IllegalArgumentException(
                    "illegal clusterInfo [" + clusterInfo + "]: duplicate nodeId [" + metaData.getNodeId() + "]");
            }
        }
    }

    private static void requirePositive(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive, got " + value);
        }
    }

    private static void requireNonNegative(int value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must not be negative, got " + value);
        }
    }

    private static void requirePositive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive, got " + value);
        }
    }

    private static void requireNonNegative(long value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must not be negative, got " + value);
        }
    }

    public ServerProperties() {
        Properties properties = new Properties();
        configure(properties);
        afterConfigure(properties);
    }

    public ServerProperties(String configPath) {
        Properties properties = new Properties();
        File file = new File(configPath);
        try (FileInputStream fis = new FileInputStream(file)) {
            properties.load(fis);
        } catch (IOException e) {
            throw new OperateFileException(e.getMessage());
        }
        configure(properties);
        afterConfigure(properties);
    }

    private void configure(Properties properties) {
        ClusterConfiguration clusterConfiguration = new ClusterConfiguration();
        clusterConfiguration.configure(properties);
        NettyConfiguration nettyConfiguration = new NettyConfiguration();
        nettyConfiguration.configure(properties);
        LogReplicationConfiguration logReplicationConfiguration = new LogReplicationConfiguration();
        logReplicationConfiguration.configure(properties);
        LogStorageConfiguration logStorageConfiguration = new LogStorageConfiguration();
        logStorageConfiguration.configure(properties);
        Log4jConfiguration log4jConfiguration = new Log4jConfiguration();
        log4jConfiguration.configure(properties);
    }

    private void afterConfigure(Properties properties) {
        nodeId = properties.getProperty("nodeId");
        String modeProperty = properties.getProperty("mode");
        if (RunMode.SINGLETON.toString().equalsIgnoreCase(modeProperty)) {
            mode = RunMode.SINGLETON;
        } else {
            mode = RunMode.CLUSTER;
            clusterInfo = properties.getProperty("clusterInfo");
        }
        host = properties.getProperty("host");
        port = Integer.parseInt(properties.getProperty("port"));
        connectorHost = properties.getProperty("connectorHost");
        connectorPort = Integer.parseInt(properties.getProperty("connectorPort"));
        bossThreads = Integer.parseInt(properties.getProperty("bossThreads"));
        workerThreads = Integer.parseInt(properties.getProperty("workerThreads"));
        backlog = Integer.parseInt(properties.getProperty("backlog"));
        tcpNoDelay = Boolean.parseBoolean(properties.getProperty("tcpNoDelay"));
        minElectionTimeout = Integer.parseInt(properties.getProperty("minElectionTimeout"));
        maxElectionTimeout = Integer.parseInt(properties.getProperty("maxElectionTimeout"));
        logReplicationDelay = Long.parseLong(properties.getProperty("logReplicationDelay"));
        logReplicationInterval = Long.parseLong(properties.getProperty("logReplicationInterval"));
        logReplicationCoalesceInterval = Long.parseLong(properties.getProperty("logReplicationCoalesceInterval"));
        base = new File(properties.getProperty("basePath"));
        snapshotGenerateThreshold = Integer.parseInt(properties.getProperty("snapshotGenerateThreshold"));
        maxTransferLogs = Integer.parseInt(properties.getProperty("maxTransferLogs"));
        maxTransferSize = Integer.parseInt(properties.getProperty("maxTransferSize"));
        linkedBuffPoolSize = Integer.parseInt(properties.getProperty("linkedBuffPoolSize"));
        readIdleTimeout = Integer.parseInt(properties.getProperty("readIdleTimeout"));
        writeIdleTimeout = Integer.parseInt(properties.getProperty("writeIdleTimeout"));
        allIdleTimeout = Integer.parseInt(properties.getProperty("allIdleTimeout"));
        useDirectByteBuffer = Boolean.parseBoolean(properties.getProperty("useDirectByteBuffer"));
        byteBufferPoolSize = Integer.parseInt(properties.getProperty("byteBufferPoolSize"));
        byteBufferSizeLimit = Integer.parseInt(properties.getProperty("byteBufferSizeLimit"));
        synLogFlush = Boolean.parseBoolean(properties.getProperty("synLogFlush"));
        blockCacheSize = Integer.parseInt(properties.getProperty("blockCacheSize"));
        blockSize = Integer.parseInt(properties.getProperty("blockSize"));
        blockFlushInterval = Long.parseLong(properties.getProperty("blockFlushInterval"));
        logIndexCacheSize = Integer.parseInt(properties.getProperty("logIndexCacheSize"));
        lazyFlushInterval = Long.parseLong(properties.getProperty("lazyFlushInterval"));
        lazyFlushThreshold = Double.parseDouble(properties.getProperty("lazyFlushThreshold"));
        maxPendingSetCommands = Integer.parseInt(properties.getProperty("maxPendingSetCommands"));
    }

}
