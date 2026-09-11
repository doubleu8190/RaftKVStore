package cn.ttplatform.wh.scheduler;

import java.util.concurrent.ScheduledFuture;

/**
 * @author Wang Hao
 * @date 2020/6/30 下午9:25
 */
public interface Scheduler {

    /**
     * Regularly perform election timeout tasks
     *
     * @param task election timeout tasks
     * @return ScheduledFuture
     */
    ScheduledFuture<?> scheduleElectionTimeoutTask(Runnable task);

    /**
     * Regularly perform log replication tasks
     *
     * @param task log replication tasks
     * @return ScheduledFuture
     */
    ScheduledFuture<?> scheduleLogReplicationTask(Runnable task);

    /**
     * Schedule a one-shot task to execute after the given delay.
     *
     * @param task  the task to run
     * @param delay delay in milliseconds
     * @return ScheduledFuture
     */
    ScheduledFuture<?> scheduleOnce(Runnable task, long delay);

    /**
     * Close the thread pool immediately
     */
    void close();

}
