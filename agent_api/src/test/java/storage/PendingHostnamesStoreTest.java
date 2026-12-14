package storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.aikido.agent_api.storage.PendingHostnamesStore;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class PendingHostnamesStoreTest {
    @AfterEach
    void tearDown() {
        PendingHostnamesStore.clear();
    }

    @Test
    void scopeStaysTheSameWhileTheRequestRecordsAndConsumesHostnames() {
        Object scope = PendingHostnamesStore.currentScope();
        PendingHostnamesStore.add("example.com", 443);
        assertSame(scope, PendingHostnamesStore.currentScope());
        assertEquals(Set.of(443), PendingHostnamesStore.getAndRemove("example.com"));
        assertSame(scope, PendingHostnamesStore.currentScope());
    }

    @Test
    void clearEmptiesTheStoreAndStartsANewScope() {
        PendingHostnamesStore.add("example.com", 443);
        Object scope = PendingHostnamesStore.currentScope();

        PendingHostnamesStore.clear();

        assertTrue(PendingHostnamesStore.getPorts("example.com").isEmpty());
        assertNotSame(scope, PendingHostnamesStore.currentScope());
    }

    @Test
    void openScopeStartsANewScopeAndRestoresThePreviousOne() {
        PendingHostnamesStore.add("outer.example", 80);
        Object outer = PendingHostnamesStore.currentScope();

        Runnable restore = PendingHostnamesStore.openScope();
        assertNotSame(outer, PendingHostnamesStore.currentScope());
        assertTrue(PendingHostnamesStore.getPorts("outer.example").isEmpty());
        PendingHostnamesStore.add("inner.example", 443);
        restore.run();

        assertSame(outer, PendingHostnamesStore.currentScope());
        assertEquals(Set.of(80), PendingHostnamesStore.getPorts("outer.example"));
        assertTrue(PendingHostnamesStore.getPorts("inner.example").isEmpty());
    }
}
