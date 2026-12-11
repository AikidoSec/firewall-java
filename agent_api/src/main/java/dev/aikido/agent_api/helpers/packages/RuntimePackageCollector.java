package dev.aikido.agent_api.helpers.packages;

import dev.aikido.agent_api.storage.RuntimePackagesStore;

import java.security.ProtectionDomain;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

public final class RuntimePackageCollector {
    private static final BlockingQueue<ObservedLocation> PENDING_LOCATIONS = new LinkedBlockingQueue<>();
    private static final Set<String> SEEN_CODE_SOURCES = ConcurrentHashMap.newKeySet();
    private static final Set<String> OBSERVED_LOCATIONS = ConcurrentHashMap.newKeySet();

    private RuntimePackageCollector() {}

    public static void start(Collection<String> ignoredLocations) {
        // Zen's own jars bundle its dependencies; marking them as observed keeps them out of the report.
        for (String ignoredLocation : ignoredLocations) {
            String locationKey = JarPackageScanner.getJarLocationKey(ignoredLocation);
            if (locationKey != null) {
                OBSERVED_LOCATIONS.add(locationKey);
            }
        }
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
            String location = protectionDomain.getCodeSource().getLocation().toString();
            // Most classes come from a code source we've already handled, keep that path cheap.
            if (!SEEN_CODE_SOURCES.add(location)) {
                return;
            }
            String locationKey = JarPackageScanner.getJarLocationKey(location);
            if (locationKey != null && OBSERVED_LOCATIONS.add(locationKey)) {
                PENDING_LOCATIONS.add(new ObservedLocation(location, System.currentTimeMillis()));
            }
        } catch (Throwable ignored) {
            // Package reporting must never interfere with application class loading.
        }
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
