package dev.aikido.agent_api.storage;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.aikido.agent_api.helpers.net.IPValidator;
import inet.ipaddr.IPAddress;
import inet.ipaddr.IPAddressString;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public final class SidequestWatchlist {
    private static final SidequestWatchlist INSTANCE = new SidequestWatchlist();
    private static final int MAX_RESPONSE_TIMEOUT_MS = 1_000;
    private static final int MAX_BODY_SIZE_BYTES = 32 * 1024;

    public record Settings(int responseTimeoutMs, int maxBodySizeBytes, long maxInflightRequests) {}

    public enum IpChangeResult {
        APPLIED,
        IGNORED,
        MISSING_BASELINE
    }

    private record Snapshot(long updatedAt, boolean fullConfig, boolean enabled, Set<String> ips, Settings settings) {}

    private volatile Snapshot snapshot = new Snapshot(0, true, false, Set.of(), new Settings(0, 0, 0));
    private volatile long missingBaselineVersion;

    SidequestWatchlist() {}

    public static SidequestWatchlist getInstance() {
        return INSTANCE;
    }

    public boolean isSidequestIp(String ip) {
        return settingsForIp(ip) != null;
    }

    public boolean isEnabled() {
        return snapshot.enabled();
    }

    public boolean needsBaselineRefresh() {
        return missingBaselineVersion != 0;
    }

    public Settings settingsForIp(String ip) {
        Snapshot current = snapshot;
        if (!current.enabled() || current.ips().isEmpty()) {
            return null;
        }
        String normalized = normalizeIp(ip);
        return normalized != null && current.ips().contains(normalized) ? current.settings() : null;
    }

    public Settings getSettings() {
        return snapshot.settings();
    }

    public synchronized boolean applyConfig(JsonObject config) {
        long updatedAt = positiveInteger(config.get("updatedAt"));
        long responseTimeout = positiveInteger(config.get("responseTimeoutMs"));
        long maxBodySize = positiveInteger(config.get("maxBodySizeBytes"));
        long maxInflight = positiveInteger(config.get("maxInflightRequests"));
        JsonElement enabled = config.get("enabled");
        if (updatedAt < missingBaselineVersion
                || updatedAt < snapshot.updatedAt()
                || (updatedAt == snapshot.updatedAt() && snapshot.fullConfig())
                || responseTimeout == 0
                || maxBodySize == 0
                || maxInflight == 0
                || enabled == null
                || !enabled.isJsonPrimitive()
                || !enabled.getAsJsonPrimitive().isBoolean()) {
            return false;
        }

        Set<String> ips = parseIps(config.get("sidequestIPs"));
        if (ips == null) {
            return false;
        }
        Settings settings = new Settings(
                (int) Math.min(responseTimeout, MAX_RESPONSE_TIMEOUT_MS),
                (int) Math.min(maxBodySize, MAX_BODY_SIZE_BYTES),
                maxInflight);
        // A full config at the same version as a delta can repair missed updates.
        snapshot = new Snapshot(updatedAt, true, enabled.getAsBoolean(), Set.copyOf(ips), settings);
        missingBaselineVersion = 0;
        return true;
    }

    public synchronized IpChangeResult applyIpChanges(JsonObject event) {
        Snapshot current = snapshot;
        long updatedAt = positiveInteger(event.get("updatedAt"));
        if (updatedAt <= Math.max(current.updatedAt(), missingBaselineVersion)) {
            return IpChangeResult.IGNORED;
        }

        Set<String> added = parseIps(event.get("added"));
        Set<String> removed = parseIps(event.get("removed"));
        if (added == null || removed == null || !Collections.disjoint(added, removed)) {
            return IpChangeResult.IGNORED;
        }
        if (current.updatedAt() == 0) {
            // A full config must cover the deltas we could not apply without a baseline.
            missingBaselineVersion = updatedAt;
            return IpChangeResult.MISSING_BASELINE;
        }

        Set<String> ips = new HashSet<>(current.ips());
        ips.removeAll(removed);
        ips.addAll(added);
        snapshot = new Snapshot(updatedAt, false, current.enabled(), Set.copyOf(ips), current.settings());
        return IpChangeResult.APPLIED;
    }

    private static long positiveInteger(JsonElement value) {
        if (value == null
                || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isNumber()) {
            return 0;
        }
        try {
            return Math.max(0, value.getAsBigDecimal().longValueExact());
        } catch (ArithmeticException | NumberFormatException e) {
            return 0;
        }
    }

    private static Set<String> parseIps(JsonElement list) {
        if (list == null || !list.isJsonArray()) {
            return null;
        }
        Set<String> ips = new HashSet<>();
        for (JsonElement item : list.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                return null;
            }
            String ip = normalizeIp(item.getAsString());
            if (ip == null) {
                return null;
            }
            ips.add(ip);
        }
        return ips;
    }

    private static String normalizeIp(String ip) {
        if (!IPValidator.isIP(ip) || ip.indexOf('%') >= 0) {
            return null;
        }
        IPAddress address = new IPAddressString(ip).getAddress();
        if (address.isIPv6() && address.toIPv6().isIPv4Mapped()) {
            return address.toIPv6().getEmbeddedIPv4Address().toCanonicalString();
        }
        return address.toCanonicalString();
    }
}
