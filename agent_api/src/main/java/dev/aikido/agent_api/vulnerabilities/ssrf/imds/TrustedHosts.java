package dev.aikido.agent_api.vulnerabilities.ssrf.imds;

import java.util.Arrays;
import java.util.Locale;

public final class TrustedHosts {
    private TrustedHosts() {}

    private static final String[] trustedHosts = new String[] {"metadata.google.internal", "metadata.goog"};

    /** Checks if this hostname is trusted */
    public static boolean isTrustedHostname(String hostname) {
        return Arrays.asList(trustedHosts).contains(normalizeHostname(hostname));
    }

    private static String normalizeHostname(String hostname) {
        if (hostname == null) {
            return null;
        }
        String lower = hostname.toLowerCase(Locale.ROOT);
        return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }
}
