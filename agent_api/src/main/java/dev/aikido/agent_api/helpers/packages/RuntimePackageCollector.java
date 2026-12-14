package dev.aikido.agent_api.helpers.packages;

import dev.aikido.agent_api.storage.JavaArtifact;
import dev.aikido.agent_api.storage.JavaArtifactsStore;
import dev.aikido.agent_api.storage.RuntimePackagesStore;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class RuntimePackageCollector {
    private static final int MAX_CACHED_LOCATIONS = 10_000;
    private static final int MAX_PENDING_LOCATIONS = 5_000;
    private static final int LAUNCH_RESOLUTION_TIMEOUT_SECONDS = 5;
    private static final BlockingQueue<ObservedLocation> PENDING_LOCATIONS =
            new ArrayBlockingQueue<>(MAX_PENDING_LOCATIONS);
    private static final Set<String> SEEN_CODE_SOURCES = ConcurrentHashMap.newKeySet();
    private static final Deque<String> CODE_SOURCE_ORDER = new ArrayDeque<>();
    private static final Set<String> OBSERVED_LOCATIONS = new LinkedHashSet<>();
    private static final CountDownLatch LAUNCH_JAR_RESOLVED = new CountDownLatch(1);
    private static Set<String> ignoredJarKeys = Set.of();
    private static volatile LaunchTarget launchTarget = new LaunchTarget(null, null);
    private static volatile String launchJarKey;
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
        if (target.mainClass() == null) {
            launchJarKey = target.jarKey();
            LAUNCH_JAR_RESOLVED.countDown();
        }
        Thread worker = new Thread(RuntimePackageCollector::processLocations, "aikido-package-scanner");
        worker.setDaemon(true);
        worker.start();
        started = true;
    }

    public static void observeClass(String className, ProtectionDomain protectionDomain) {
        if (className == null) {
            return;
        }
        try {
            String location = getCodeSourceLocation(protectionDomain);
            // A helper can be observed before the main class from the same code source.
            if (LAUNCH_JAR_RESOLVED.getCount() != 0 && launchTarget.isMainClass(className)) {
                resolveLaunchJar(location);
            }
            if (location == null || className.startsWith("dev/aikido/") || className.startsWith("dev.aikido.")) {
                return;
            }
            if (!SEEN_CODE_SOURCES.contains(location)) {
                observeLocation(location);
            }
        } catch (Throwable ignored) {
            // Package reporting must never interfere with application class loading.
        }
    }

    private static String getCodeSourceLocation(ProtectionDomain protectionDomain) {
        if (protectionDomain == null) {
            return null;
        }
        var codeSource = protectionDomain.getCodeSource();
        if (codeSource == null || codeSource.getLocation() == null) {
            return null;
        }
        return codeSource.getLocation().toString();
    }

    private static synchronized void resolveLaunchJar(String location) {
        if (LAUNCH_JAR_RESOLVED.getCount() != 0) {
            launchJarKey = JarPackageScanner.getJarLocationKey(location);
            LAUNCH_JAR_RESOLVED.countDown();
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
        try {
            // Give the launcher time to load the main class without stalling package reporting indefinitely.
            LAUNCH_JAR_RESOLVED.await(LAUNCH_RESOLUTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        }
        List<PendingArtifact> pendingArtifacts = new ArrayList<>();
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (!pendingArtifacts.isEmpty() && LAUNCH_JAR_RESOLVED.getCount() == 0) {
                    publishPendingArtifacts(pendingArtifacts);
                }
                ObservedLocation location = pendingArtifacts.isEmpty()
                        ? PENDING_LOCATIONS.take()
                        : PENDING_LOCATIONS.poll(1, TimeUnit.SECONDS);
                if (location == null) {
                    continue;
                }
                boolean launchResolved = LAUNCH_JAR_RESOLVED.getCount() == 0;
                var result = JarPackageScanner.scan(location.url(), location.requiredAt(), launchJarKey);
                RuntimePackagesStore.addAll(result.packages());
                if (result.sha1() != null) {
                    var artifact = new JavaArtifact(result.sha1(), location.requiredAt());
                    if (launchResolved) {
                        JavaArtifactsStore.add(artifact);
                    } else if (pendingArtifacts.size() < MAX_PENDING_LOCATIONS) {
                        // A heartbeat cannot retract a hash published before we know which JAR is the app.
                        pendingArtifacts.add(new PendingArtifact(location.url(), artifact));
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {
                // A malformed or inaccessible JAR must not stop future package discovery.
            }
        }
    }

    private static void publishPendingArtifacts(List<PendingArtifact> pendingArtifacts) {
        for (PendingArtifact pending : pendingArtifacts) {
            if (!JarPackageScanner.isLaunchJar(pending.url(), launchJarKey)) {
                JavaArtifactsStore.add(pending.artifact());
            }
        }
        pendingArtifacts.clear();
    }

    private record ObservedLocation(String url, long requiredAt) {}

    private record PendingArtifact(String url, JavaArtifact artifact) {}
}
