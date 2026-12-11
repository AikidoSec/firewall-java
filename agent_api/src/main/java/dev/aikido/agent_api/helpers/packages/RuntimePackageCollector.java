package dev.aikido.agent_api.helpers.packages;

import dev.aikido.agent_api.storage.JavaArtifact;
import dev.aikido.agent_api.storage.JavaArtifactsStore;
import dev.aikido.agent_api.storage.RuntimePackagesStore;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;

public final class RuntimePackageCollector {
    private static final int MAX_CACHED_LOCATIONS = 10_000;
    private static final int MAX_PENDING_LOCATIONS = 5_000;
    private static final BlockingQueue<ObservedLocation> PENDING_LOCATIONS =
            new ArrayBlockingQueue<>(MAX_PENDING_LOCATIONS);
    private static final Set<String> SEEN_CODE_SOURCES = ConcurrentHashMap.newKeySet();
    private static final Deque<String> CODE_SOURCE_ORDER = new ArrayDeque<>();
    private static final Set<String> OBSERVED_LOCATIONS = new LinkedHashSet<>();
    private static Set<String> ignoredJarKeys = Set.of();
    private static LaunchTarget launchTarget = new LaunchTarget(null, null);
    private static boolean started;

    private RuntimePackageCollector() {}

    public static synchronized void start(Collection<String> ignoredLocations) {
        start(ignoredLocations, LaunchTarget.fromSystemProperties());
    }

    public static synchronized void start(Collection<String> ignoredLocations, LaunchTarget target) {
        if (started) {
            return;
        }
        Set<String> jarKeys = new HashSet<>();
        for (String ignoredLocation : ignoredLocations) {
            String locationKey = JarPackageScanner.getJarLocationKey(ignoredLocation);
            if (locationKey != null) {
                jarKeys.add(locationKey);
            }
        }
        ignoredJarKeys = Set.copyOf(jarKeys);
        launchTarget = target;
        Thread worker = new Thread(RuntimePackageCollector::processLocations, "aikido-package-scanner");
        worker.setDaemon(true);
        worker.start();
        started = true;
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
            if (!SEEN_CODE_SOURCES.contains(location)) {
                observeLocation(location, className);
            }
        } catch (Throwable ignored) {
            // Package reporting must never interfere with application class loading.
        }
    }

    private static synchronized void observeLocation(String location, String className) {
        if (SEEN_CODE_SOURCES.contains(location)) {
            return;
        }
        String key = JarPackageScanner.getJarLocationKey(location);
        if (key != null && !ignoredJarKeys.contains(key) && !OBSERVED_LOCATIONS.contains(key)) {
            // With `-cp`, the JVM loads the main class before anything else from the app's jar,
            // so the first class we see from that jar is the main class.
            boolean mainJar = launchTarget.isMainJar(key, className);
            if (!PENDING_LOCATIONS.offer(new ObservedLocation(location, System.currentTimeMillis(), mainJar))) {
                // Leave this location eligible for retry on the next class from the same JAR.
                return;
            }
            remember(OBSERVED_LOCATIONS, key);
        }
        if (CODE_SOURCE_ORDER.size() >= MAX_CACHED_LOCATIONS) {
            SEEN_CODE_SOURCES.remove(CODE_SOURCE_ORDER.removeFirst());
        }
        CODE_SOURCE_ORDER.addLast(location);
        SEEN_CODE_SOURCES.add(location);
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
                var result = JarPackageScanner.scan(location.url(), location.requiredAt(), location.mainJar());
                RuntimePackagesStore.addAll(result.packages());
                if (result.sha1() != null) {
                    JavaArtifactsStore.add(new JavaArtifact(result.sha1(), location.requiredAt()));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {
                // A malformed or inaccessible JAR must not stop future package discovery.
            }
        }
    }

    private record ObservedLocation(String url, long requiredAt, boolean mainJar) {}
}
