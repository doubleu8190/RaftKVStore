package cn.ttplatform.wh.handler;

import cn.ttplatform.wh.cmd.RequestFailedCommand;
import cn.ttplatform.wh.cmd.SetCommand;
import cn.ttplatform.wh.constant.DistributableType;
import cn.ttplatform.wh.GlobalContext;
import cn.ttplatform.wh.data.log.Log;
import cn.ttplatform.wh.support.AbstractDistributableHandler;
import cn.ttplatform.wh.support.Distributable;

/**
 * @author Wang Hao
 * @date 2021/2/21 15:56
 */
public class SetCommandHandler extends AbstractDistributableHandler {

    public SetCommandHandler(GlobalContext context) {
        super(context);
    }

    @Override
    public void doHandleInSingleMode(Distributable distributable) {
        SetCommand setCommand = (SetCommand) distributable;
        int currentTerm = context.getNode().getTerm();
        int index = context.pendingLog(Log.SET, context.getKvEntrySerializer().serialize(setCommand.getKeyValuePair()));
        context.addPendingCommand(index, setCommand);
        if (context.canAdvanceCommitIndex(index, currentTerm)) {
            context.getDataManager().advanceCommitIndex(index);
            context.advanceLastApplied(index);
        }
    }

    @Override
    public void doHandleInClusterMode(Distributable distributable) {
        SetCommand setCommand = (SetCommand) distributable;
        if (!context.canAcceptPendingCommand()) {
            context.getChannelPool().reply(setCommand.getId(),
                    RequestFailedCommand.builder().id(setCommand.getId())
                            .failedMessage("Server is overloaded, please retry later.").build());
            return;
        }
        int index = context.pendingLog(Log.SET, context.getKvEntrySerializer().serialize(setCommand.getKeyValuePair()));
        context.addPendingCommand(index, setCommand);
        // Schedule a coalesced log replication so that multiple SET commands
        // arriving within the coalescing window are batched into a single
        // replication round. The timer is a no-op if one is already active.
        context.scheduleLogReplicationCoalescing();
    }

    @Override
    public int getHandlerType() {
        return DistributableType.SET_COMMAND;
    }

}
