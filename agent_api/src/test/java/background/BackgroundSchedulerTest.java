package dev.aikido.agent_api.background;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
            assertTrue(thread.getName().startsWith("zen-background-"));
        } finally {
            scheduler.shutdownNow();
        }
    }
}
