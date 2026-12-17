package cn.ttplatform.wh.message.handler;

import cn.ttplatform.wh.message.InstallSnapshotMessage;
import cn.ttplatform.wh.message.InstallSnapshotResultMessage;
import cn.ttplatform.wh.constant.DistributableType;
import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.data.DataManager;
import cn.ttplatform.wh.role.Role;
import cn.ttplatform.wh.role.RoleType;
import cn.ttplatform.wh.support.AbstractDistributableHandler;
import cn.ttplatform.wh.support.Distributable;
import lombok.extern.slf4j.Slf4j;

import static cn.ttplatform.wh.role.RoleType.LEADER;

/**
 * @author Wang Hao
 * @date 2021/2/17 1:33
 */
@Slf4j
public class InstallSnapshotMessageHandler extends AbstractDistributableHandler {

    public InstallSnapshotMessageHandler(GlobalContext context) {
        super(context);
    }

    @Override
    public int getHandlerType() {
        return DistributableType.INSTALL_SNAPSHOT;
    }

    @Override
    public void doHandleInClusterMode(Distributable distributable) {
        InstallSnapshotMessage message = (InstallSnapshotMessage) distributable;
        InstallSnapshotResultMessage resultMessage = process(message, deferredResult ->
                context.sendMessage(deferredResult, message.getSourceId()));
        if (resultMessage != null) {
            context.sendMessage(resultMessage, message.getSourceId());
        }
    }

    private InstallSnapshotResultMessage process(InstallSnapshotMessage message,
                                                 java.util.function.Consumer<InstallSnapshotResultMessage> deferredResult) {
        int term = message.getTerm();
        Role role = context.getNode().getRole();
        int currentTerm = role.getTerm();
        if (currentTerm > term) {
            return InstallSnapshotResultMessage.builder().term(currentTerm).success(false).build();
        }
        if (term > currentTerm) {
            return installSnapshot(message, deferredResult);
        }
        RoleType roleType = role.getType();
        if (roleType == LEADER) {
            log.warn("receive install snapshot message from another leader {}, ignore", message.getSourceId());
            return null;
        }
        return installSnapshot(message, deferredResult);
    }

    private InstallSnapshotResultMessage installSnapshot(InstallSnapshotMessage message,
                                                         java.util.function.Consumer<InstallSnapshotResultMessage> deferredResult) {
        context.rememberLeaderEndpoint(message.getSourceId(), message.getTerm());
        context.getNode().changeToFollower(message.getTerm(), message.getSourceId(), null, 0, 0, System.currentTimeMillis());
        DataManager dataManager = context.getDataManager();
        if (dataManager.isInstalledSnapshot(message)) {
            // The previous final-chunk response may have been lost.  The
            // snapshot is already active, so acknowledge the retry without
            // applying the state machine a second time.
            return successResult(message);
        }
        if (dataManager.isObsoleteSnapshot(message)) {
            // The snapshot is already covered by local state.  Reporting a
            // failure would make the leader restart the transfer at offset
            // zero and never switch back to log replication.
            log.info("snapshot[index={}] is already covered locally, ask the leader to continue with logs",
                    message.getLastIncludeIndex());
            return installedResult(message);
        }
        boolean installRes;
        try {
            if (message.isDone()) {
                installRes = dataManager.installSnapshot(message, () -> {
                    log.info("install snapshot task is completed, then apply snapshot");
                    context.applySnapshot(message.getLastIncludeIndex());
                    deferredResult.accept(successResult(message));
                });
            } else {
                installRes = dataManager.installSnapshot(message);
            }
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            // means that maybe message is expired or leader had changed but the offset is incorrect.
            log.error(e.getMessage());
            return InstallSnapshotResultMessage.builder().term(message.getTerm()).success(false).build();
        }
        if (!installRes) {
            return InstallSnapshotResultMessage.builder().term(message.getTerm()).success(false).build();
        }
        if (message.isDone()) {
            // The result must be sent after the snapshot has been exchanged
            // and applied.  Otherwise the leader can immediately send log
            // entries while this node still exposes the previous state.
            return null;
        }
        return successResult(message);
    }

    private InstallSnapshotResultMessage successResult(InstallSnapshotMessage message) {
        return InstallSnapshotResultMessage.builder()
                .offset(message.getOffset() + message.getChunk().length)
                .term(message.getTerm())
                .done(message.isDone())
                .success(true)
                .lastIncludeIndex(message.getLastIncludeIndex())
                .build();
    }

    private InstallSnapshotResultMessage installedResult(InstallSnapshotMessage message) {
        DataManager dataManager = context.getDataManager();
        return InstallSnapshotResultMessage.builder()
                .offset(dataManager.getSnapshotSize())
                .term(message.getTerm())
                .done(true)
                .success(true)
                .lastIncludeIndex(dataManager.getLastIncludeIndex())
                .build();
    }
}
