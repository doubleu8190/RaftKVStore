package cn.ttplatform.wh.support;

import cn.ttplatform.wh.config.RunMode;
import cn.ttplatform.wh.constant.ErrorMessage;
import cn.ttplatform.wh.GlobalContext;
import java.util.concurrent.RejectedExecutionException;

/**
 * @author Wang Hao
 * @date 2021/4/29 0:03
 */
public abstract class AbstractDistributableHandler implements DistributableHandler {

    protected GlobalContext context;

    protected AbstractDistributableHandler(GlobalContext context) {
        this.context = context;
    }

    @Override
    public void handle(Distributable distributable) {
        if (context.isClosed()) {
            return;
        }
        RunMode mode = context.getNode().getMode();
        try {
            if (mode == RunMode.SINGLETON) {
                context.getExecutor().execute(() -> doHandleInSingleMode(distributable));
            } else {
                context.getExecutor().execute(() -> doHandleInClusterMode(distributable));
            }
        } catch (RejectedExecutionException e) {
            // A channel can receive a final packet while Node.stop() is
            // tearing down the core executor.  The node is already closed,
            // so dropping that packet is the only safe action.
        }
    }

    /**
     * process a distributable msg in cluster mode
     *
     * @param distributable distributable msg
     */
    public abstract void doHandleInClusterMode(Distributable distributable);

    /**
     * process a distributable msg in single mode
     *
     * @param distributable distributable msg
     */
    public void doHandleInSingleMode(Distributable distributable) {
        throw new UnsupportedOperationException(ErrorMessage.MESSAGE_TYPE_ERROR);
    }
}
