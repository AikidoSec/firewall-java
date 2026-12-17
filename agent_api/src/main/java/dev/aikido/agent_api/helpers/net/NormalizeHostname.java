package dev.aikido.agent_api.helpers.net;

import java.util.Locale;

public final class NormalizeHostname {
    private NormalizeHostname() {}

    /** Lowercases a hostname and strips one trailing DNS root dot for comparison. */
    public static String normalize(String hostname) {
        if (hostname == null || hostname.isEmpty()) {
            return hostname;
        }
        String lower = hostname.toLowerCase(Locale.ROOT);
        return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }
}
