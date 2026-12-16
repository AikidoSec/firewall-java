package dev.aikido.agent_api.helpers;

import static dev.aikido.agent_api.helpers.net.LocalhostIP.isLocalhostIP;

import dev.aikido.agent_api.background.Endpoint;
import java.util.List;

public final class IPAccessController {
    private IPAccessController() {}

    public static boolean ipAllowedToAccessRoute(String remoteAddress, List<Endpoint> endpoints) {
        if (remoteAddress != null && isLocalhostIP(remoteAddress)) {
            return true;
        }
        if (endpoints == null || endpoints.isEmpty()) {
            return true;
        }

        boolean hasAllowlist = false;
        for (Endpoint endpoint : endpoints) {
            if (endpoint.allowedIpAddressesEmpty()) {
                continue;
            }

            hasAllowlist = true;
            if (remoteAddress != null && endpoint.isIpAllowed(remoteAddress)) {
                return true;
            }
        }

        return !hasAllowlist;
    }
}
