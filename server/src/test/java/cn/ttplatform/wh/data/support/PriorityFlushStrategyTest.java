package cn.ttplatform.wh.data.support;

import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class PriorityFlushStrategyTest {

    @Test
    public void shouldForceEvenWithoutDirtyBlocksInQueue() throws Exception {
        AtomicInteger forceCalls = new AtomicInteger();
        PriorityFlushStrategy strategy = new PriorityFlushStrategy("forced", 10L, forceCalls::incrementAndGet);
        try {
            strategy.requestForce();
            waitUntil(() -> forceCalls.get() > 0);
            assertTrue(forceCalls.get() > 0);
        } finally {
            strategy.synFlushAll();
        }
    }

    @Test
    public void shouldRetryForceAfterFailure() throws Exception {
        AtomicInteger forceCalls = new AtomicInteger();
        PriorityFlushStrategy strategy = new PriorityFlushStrategy("retry", 10L, () -> {
            if (forceCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("injected force failure");
            }
        });
        try {
            strategy.requestForce();
            waitUntil(() -> forceCalls.get() >= 2);
            assertTrue(forceCalls.get() >= 2);
        } finally {
            strategy.synFlushAll();
        }
    }

    private static void waitUntil(Waiter condition) throws Exception {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < deadline && !condition.done()) {
            Thread.sleep(5L);
        }
    }

    @FunctionalInterface
    private interface Waiter {
        boolean done();
    }
}
