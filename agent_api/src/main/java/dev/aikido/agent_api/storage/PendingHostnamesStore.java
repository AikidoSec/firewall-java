package dev.aikido.agent_api.storage;

import java.util.*;

/**
 * Thread-local bridge between URLCollector and DNSRecordCollector.
 * URLCollector records hostname+port here; DNSRecordCollector reads and removes the entry
 * so each (hostname, port) pair is processed exactly once per DNS lookup.
 */
public final class PendingHostnamesStore {
    private PendingHostnamesStore() {}

    private static final ThreadLocal<Map<String, Set<Integer>>> store = ThreadLocal.withInitial(LinkedHashMap::new);

    public static void add(String hostname, int port) {
        Map<String, Set<Integer>> map = store.get();
        if (!map.containsKey(hostname)) {
            map.put(hostname, new LinkedHashSet<>());
        }
        map.get(hostname).add(port);
    }

    public static Set<Integer> getAndRemove(String hostname) {
        Set<Integer> ports = store.get().remove(hostname);
        if (ports == null) {
            return Collections.emptySet();
        }
        return ports;
    }

    public static Set<Integer> getPorts(String hostname) {
        Set<Integer> ports = store.get().get(hostname);
        if (ports == null) {
            return Collections.emptySet();
        }
        return Collections.unmodifiableSet(ports);
    }

    public static void clear() {
        // Replace rather than empty the map, so that a request starting on this thread also changes currentScope.
        // Javalin starts requests here without opening a scope.
        store.remove();
    }

    /**
     * Opaque identity of the current thread's hostname scope. Every request start (clear) and every switch to
     * another request (openScope) replaces it, so callers can tell whether they still run in the scope they
     * captured.
     */
    public static Object currentScope() {
        return store.get();
    }

    public static Runnable openScope() {
        Map<String, Set<Integer>> previous = store.get();
        store.remove();
        return () -> store.set(previous);
    }
}
