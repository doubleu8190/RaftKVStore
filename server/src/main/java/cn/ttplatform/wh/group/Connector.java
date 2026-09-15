package cn.ttplatform.wh.group;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.cmd.Command;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.support.ChannelPool;
import cn.ttplatform.wh.support.Message;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.extern.slf4j.Slf4j;

/**
 * @author Wang Hao
 * @date 2021/7/12 12:59
 */
@Slf4j
@Builder
@AllArgsConstructor
public class Connector implements NodeTransport {

    private final Bootstrap bootstrap;
    private final GlobalContext context;
    private final ChannelPool channelPool;
    private final NioEventLoopGroup boss;
    private final NioEventLoopGroup worker;
    /**
     * Connection attempts must not block the Raft core executor.  A failed
     * endpoint can otherwise make a single replication round wait for the OS
     * TCP timeout and prevent responses from healthy followers from being
     * processed.
     */
    private final Map<String, ChannelFuture> pendingConnections = new ConcurrentHashMap<>();

    public Connector(GlobalContext context) {
        this.context = context;
        this.channelPool = context.getChannelPool();
        this.boss = context.getBoss();
        this.worker = context.getWorker();
        this.bootstrap = newBootstrap(context.getWorker());
    }

    public Bootstrap newBootstrap(EventLoopGroup worker) {
        return new Bootstrap().group(worker)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, Boolean.TRUE)
                .handler(new CoreChannelInitializer(context));
    }

    public void listen(InetSocketAddress address) {
        ServerBootstrap serverBootstrap = new ServerBootstrap().group(boss, worker)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, Boolean.TRUE)
                .childHandler(new CoreChannelInitializer(context));
        try {
            serverBootstrap.bind(address).addListener(future -> {
                if (future.isSuccess()) {
                    log.info("Connector start in {}", address);
                }
            }).sync();
        } catch (InterruptedException e) {
            log.error("failed to start Connector.");
            Thread.currentThread().interrupt();
        }
    }

    public Channel getConnection(InetSocketAddress socketAddress, String remoteId, boolean channelCached) {
        Channel channel;
        if (channelCached) {
            channel = channelPool.getChannel(remoteId);
            if (channel != null) {
                if (!channel.isOpen() || !channel.isActive()) {
                    // channel is closed, must be removed
                    channelPool.removeChannel(remoteId);
                } else {
                    return channel;
                }
            }
        }
        channel = connect(socketAddress);
        if (channel != null && channelCached) {
            channelPool.cacheChannel(remoteId, channel);
            channel.closeFuture().addListener(future -> {
                if (future.isSuccess()) {
                    channelPool.removeChannel(remoteId);
                }
            });
        }
        return channel;
    }

    public Channel connect(InetSocketAddress socketAddress) {
        try {
            return bootstrap.connect(socketAddress).sync().channel();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("connection to {} was interrupted", socketAddress);
        } catch (Exception e) {
            log.debug("failed to connect to {}", socketAddress, e);
        }
        return null;
    }

    public void send(Message message, EndpointMetaData metaData) {
        if (message == null || metaData == null || context.isClosed()) {
            return;
        }

        String remoteId = metaData.getNodeId();
        Channel channel = getActiveCachedChannel(remoteId);
        if (channel != null) {
            channel.writeAndFlush(message);
            log.debug("encode a message[{}] to [{}]", message, channel);
            return;
        }

        // Establish the connection asynchronously.  All messages targeting
        // the same endpoint attach to one in-flight attempt, preserving the
        // ordering supplied by the event loop while keeping the core thread
        // available for elections and follower responses.
        ChannelFuture connection = pendingConnections.computeIfAbsent(remoteId,
                id -> startConnection(metaData.getConnectorAddress(), id));
        if (connection == null) {
            return;
        }
        connection.addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess() || context.isClosed()) {
                return;
            }
            Channel connected = future.channel();
            connected.writeAndFlush(message);
            log.debug("encode a message[{}] to [{}]", message, connected);
        });
    }

    public void send(Command cmd, EndpointMetaData metaData) {
        if (cmd == null || metaData == null || context.isClosed()) {
            return;
        }
        // Commands such as SyncingCommand are one-shot messages.  They also
        // use an asynchronous connect so an unavailable joining node cannot
        // stall the leader's state-machine executor.
        ChannelFuture connection;
        try {
            connection = bootstrap.connect(metaData.getCommandAddress());
        } catch (RuntimeException e) {
            log.debug("failed to start command connection to {}", metaData, e);
            return;
        }
        connection.addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess() || context.isClosed()) {
                return;
            }
            Channel channel = future.channel();
            channel.writeAndFlush(cmd).addListener(writeFuture -> {
                log.debug("encode a cmd[{}] to [{}]", cmd, channel);
                channel.disconnect();
            });
        });
    }

    private Channel getActiveCachedChannel(String remoteId) {
        Channel channel = channelPool.getChannel(remoteId);
        if (channel == null) {
            return null;
        }
        if (channel.isOpen() && channel.isActive()) {
            return channel;
        }
        channelPool.removeChannel(remoteId);
        return null;
    }

    private ChannelFuture startConnection(InetSocketAddress socketAddress, String remoteId) {
        final ChannelFuture connection;
        try {
            connection = bootstrap.connect(socketAddress);
        } catch (RuntimeException e) {
            pendingConnections.remove(remoteId);
            log.debug("failed to start connection to {}", socketAddress, e);
            return null;
        }
        connection.addListener((ChannelFutureListener) future -> {
            pendingConnections.remove(remoteId, connection);
            if (!future.isSuccess() || context.isClosed()) {
                if (!future.isSuccess()) {
                    log.debug("failed to connect to {}", socketAddress, future.cause());
                }
                return;
            }
            Channel channel = future.channel();
            channelPool.cacheChannel(remoteId, channel);
            channel.closeFuture().addListener((ChannelFutureListener) closeFuture -> {
                if (channelPool.getChannel(remoteId) == channel) {
                    channelPool.removeChannel(remoteId);
                }
            });
        });
        return connection;
    }
}
