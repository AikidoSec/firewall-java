package storage;

import dev.aikido.agent_api.storage.RuntimePackage;
import dev.aikido.agent_api.storage.RuntimePackagesStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class RuntimePackagesStoreTest {
    @BeforeEach
    public void setUp() {
        RuntimePackagesStore.clear();
    }

    @AfterEach
    public void tearDown() {
        RuntimePackagesStore.clear();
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

        RuntimePackagesStore.clear();
        RuntimePackagesStore.addAll(List.of(new RuntimePackage("org.example:after-clear", "1.0.0", 2L)));
        assertEquals(1, RuntimePackagesStore.getPackagesAsList().size());
    }
}
