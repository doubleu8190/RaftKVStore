package cn.ttplatform.wh;

import cn.ttplatform.wh.cmd.ClusterChangeCommand;
import cn.ttplatform.wh.cmd.GetClusterInfoCommand;
import cn.ttplatform.wh.cmd.GetCommand;
import cn.ttplatform.wh.cmd.KeyValuePair;
import cn.ttplatform.wh.cmd.SetCommand;
import cn.ttplatform.wh.cmd.Command;
import cn.ttplatform.wh.config.ClientProperties;
import cn.ttplatform.wh.support.ClientChannelInitializer;
import cn.ttplatform.wh.support.ClientDuplexChannelHandler;
import cn.ttplatform.wh.support.ClientException;
import cn.ttplatform.wh.support.ResponseFuture;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

/**
 * Netty-based implementation of {@link RaftKVClient}.
 *
 * Uses a persistent TCP connection to the Raft leader.
 * Supports both blocking synchronous and async callback execution.
 *
 * @author Wang Hao
 * @date 2021/5/26 21:25
 */
@Slf4j
public class DefaultRaftKVClient implements RaftKVClient, BlockingRaftKVClient,
    AsyncRaftKVClient, ClientDuplexChannelHandler.RedirectHandler {

    private static final long DEFAULT_TIMEOUT_MS = 5000L;
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;
    private static final String ID_PREFIX = Long.toUnsignedString(ThreadLocalRandom.current().nextLong(), 36) + "-";
    private static final AtomicLong ID_SEQUENCE = new AtomicLong();
    private static final Pattern ENDPOINT_PATTERN = Pattern.compile(
        "\\s*([^,\\s\\[\\]{}]+)\\s*,\\s*([^,\\s\\[\\]{}]+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)");

    private final ClientProperties properties;
    private final ClientDuplexChannelHandler channelHandler;
    private final ClientChannelInitializer channelInitializer;

    private EventLoopGroup group;
    private final AtomicReference<Channel> channelRef;
    private volatile boolean closed;

    public DefaultRaftKVClient() {
        this(new ClientProperties());
    }

    public DefaultRaftKVClient(ClientProperties properties) {
        this.properties = properties;
        this.channelHandler = new ClientDuplexChannelHandler();
        this.channelHandler.setRedirectHandler(this);
        this.channelInitializer = new ClientChannelInitializer(channelHandler);
        this.channelRef = new AtomicReference<>(null);
    }

    // ---- Connection lifecycle ----

    @Override
    public void connect() {
        List<ClientEndpoint> seeds = properties.getSeedEndpoints();
        if (seeds.isEmpty()) {
            connect(properties.getHost(), properties.getPort());
            return;
        }

        ClientException lastFailure = null;
        for (ClientEndpoint seed : seeds) {
            try {
                connect(seed.host(), seed.port());
                return;
            } catch (ClientException e) {
                lastFailure = e;
                log.warn("Failed to connect to seed {}: {}", seed, e.getMessage());
            }
        }
        throw new ClientException("Failed to connect to any configured endpoint", lastFailure);
    }

    @Override
    public synchronized void connect(String host, int port) {
        if (closed) {
            throw new ClientException("Client is closed");
        }

        Channel current = channelRef.get();
        if (current != null && current.isActive()) {
            log.info("Already connected to {}", current.remoteAddress());
            return;
        }

        // Clean up old resources
        if (group != null) {
            group.shutdownGracefully();
        }

        group = new NioEventLoopGroup(1, r -> {
            Thread t = new Thread(r, "raft-client");
            t.setDaemon(true);
            return t;
        });

        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(group)
            .channel(NioSocketChannel.class)
            .handler(channelInitializer);

        try {
            ChannelFuture future = bootstrap.connect(host, port);
            future.awaitUninterruptibly(DEFAULT_CONNECT_TIMEOUT_MS);

            if (future.isSuccess()) {
                Channel channel = future.channel();
                channelRef.set(channel);
                log.info("Connected to {}:{}", host, port);
            } else {
                group.shutdownGracefully();
                throw new ClientException(
                    "Failed to connect to " + host + ":" + port, future.cause());
            }
        } catch (Exception e) {
            if (group != null && !group.isShuttingDown()) {
                group.shutdownGracefully();
            }
            throw new ClientException("Connection failed: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean isConnected() {
        Channel channel = channelRef.get();
        return channel != null && channel.isActive();
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        log.info("Closing RaftKVClient...");

        // Close channel
        Channel channel = channelRef.get();
        if (channel != null) {
            channel.close().awaitUninterruptibly(1000);
            channelRef.set(null);
        }

        // Shutdown event loop
        if (group != null && !group.isShuttingDown()) {
            group.shutdownGracefully(1, 3, TimeUnit.SECONDS);
        }

        // Fail all remaining pending requests
        for (ResponseFuture<?> future : channelHandler.getPendingRequests().values()) {
            future.completeExceptionally(new ClientException("Client closed"));
        }
        channelHandler.getPendingRequests().clear();
        channelHandler.getPendingCommands().clear();

        log.info("RaftKVClient closed.");
    }

    // ---- Redirect handling ----

    @Override
    public void onRedirect(String leaderId, String endpointMetaData) {
        log.info("Reconnecting to leader: {} (metaData: {})", leaderId, endpointMetaData);

        // Close current channel asynchronously
        Channel current = channelRef.get();
        if (current != null) {
            current.close();
            channelRef.set(null);
        }

        // Parse endpoint metadata to find leader's address
        if (endpointMetaData == null || endpointMetaData.isEmpty()) {
            log.error("No endpoint metadata in redirect response");
            return;
        }

        // Accept the list form emitted by Cluster as well as the older brace form.
        String targetLeaderId = leaderId == null ? null : leaderId.trim();
        Matcher matcher = ENDPOINT_PATTERN.matcher(endpointMetaData);
        while (matcher.find()) {
            if (targetLeaderId != null && targetLeaderId.equals(matcher.group(1).trim())) {
                final String host = matcher.group(2);
                final int port = Integer.parseInt(matcher.group(3));
                log.info("Reconnecting to leader {} at {}:{}", leaderId, host, port);
                // Reconnect on a separate thread to avoid blocking the Netty event loop
                Thread reconnectThread = new Thread(() -> {
                    try {
                        connect(host, port);
                        resendPendingCommands();
                    } catch (Exception e) {
                        log.error("Failed to reconnect to leader: {}", e.getMessage());
                        failPendingRequests(e);
                    } finally {
                        channelHandler.finishRedirect();
                    }
                }, "raft-client-reconnect");
                reconnectThread.setDaemon(true);
                reconnectThread.start();
                return;
            }
        }

        log.warn("Could not find leader '{}' in endpoint metadata: {}", leaderId, endpointMetaData);
    }

    // ---- Set operations ----

    @Override
    public ResponseFuture<Boolean> set(String key, String value) {
        return set(key, value, DEFAULT_TIMEOUT_MS);
    }

    public ResponseFuture<Boolean> set(String key, String value, long timeoutMs) {
        SetCommand command = SetCommand.builder()
            .id(newId())
            .keyValuePair(new KeyValuePair(key, value))
            .build();
        return sendCommand(command, timeoutMs);
    }

    @Override
    public boolean setSync(String key, String value, long timeout, TimeUnit unit) {
        SetCommand command = SetCommand.builder()
            .id(newId())
            .keyValuePair(new KeyValuePair(key, value))
            .build();
        return this.<Boolean>sendCommand(command, unit.toMillis(timeout), false).getSync(timeout, unit);
    }

    /** Blocking SDK spelling; retained separately from the legacy setSync API. */
    @Override
    public boolean set(String key, String value, long timeout, TimeUnit unit) {
        return setSync(key, value, timeout, unit);
    }

    // ---- Get operations ----

    @Override
    public ResponseFuture<String> get(String key) {
        return get(key, DEFAULT_TIMEOUT_MS);
    }

    public ResponseFuture<String> get(String key, long timeoutMs) {
        GetCommand command = GetCommand.builder()
            .id(newId())
            .key(key)
            .build();
        return sendCommand(command, timeoutMs);
    }

    @Override
    public String getSync(String key, long timeout, TimeUnit unit) {
        GetCommand command = GetCommand.builder()
            .id(newId())
            .key(key)
            .build();
        return this.<String>sendCommand(command, unit.toMillis(timeout), false).getSync(timeout, unit);
    }

    /**
     * Read the value held by the connected replica without following a
     * follower redirect.  This is deliberately separate from the public
     * linearizable GET API and is intended for diagnostics and recovery
     * verification only.
     */
    public String getLocalSync(String key, long timeout, TimeUnit unit) {
        GetCommand command = GetCommand.builder()
            .id(newId())
            .key(key)
            .localOnly(true)
            .build();
        return this.<String>sendCommand(command, unit.toMillis(timeout), false).getSync(timeout, unit);
    }

    /** Blocking SDK spelling; retained separately from the legacy getSync API. */
    @Override
    public String get(String key, long timeout, TimeUnit unit) {
        return getSync(key, timeout, unit);
    }

    // ---- Cluster info ----

    @Override
    public ResponseFuture<ClusterInfo> getClusterInfo() {
        return getClusterInfo(DEFAULT_TIMEOUT_MS);
    }

    public ResponseFuture<ClusterInfo> getClusterInfo(long timeoutMs) {
        GetClusterInfoCommand command = GetClusterInfoCommand.builder()
            .id(newId())
            .build();
        return sendCommand(command, timeoutMs);
    }

    @Override
    public ClusterInfo getClusterInfoSync(long timeout, TimeUnit unit) {
        GetClusterInfoCommand command = GetClusterInfoCommand.builder()
            .id(newId())
            .build();
        return this.<ClusterInfo>sendCommand(command, unit.toMillis(timeout), false).getSync(timeout, unit);
    }

    /** Blocking SDK spelling; retained separately from the legacy API. */
    @Override
    public ClusterInfo getClusterInfo(long timeout, TimeUnit unit) {
        return getClusterInfoSync(timeout, unit);
    }

    // ---- Cluster membership ----

    @Override
    public ResponseFuture<Boolean> addNode(String nodeId, String host, int port,
                                           int connectorPort) {
        return addNode(nodeId, host, port, connectorPort, DEFAULT_TIMEOUT_MS);
    }

    public ResponseFuture<Boolean> addNode(String nodeId, String host, int port,
                                           int connectorPort, long timeoutMs) {
        String newNodeEndpoint = nodeId + "," + host + "," + port + "," + connectorPort;
        return submitMembershipChange(timeoutMs, currentConfig -> {
            removeEndpoint(currentConfig, nodeId);
            currentConfig.add(newNodeEndpoint);
            return currentConfig;
        });
    }

    @Override
    public boolean addNodeSync(String nodeId, String host, int port, int connectorPort,
                               long timeout, TimeUnit unit) {
        return addNode(nodeId, host, port, connectorPort, unit.toMillis(timeout))
            .getSync(timeout, unit);
    }

    /** Blocking SDK spelling; retained separately from the legacy API. */
    @Override
    public boolean addNode(String nodeId, String host, int port, int connectorPort,
                           long timeout, TimeUnit unit) {
        return addNodeSync(nodeId, host, port, connectorPort, timeout, unit);
    }

    @Override
    public ResponseFuture<Boolean> removeNode(String nodeId) {
        return removeNode(nodeId, DEFAULT_TIMEOUT_MS);
    }

    public ResponseFuture<Boolean> removeNode(String nodeId, long timeoutMs) {
        return submitMembershipChange(timeoutMs, currentConfig -> {
            if (!removeEndpoint(currentConfig, nodeId)) {
                throw new ClientException("Node is not present in the current configuration: " + nodeId);
            }
            if (currentConfig.isEmpty()) {
                throw new ClientException("Cluster configuration must contain at least one node");
            }
            return currentConfig;
        });
    }

    @Override
    public boolean removeNodeSync(String nodeId, long timeout, TimeUnit unit) {
        return removeNode(nodeId, unit.toMillis(timeout)).getSync(timeout, unit);
    }

    /** Blocking SDK spelling; retained separately from the legacy API. */
    @Override
    public boolean removeNode(String nodeId, long timeout, TimeUnit unit) {
        return removeNodeSync(nodeId, timeout, unit);
    }

    // ---- Internal helpers ----

    /**
     * Build a complete configuration before sending a membership command.
     *
     * <p>The wire command contains the complete target configuration, not a
     * delta. Fetching the current configuration first is important for both
     * add and remove: sending only the new node would accidentally replace the
     * whole cluster, while sending an empty set can make quorum calculation
     * fail.</p>
     */
    private ResponseFuture<Boolean> submitMembershipChange(long timeoutMs,
                                                             Function<Set<String>, Set<String>> transform) {
        ResponseFuture<Boolean> result = ResponseFuture.create(newId(), timeoutMs);
        long startNanos = System.nanoTime();
        final ResponseFuture<ClusterInfo> infoFuture;
        try {
            infoFuture = getClusterInfo(timeoutMs);
        } catch (Exception e) {
            result.completeExceptionally(e);
            return result;
        }
        infoFuture.whenComplete((info, error) -> {
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            if (result.isDone()) {
                return;
            }
            try {
                Set<String> currentConfig = parseEndpointConfig(info == null ? null : info.getOldConfig());
                Set<String> newConfig = transform.apply(currentConfig);
                if (newConfig == null || newConfig.isEmpty()) {
                    throw new ClientException("Cluster configuration must contain at least one node");
                }
                long remainingMs = remainingTimeoutMillis(timeoutMs, startNanos);
                ClusterChangeCommand command = ClusterChangeCommand.builder()
                    .id(newId())
                    .newConfig(newConfig)
                    .build();
                ResponseFuture<Boolean> commandFuture = sendCommand(command, remainingMs);
                commandFuture.whenComplete((success, commandError) -> {
                    if (commandError != null) {
                        result.completeExceptionally(commandError);
                    } else {
                        result.complete(success);
                    }
                });
            } catch (Exception e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    private Set<String> parseEndpointConfig(String config) {
        if (config == null || config.isBlank()) {
            throw new ClientException("Server returned an empty cluster configuration");
        }
        Set<String> endpoints = new LinkedHashSet<>();
        Matcher matcher = ENDPOINT_PATTERN.matcher(config);
        while (matcher.find()) {
            endpoints.add(matcher.group(1).trim() + ","
                + matcher.group(2).trim() + ","
                + matcher.group(3).trim() + ","
                + matcher.group(4).trim());
        }
        if (endpoints.isEmpty()) {
            throw new ClientException("Server returned an invalid cluster configuration: " + config);
        }
        return endpoints;
    }

    private boolean removeEndpoint(Set<String> endpoints, String nodeId) {
        return endpoints.removeIf(endpoint -> {
            Matcher matcher = ENDPOINT_PATTERN.matcher(endpoint);
            return matcher.matches() && nodeId != null && nodeId.equals(matcher.group(1).trim());
        });
    }

    private long remainingTimeoutMillis(long timeoutMs, long startNanos) {
        if (timeoutMs <= 0) {
            return timeoutMs;
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        return Math.max(1L, timeoutMs - elapsedMs);
    }

    private <T> ResponseFuture<T> sendCommand(
        cn.ttplatform.wh.cmd.Command command, long timeoutMs) {
        return sendCommand(command, timeoutMs, true);
    }

    private <T> ResponseFuture<T> sendCommand(
        cn.ttplatform.wh.cmd.Command command, long timeoutMs, boolean autoTimeout) {

        if (closed) {
            throw new ClientException("Client is closed");
        }

        Channel channel = channelRef.get();
        if (channel == null || !channel.isActive()) {
            throw new ClientException("Not connected. Call connect() first.");
        }

        String commandId = command.getId();
        ResponseFuture<T> future = ResponseFuture.create(commandId, autoTimeout ? timeoutMs : 0L);
        channelHandler.registerFuture(commandId, future, command);
        future.whenComplete((result, error) -> {
            channelHandler.getPendingRequests().remove(commandId, future);
            channelHandler.getPendingCommands().remove(commandId, command);
        });

        channel.writeAndFlush(command).addListener((ChannelFuture f) -> {
            if (!f.isSuccess()) {
                channelHandler.getPendingRequests().remove(commandId);
                channelHandler.getPendingCommands().remove(commandId);
                future.completeExceptionally(
                    new ClientException("Failed to send command", f.cause()));
            }
        });

        return future;
    }

    private void resendPendingCommands() {
        Channel channel = channelRef.get();
        if (channel == null || !channel.isActive()) {
            throw new ClientException("Leader connection is not active");
        }
        for (Command command : channelHandler.getPendingCommands().values()) {
            channel.writeAndFlush(command).addListener((ChannelFuture future) -> {
                if (!future.isSuccess()) {
                    String commandId = command.getId();
                    ResponseFuture<?> response = channelHandler.getPendingRequests().remove(commandId);
                    channelHandler.getPendingCommands().remove(commandId);
                    if (response != null) {
                        response.completeExceptionally(
                            new ClientException("Failed to resend command", future.cause()));
                    }
                }
            });
        }
    }

    private void failPendingRequests(Exception cause) {
        channelHandler.failAllPending(new ClientException("Failed to reconnect to leader", cause));
    }

    private static String newId() {
        return ID_PREFIX + Long.toUnsignedString(ID_SEQUENCE.getAndIncrement(), 36);
    }
}
