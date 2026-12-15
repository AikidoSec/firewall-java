package storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.aikido.agent_api.background.cloud.api.events.APIEvent;
import dev.aikido.agent_api.storage.AttackQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class AttackQueueTest {
    @BeforeEach
    @AfterEach
    public void clearQueue() {
        AttackQueue.clear();
    }

    @Test
    public void testDropsEventsWhenFull() {
        for (int i = 0; i < 150; i++) {
            AttackQueue.add(new APIEvent() {});
        }
        assertEquals(100, AttackQueue.getSize());
    }

    @Test
    public void testBetaReportsHaveSeparateCapacityAndLowerPriority() throws InterruptedException {
        APIEvent betaReport = new APIEvent() {};
        APIEvent regularEvent = new APIEvent() {};
        for (int i = 0; i < 150; i++) {
            AttackQueue.addBetaReport(betaReport);
        }
        assertEquals(10, AttackQueue.getSize());

        for (int i = 0; i < 100; i++) {
            AttackQueue.add(regularEvent);
        }
        assertEquals(110, AttackQueue.getSize());
        for (int i = 0; i < 100; i++) {
            assertSame(regularEvent, AttackQueue.get());
        }
        assertSame(betaReport, AttackQueue.get());
    }
}
