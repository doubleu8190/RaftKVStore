package cn.ttplatform.wh.handler;

import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.cmd.ClusterChangeCommand;
import cn.ttplatform.wh.cmd.RequestFailedCommand;
import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.constant.DistributableType;
import cn.ttplatform.wh.constant.ErrorMessage;
import cn.ttplatform.wh.group.EndpointMetaData;
import cn.ttplatform.wh.group.Phase;
import cn.ttplatform.wh.support.AbstractDistributableHandler;
import cn.ttplatform.wh.support.Distributable;

import java.util.HashSet;
import java.util.Set;

import lombok.extern.slf4j.Slf4j;

/**
 * @author Wang Hao
 * @date 2021/4/23 23:26
 */
@Slf4j
public class ClusterChangeCommandHandler extends AbstractDistributableHandler {

    private final RequestFailedCommand requestFailedCommand = new RequestFailedCommand();

    public ClusterChangeCommandHandler(GlobalContext context) {
        super(context);
    }

    @Override
    public void doHandleInSingleMode(Distributable distributable) {
        ServerProperties properties = context.getProperties();
        if (properties.getClusterInfo() == null || properties.getClusterInfo().isBlank()) {
            properties.setClusterInfo(String.format("%s,%s,%d,%d", properties.getNodeId(),
                    properties.getConnectorHost(), properties.getPort(), properties.getConnectorPort()));
        }
        context.enterClusterMode();
        context.getNode().changeToLeader(context.getNode().getTerm());
        doHandleInClusterMode(distributable);
    }

    @Override
    public void doHandleInClusterMode(Distributable distributable) {
        ClusterChangeCommand cmd = (ClusterChangeCommand) distributable;
        log.info("receive an ClusterChangeCommand");
        if (context.currentPhase() != Phase.STABLE) {
            log.info("the phase[{}] is not STABLE.", context.currentPhase());
            replyFailure(cmd.getId(), String.format(ErrorMessage.NOT_STABLE_PHASE, context.currentPhase()));
        } else if (!isValidConfig(cmd.getNewConfig())) {
            log.info("reject invalid cluster change config: {}", cmd.getNewConfig());
            replyFailure(cmd.getId(), ErrorMessage.INVALID_CLUSTER_CHANGE_CONFIG);
        } else if (!context.setCurrentClusterChangeTask(cmd)) {
            log.info("there is a ClusterChangeCommand being executed");
            replyFailure(cmd.getId(), ErrorMessage.CLUSTER_CHANGE_IN_PROGRESS);
        } else {
            Set<String> newConfigStr = cmd.getNewConfig();
            Set<EndpointMetaData> newConfig = new HashSet<>((int) (newConfigStr.size() / 0.75f) + 1);
            newConfigStr.forEach(metaData -> newConfig.add(new EndpointMetaData(metaData.trim())));
            if (context.updateNewConfig(newConfig)) {
                // If there is no added node, go directly to the OLD_NEW phase
                log.info("there is no added node");
                context.enterOldNewPhase();
            } else {
                context.enterSyncingPhase();
            }
        }
    }

    private boolean isValidConfig(Set<String> config) {
        if (config == null || config.isEmpty()) {
            return false;
        }
        Set<String> nodeIds = new HashSet<>();
        try {
            for (String metadata : config) {
                if (metadata == null || metadata.isBlank()) {
                    return false;
                }
                EndpointMetaData endpoint = new EndpointMetaData(metadata.trim());
                if (endpoint.getNodeId().isBlank() || endpoint.getHost().isBlank()
                        || endpoint.getCommandPort() < 1 || endpoint.getCommandPort() > 65535
                        || endpoint.getConnectorPort() < 1 || endpoint.getConnectorPort() > 65535
                        || !nodeIds.add(endpoint.getNodeId())) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void replyFailure(String commandId, String message) {
        requestFailedCommand.setId(commandId);
        requestFailedCommand.setFailedMessage(message);
        context.getChannelPool().reply(commandId, requestFailedCommand);
    }

    @Override
    public int getHandlerType() {
        return DistributableType.CLUSTER_CHANGE_COMMAND;
    }
}
