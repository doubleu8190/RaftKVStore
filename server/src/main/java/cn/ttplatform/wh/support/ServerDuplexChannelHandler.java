package cn.ttplatform.wh.support;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.Node;
import cn.ttplatform.wh.cmd.Command;
import cn.ttplatform.wh.cmd.GetCommand;
import cn.ttplatform.wh.constant.DistributableType;
import cn.ttplatform.wh.cmd.RedirectCommand;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.role.Follower;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.AttributeKey;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @author : wang hao
 * @date :  2020/8/16 0:19
 **/
@Slf4j
@Sharable
public class ServerDuplexChannelHandler extends AbstractDuplexChannelHandler {

    private final Map<Channel, LazyFlushStrategy> channelFlushStrategyMap;

    public ServerDuplexChannelHandler(GlobalContext context) {
        super(context);
        ServerProperties properties = context.getProperties();
        if (properties.isTcpNoDelay()) {
            channelFlushStrategyMap = null;
        } else {
            log.debug("enable lazy flush strategy.");
            channelFlushStrategyMap = new ConcurrentHashMap<>((int) (properties.getBlockSize() / 0.75f) + 1);
        }
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        Channel channel = ctx.channel();
        log.debug("active a channel[{}]", channel);
        ServerProperties properties = context.getProperties();
        if (channelFlushStrategyMap != null) {
            channelFlushStrategyMap.put(channel, new LazyFlushStrategy(channel, properties.getLazyFlushInterval(), properties.getLazyFlushThreshold()));
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        Channel channel = ctx.channel();
        if (msg instanceof Command) {
            Command command = (Command) msg;
            String commandId = command.getId();
            if (!canHandler(command, ctx)) {
                return;
            }
            channelPool.cacheChannel(commandId, channel);
            distributor.distribute(command);
        } else {
            log.error("unknown message type, msg is {} from {}", msg, channel);
            channel.close();
        }
    }

    private boolean canHandler(Command command, ChannelHandlerContext ctx) {
        Node node = context.getNode();
        // Cluster-info is a routing diagnostic: any live node can answer it
        // locally.  Redirecting it would make follower queries depend on the
        // very leader liveness that the caller is trying to observe.
        if (command.getType() == DistributableType.GET_CLUSTER_INFO_COMMAND) {
            return true;
        }
        // A local-only GET is an explicit diagnostic request.  It must not be
        // redirected, otherwise a process-level recovery test would observe
        // the leader's value instead of the replica being inspected.
        if (command instanceof GetCommand && ((GetCommand) command).isLocalOnly()) {
            return true;
        }
        if (!node.isLeader()) {
            String leaderId = null;
            if (node.isFollower()) {
                Follower role = (Follower) context.getNode().getRole();
                leaderId = role.getLeaderId();
            }
            log.debug("current role is not a leader, redirect request to node[id={}]", leaderId);
            RedirectCommand redirect = RedirectCommand.builder().id(command.getId()).leader(leaderId)
                .endpointMetaData(context.getCluster().getAllEndpointMetaData().toString()).build();
            Channel redirectChannel = ctx.channel();
            redirectChannel.writeAndFlush(redirect)
                .addListener(future -> {
                    if (!future.isSuccess()) {
                        log.warn("failed to send redirect command", future.cause());
                    }
                });
            return false;
        }
        return true;
    }

    @Override
    public void flush(ChannelHandlerContext ctx) throws Exception {
        if (channelFlushStrategyMap == null) {
            super.flush(ctx);
            return;
        }
        LazyFlushStrategy lazyFlushStrategy = channelFlushStrategyMap.get(ctx.channel());
        if (lazyFlushStrategy != null && lazyFlushStrategy.flush()) {
            super.flush(ctx);
        }
    }

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
        if (channelFlushStrategyMap != null) {
            channelFlushStrategyMap.remove(ctx.channel());
        }
        super.close(ctx, promise);
    }

}
