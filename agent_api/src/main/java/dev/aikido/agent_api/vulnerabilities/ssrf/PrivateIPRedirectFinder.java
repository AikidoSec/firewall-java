package dev.aikido.agent_api.vulnerabilities.ssrf;

import static dev.aikido.agent_api.helpers.url.PortParser.getPortFromURL;
import static dev.aikido.agent_api.vulnerabilities.ssrf.FindHostnameInContext.canMatchHostnameInContext;
import static dev.aikido.agent_api.vulnerabilities.ssrf.RedirectOriginFinder.getRedirectOrigin;

import dev.aikido.agent_api.context.ContextObject;
import java.net.URL;

public final class PrivateIPRedirectFinder {
    private PrivateIPRedirectFinder() {}

    static URL getMatchableRedirectOrigin(String hostname, int port, ContextObject context) {
        URL redirectOrigin = getRedirectOrigin(hostname, port);
        if (redirectOrigin == null) {
            return null;
        }
        return canMatchHostnameInContext(redirectOrigin.getHost(), context, getPortFromURL(redirectOrigin))
                ? redirectOrigin
                : null;
    }
}
