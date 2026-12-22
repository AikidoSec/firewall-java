package dev.aikido.agent_api.storage;

import java.util.LinkedHashMap;
import java.util.Map;

public class Hostnames {
    public static final int UNKNOWN_PORT = -1;

    private final Map<String, HostnameEntry> map;

    public Hostnames(int maxEntries) {
        this.map = new LinkedHashMap<>(maxEntries, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, HostnameEntry> eldest) {
                return size() > maxEntries;
            }
        };
    }

    public void add(String hostname, int port) {
        if (hostname == null) return;
        String normalizedHostname = hostname.toLowerCase();
        String key = getKey(normalizedHostname, port);
        if (!map.containsKey(key)) {
            map.put(key, new HostnameEntry(normalizedHostname, port));
        }
        map.get(key).incrementHits();
    }

    public HostnameEntry[] asArray() {
        return map.values().toArray(new HostnameEntry[0]);
    }

    public void clear() {
        map.clear();
    }

    private String getKey(String hostname, int port) {
        return hostname + ":" + port;
    }

    public static class HostnameEntry {
        private final String hostname;
        private final Integer port;
        private int hits;

        public HostnameEntry(String hostname, int port) {
            this.hostname = hostname;
            this.port = port == UNKNOWN_PORT ? null : port;
            this.hits = 0;
        }

        public void incrementHits() {
            hits++;
        }

        public String getHostname() {
            return hostname;
        }

        public int getPort() {
            // Preserve the original accessor behavior while Gson omits the null field.
            return port == null ? 0 : port;
        }

        public int getHits() {
            return hits;
        }
    }
}
