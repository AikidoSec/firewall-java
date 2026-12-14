package dev.aikido.agent_api.background;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class BackgroundSchedulerTest {
    @Test
    void schedulerThreadsDoNotKeepTheJvmAlive() throws Exception {
        ScheduledExecutorService scheduler = BackgroundProcess.createScheduler();
        try {
            Thread thread = scheduler
                    .schedule(Thread::currentThread, 0, TimeUnit.MILLISECONDS)
                    .get(5, TimeUnit.SECONDS);

            assertTrue(thread.isDaemon());
            assertTrue(thread.getName().matches("pool-\\d+-thread-\\d+"), thread.getName());
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void schedulerThreadsUseNormalPriorityRegardlessOfTheCaller() throws Exception {
        ScheduledExecutorService scheduler = BackgroundProcess.createScheduler();
        AtomicReference<ScheduledFuture<Thread>> worker = new AtomicReference<>();
        // Pool threads are created by whichever thread schedules the first task, so schedule from a low-priority one.
        Thread lowPriorityCaller =
                new Thread(() -> worker.set(scheduler.schedule(Thread::currentThread, 0, TimeUnit.MILLISECONDS)));
        lowPriorityCaller.setPriority(Thread.MIN_PRIORITY);
        lowPriorityCaller.start();
        lowPriorityCaller.join();

        try {
            Thread thread = worker.get().get(5, TimeUnit.SECONDS);

            assertEquals(Thread.NORM_PRIORITY, thread.getPriority());
        } finally {
            scheduler.shutdownNow();
        }
    }
}
