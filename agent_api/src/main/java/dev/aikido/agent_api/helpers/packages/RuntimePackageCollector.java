package dev.aikido.agent_api.helpers.packages;

import dev.aikido.agent_api.storage.RuntimePackagesStore;

import java.security.ProtectionDomain;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

public final class RuntimePackageCollector {
    private static final int MAX_CACHED_LOCATIONS = 10_000;
    private static final int MAX_PENDING_LOCATIONS = 5_000;
    private static final BlockingQueue<ObservedLocation> PENDING_LOCATIONS = new ArrayBlockingQueue<>(MAX_PENDING_LOCATIONS);
    private static final Set<String> SEEN_CODE_SOURCES = new LinkedHashSet<>();
    private static final Set<String> OBSERVED_LOCATIONS = new LinkedHashSet<>();
    private static volatile Set<String> ignoredJarKeys = Set.of();

    private RuntimePackageCollector() {}

    public static void start(Collection<String> ignoredLocations) {
        Set<String> jarKeys = new HashSet<>();
        for (String ignoredLocation : ignoredLocations) {
            String locationKey = JarPackageScanner.getJarLocationKey(ignoredLocation);
            if (locationKey != null) {
                jarKeys.add(locationKey);
            }
        }
        ignoredJarKeys = Set.copyOf(jarKeys);
        Thread worker = new Thread(RuntimePackageCollector::processLocations, "aikido-package-scanner");
        worker.setDaemon(true);
        worker.start();
    }

    public static void observeClass(String className, ProtectionDomain protectionDomain) {
        if (className == null || className.startsWith("dev/aikido/") || className.startsWith("dev.aikido.")) {
            return;
        }
        try {
            if (protectionDomain == null || protectionDomain.getCodeSource() == null) {
                return;
            }
            observeLocation(protectionDomain.getCodeSource().getLocation().toString());
        } catch (Throwable ignored) {
            // Package reporting must never interfere with application class loading.
        }
    }

    private static synchronized void observeLocation(String location) {
        if (SEEN_CODE_SOURCES.contains(location)) {
            return;
        }
        String key = JarPackageScanner.getJarLocationKey(location);
        if (key != null && !ignoredJarKeys.contains(key) && !OBSERVED_LOCATIONS.contains(key)) {
            if (!PENDING_LOCATIONS.offer(new ObservedLocation(location, System.currentTimeMillis()))) {
                // Leave this location eligible for retry on the next class from the same JAR.
                return;
            }
            remember(OBSERVED_LOCATIONS, key);
        }
        remember(SEEN_CODE_SOURCES, location);
    }

    private static void remember(Set<String> cache, String value) {
        if (cache.size() >= MAX_CACHED_LOCATIONS) {
            var oldest = cache.iterator();
            oldest.next();
            oldest.remove();
        }
        cache.add(value);
    }

    private static void processLocations() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                ObservedLocation location = PENDING_LOCATIONS.take();
                RuntimePackagesStore.addAll(JarPackageScanner.findMavenPackages(location.url(), location.requiredAt()));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {
                // A malformed or inaccessible JAR must not stop future package discovery.
            }
        }
    }

    private record ObservedLocation(String url, long requiredAt) {}
}
