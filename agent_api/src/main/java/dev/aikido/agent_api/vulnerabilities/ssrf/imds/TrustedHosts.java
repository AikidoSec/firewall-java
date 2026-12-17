package dev.aikido.agent_api.vulnerabilities.ssrf.imds;

import java.util.Locale;
import java.util.Set;

public final class TrustedHosts {
    private TrustedHosts() {}

    private static final Set<String> TRUSTED_HOSTS = Set.of("metadata.google.internal", "metadata.goog");

    /** Checks if this hostname is trusted */
    public static boolean isTrustedHostname(String hostname) {
        return hostname != null && TRUSTED_HOSTS.contains(normalizeHostname(hostname));
    }

    private static String normalizeHostname(String hostname) {
        String lower = hostname.toLowerCase(Locale.ROOT);
        return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }
}
