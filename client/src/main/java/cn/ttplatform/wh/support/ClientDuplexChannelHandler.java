package cn.ttplatform.wh.support;

import cn.ttplatform.wh.ClusterInfo;
import cn.ttplatform.wh.cmd.ClusterChangeResultCommand;
import cn.ttplatform.wh.cmd.Command;
import cn.ttplatform.wh.cmd.GetClusterInfoResultCommand;
import cn.ttplatform.wh.cmd.GetResultCommand;
import cn.ttplatform.wh.cmd.RedirectCommand;
import cn.ttplatform.wh.cmd.RequestFailedCommand;
import cn.ttplatform.wh.cmd.SetResultCommand;
import cn.ttplatform.wh.constant.DistributableType;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;

/**
 * Netty handler that processes server responses and dispatches them to pending
 * {@link ResponseFuture} instances.
 *
 * Handles:
 * - Normal responses: completes the matching future
 * - RedirectCommand: triggers leader reconnection via {@link RedirectHandler}
 * - Connection loss: fails all pending futures
 *
 * @author Wang Hao
 * @date 2021/5/26 21:25
 */
@Slf4j
@ChannelHandler.Sharable
public class ClientDuplexChannelHandler extends ChannelDuplexHandler {

    private final Map<String, ResponseFuture<?>> pendingRequests;
    private final Map<String, Command> pendingCommands;
    private volatile RedirectHandler redirectHandler;
    private volatile boolean redirecting;

    public ClientDuplexChannelHandler() {
        this.pendingRequests = new ConcurrentHashMap<>();
        this.pendingCommands = new ConcurrentHashMap<>();
    }

    public void setRedirectHandler(RedirectHandler redirectHandler) {
        this.redirectHandler = redirectHandler;
    }

    public Map<String, ResponseFuture<?>> getPendingRequests() {
        return pendingRequests;
    }

    public Map<String, Command> getPendingCommands() {
        return pendingCommands;
    }

    /**
     * Register a pending future so it can be completed when the response arrives.
     */
    public void registerFuture(String commandId, ResponseFuture<?> future) {
        pendingRequests.put(commandId, future);
    }

    public void registerFuture(String commandId, ResponseFuture<?> future, Command command) {
        pendingRequests.put(commandId, future);
        pendingCommands.put(commandId, command);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof Command) {
            Command command = (Command) msg;
            handleCommand(command);
        } else {
            log.warn("Received unexpected message type: {}", msg.getClass().getName());
        }
    }

    @SuppressWarnings("unchecked")
    private void handleCommand(Command command) {
        String commandId = command.getId();
        Command originalCommand = pendingCommands.get(commandId);
        ResponseFuture<?> future = pendingRequests.remove(commandId);
        pendingCommands.remove(commandId);

        if (future == null) {
            log.debug("No pending future for command id: {} (type: {})", commandId, command.getType());
            return;
        }

        if (command instanceof RedirectCommand) {
            // The command was received by a follower. Keep the original
            // request so the client can resend it after reconnecting.
            pendingRequests.put(commandId, future);
            if (originalCommand != null) {
                pendingCommands.put(commandId, originalCommand);
            }
            handleRedirect((RedirectCommand) command);
            return;
        }

        if (command instanceof RequestFailedCommand) {
            RequestFailedCommand failed = (RequestFailedCommand) command;
            future.completeExceptionally(
                new ClientException("Server rejected request: " + failed.getFailedMessage()));
            return;
        }

        try {
            if (future instanceof ResponseFuture) {
                completeFuture((ResponseFuture<Object>) future, command);
            } else {
                log.warn("Unknown future type for command id: {}", commandId);
            }
        } catch (Exception e) {
            log.error("Failed to handle response for command id: {}", commandId, e);
            future.completeExceptionally(
                new ClientException("Failed to process response", e));
        }
    }

    @SuppressWarnings("unchecked")
    private void completeFuture(ResponseFuture<Object> future, Command command) {
        switch (command.getType()) {
            case DistributableType.SET_COMMAND_RESULT:
                SetResultCommand setResult = (SetResultCommand) command;
                future.complete(setResult.isResult());
                break;
            case DistributableType.GET_COMMAND_RESULT:
                GetResultCommand getResult = (GetResultCommand) command;
                future.complete(getResult.getValue());
                break;
            case DistributableType.CLUSTER_CHANGE_RESULT_COMMAND:
                ClusterChangeResultCommand changeResult = (ClusterChangeResultCommand) command;
                future.complete(changeResult.isDone());
                break;
            case DistributableType.GET_CLUSTER_INFO_RESULT_COMMAND:
                GetClusterInfoResultCommand infoResult = (GetClusterInfoResultCommand) command;
                ClusterInfo info = ClusterInfo.builder()
                    .leader(infoResult.getLeader())
                    .phase(infoResult.getPhase())
                    .mode(infoResult.getMode())
                    .oldConfig(infoResult.getOldConfig())
                    .newConfig(infoResult.getNewConfig())
                    .size(infoResult.getSize())
                    .build();
                future.complete(info);
                break;
            default:
                log.warn("Unexpected response type {} for command id: {}", command.getType(),
                    command.getId());
                future.completeExceptionally(
                    new ClientException("Unexpected response type: " + command.getType()));
        }
    }

    private void handleRedirect(RedirectCommand redirect) {
        log.info("Received redirect to leader: {}, endpointMetaData: {}",
            redirect.getLeader(), redirect.getEndpointMetaData());

        // Trigger reconnection to the leader
        redirecting = true;
        if (redirectHandler != null) {
            redirectHandler.onRedirect(redirect.getLeader(), redirect.getEndpointMetaData());
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        log.warn("Channel inactive, failing {} pending requests. redirecting={}",
                pendingRequests.size(), redirecting);
        if (redirecting) {
            // During redirect, pending requests are preserved for resending
            // on the new connection. Only remove requests whose futures have
            // already timed out or been cancelled.
            pendingRequests.entrySet().removeIf(entry -> {
                ResponseFuture<?> future = entry.getValue();
                if (future.isDone()) {
                    pendingCommands.remove(entry.getKey());
                    return true;
                }
                return false;
            });
            return;
        }
        failAllPending(new ClientException("Connection lost"));
    }

    public void finishRedirect() {
        redirecting = false;
    }

    /**
     * Fail all pending requests with the given cause. Called when the new
     * leader connection cannot be established, so there is no hope of
     * resending pending commands.
     */
    public void failAllPending(Exception cause) {
        for (ResponseFuture<?> future : pendingRequests.values()) {
            future.completeExceptionally(cause);
        }
        pendingRequests.clear();
        pendingCommands.clear();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.error("Exception in client channel: {}", cause.getMessage(), cause);
        ctx.close();
    }

    /**
     * Callback interface for handling redirects.
     */
    @FunctionalInterface
    public interface RedirectHandler {
        void onRedirect(String leaderId, String endpointMetaData);
    }
}
