package storage;

import com.google.gson.Gson;
import dev.aikido.agent_api.storage.RuntimePackage;
import dev.aikido.agent_api.storage.RuntimePackagesStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RuntimePackagesStoreTest {
    @AfterEach
    public void tearDown() {
        List<RuntimePackage> batch;
        while (!(batch = RuntimePackagesStore.getPackagesAsList()).isEmpty()) {
            RuntimePackagesStore.acknowledge(batch);
        }
    }

    @Test
    public void testDeduplicatesOnNameAndVersion() {
        RuntimePackagesStore.addAll(List.of(
                new RuntimePackage("org.example:demo", "1.0.0", 1L),
                new RuntimePackage("org.example:demo", "1.0.0", 2L),
                new RuntimePackage("org.example:demo", "2.0.0", 3L)
        ));

        assertEquals(Set.of(
                new RuntimePackage("org.example:demo", "1.0.0", 1L),
                new RuntimePackage("org.example:demo", "2.0.0", 3L)
        ), new HashSet<>(RuntimePackagesStore.getPackagesAsList()));
    }

    @Test
    public void testStopsAddingPackagesAfterLimit() {
        List<RuntimePackage> packages = new ArrayList<>();
        for (int i = 0; i < 5010; i++) {
            packages.add(new RuntimePackage("org.example:demo-" + i, "1.0.0", 1L));
        }

        RuntimePackagesStore.addAll(packages);
        assertEquals(5000, RuntimePackagesStore.getPackagesAsList().size());

        RuntimePackagesStore.acknowledge(RuntimePackagesStore.getPackagesAsList());
        RuntimePackagesStore.addAll(List.of(new RuntimePackage("org.example:after-clear", "1.0.0", 2L)));
        assertEquals(1, RuntimePackagesStore.getPackagesAsList().size());
    }

    @Test
    void splitsBatchesBySerializedSizeAndKeepsTheRemainder() {
        List<RuntimePackage> packages = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            packages.add(new RuntimePackage("org.example:demo-" + i, "<".repeat(255), 1L));
        }
        RuntimePackagesStore.addAll(packages);

        List<RuntimePackage> reported = new ArrayList<>();
        Gson gson = new Gson();
        while (reported.size() < packages.size()) {
            List<RuntimePackage> batch = RuntimePackagesStore.getPackagesAsList();
            assertTrue(!batch.isEmpty() && batch.size() < packages.size());
            assertTrue(gson.toJson(batch).getBytes(StandardCharsets.UTF_8).length <= 2 * 1024 * 1024);
            reported.addAll(batch);
            RuntimePackagesStore.acknowledge(batch);
        }
        assertEquals(packages, reported);
    }
}
