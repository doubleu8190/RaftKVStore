package cn.ttplatform.wh.scheduler;

import cn.ttplatform.wh.config.ServerProperties;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;

/**
 * @author Wang Hao
 * @date 2020/6/30 下午9:28
 */
public class SingleThreadScheduler implements Scheduler {

    private final ServerProperties properties;
    private final ScheduledExecutorService scheduler;
    private final ThreadPoolExecutor executor;
    private volatile boolean closed;

    public SingleThreadScheduler(ServerProperties properties, ThreadPoolExecutor executor) {
        this.properties = properties;
        this.scheduler = new ScheduledThreadPoolExecutor(1, r -> new Thread(r, "scheduler"));
        this.executor = executor;
    }

    @Override
    public ScheduledFuture<?> scheduleElectionTimeoutTask(Runnable task) {
        if (closed) {
            return null;
        }
        int maxElectionTimeout = properties.getMaxElectionTimeout();
        int minElectionTimeout = properties.getMinElectionTimeout();
        int timeout = ThreadLocalRandom.current().nextInt(maxElectionTimeout - minElectionTimeout) + minElectionTimeout;
        try {
            return scheduler.schedule(createTask(task), timeout, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    @Override
    public ScheduledFuture<?> scheduleLogReplicationTask(Runnable task) {
        if (closed) {
            return null;
        }
        long delay = properties.getLogReplicationDelay();
        long interval = properties.getLogReplicationInterval();
        try {
            return scheduler.scheduleWithFixedDelay(createTask(task), delay, interval, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    @Override
    public ScheduledFuture<?> scheduleOnce(Runnable task, long delay) {
        if (closed) {
            return null;
        }
        try {
            return scheduler.schedule(createTask(task), delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    public Runnable createTask(Runnable task) {
        return () -> {
            if (closed || executor.isShutdown()) {
                return;
            }
            try {
                executor.execute(task);
            } catch (RejectedExecutionException e) {
                // A scheduled wrapper may already be running while shutdown
                // closes the core executor. That race is expected during node
                // teardown and must not escape from a scheduler thread.
            }
        };
    }

    @Override
    public void close() {
        closed = true;
        scheduler.shutdownNow();
    }

}
