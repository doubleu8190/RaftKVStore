package cn.ttplatform.wh.data.support;

import cn.ttplatform.wh.support.NamedThreadFactory;
import lombok.extern.slf4j.Slf4j;

import java.util.TreeSet;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * @author Wang Hao
 * @date 2021/6/8 10:48
 */
@Slf4j
public class PriorityFlushStrategy implements FlushStrategy {

    private volatile boolean shutdown;
    private final ScheduledThreadPoolExecutor executor;
    private final TreeSet<AsyncFileOperator.Block> blocks;
    private final Runnable forceAction;
    private volatile boolean forcePending;

    public PriorityFlushStrategy(String prefix, long interval, Runnable forceAction) {
        this.blocks = new TreeSet<>((left, right) -> Long.compare(left.getStartOffset(), right.getStartOffset()));
        this.forceAction = forceAction;
        this.executor = new ScheduledThreadPoolExecutor(1, new NamedThreadFactory(prefix + "-flush-"));
        this.executor.scheduleWithFixedDelay(this::flushQueued, interval, interval, TimeUnit.MILLISECONDS);
    }

    private void flushQueued() {
        if (shutdown) {
            return;
        }
        int pending;
        synchronized (blocks) {
            pending = blocks.size();
        }
        boolean flushed = false;
        for (int i = 0; i < pending; i++) {
            AsyncFileOperator.Block block;
            synchronized (blocks) {
                block = blocks.pollFirst();
            }
            if (block == null) {
                break;
            }
            try {
                flushed |= block.flush();
            } catch (RuntimeException e) {
                log.error("failed to flush block[{}].", block, e);
                if (block.dirty() && block.markQueued()) {
                    synchronized (blocks) {
                        if (!shutdown) {
                            blocks.add(block);
                        }
                    }
                }
            }
        }
        if (flushed) {
            forcePending = true;
        }
        if (forcePending) {
            forcePending = false;
            if (!forceFile()) {
                forcePending = true;
            }
        }
    }

    private boolean forceFile() {
        try {
            forceAction.run();
            return true;
        } catch (RuntimeException e) {
            log.error("failed to force data file.", e);
            return false;
        }
    }

    @Override
    public void requestForce() {
        forcePending = true;
    }

    @Override
    public void flush(AsyncFileOperator.Block block) {
        if (shutdown) {
            return;
        }
        synchronized (blocks) {
            if (!shutdown) {
                blocks.add(block);
            }
        }
    }

    @Override
    public void remove(AsyncFileOperator.Block block) {
        synchronized (blocks) {
            blocks.remove(block);
        }
    }

    @Override
    public void synFlushAll() {
        shutdown = true;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        boolean flushed = false;
        while (true) {
            AsyncFileOperator.Block block;
            synchronized (blocks) {
                block = blocks.pollFirst();
            }
            if (block == null) {
                break;
            }
            try {
                flushed |= block.flush();
            } catch (RuntimeException e) {
                log.error("failed to flush block[{}] during close.", block, e);
            }
        }
        if (flushed) {
            forcePending = true;
        }
        if (forcePending) {
            forcePending = false;
            if (!forceFile()) {
                log.error("failed to force data file during close.");
            }
        }
    }

}
