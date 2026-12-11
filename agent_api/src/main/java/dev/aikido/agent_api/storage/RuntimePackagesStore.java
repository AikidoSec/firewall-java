package dev.aikido.agent_api.storage;

import com.google.gson.Gson;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class RuntimePackagesStore {
    public static final int MAX_PACKAGES = 5000;
    // The server limits the UTF-8 JSON for the packages array, including escaping.
    private static final int MAX_BATCH_BYTES = 2 * 1024 * 1024;
    private static final Gson GSON = new Gson();
    private static final Map<String, RuntimePackage> PACKAGES = new LinkedHashMap<>();

    private RuntimePackagesStore() {}

    public static synchronized void addAll(Collection<RuntimePackage> packages) {
        for (RuntimePackage pkg : packages) {
            if (PACKAGES.size() >= MAX_PACKAGES) {
                return;
            }
            PACKAGES.putIfAbsent(packageKey(pkg), pkg);
        }
    }

    public static List<RuntimePackage> getPackagesAsList() {
        List<RuntimePackage> pending;
        synchronized (RuntimePackagesStore.class) {
            pending = new ArrayList<>(PACKAGES.values());
        }
        List<RuntimePackage> batch = new ArrayList<>();
        int batchBytes = 2; // JSON array brackets
        for (RuntimePackage pkg : pending) {
            int packageBytes = GSON.toJson(pkg).getBytes(StandardCharsets.UTF_8).length;
            if (!batch.isEmpty()) {
                packageBytes++; // comma
            }
            if (batchBytes + packageBytes > MAX_BATCH_BYTES) {
                break;
            }
            batch.add(pkg);
            batchBytes += packageBytes;
        }
        return batch;
    }

    public static synchronized void acknowledge(List<RuntimePackage> batch) {
        for (RuntimePackage pkg : batch) {
            PACKAGES.remove(packageKey(pkg), pkg);
        }
    }

    private static String packageKey(RuntimePackage pkg) {
        return pkg.name() + '\0' + pkg.version();
    }
}
