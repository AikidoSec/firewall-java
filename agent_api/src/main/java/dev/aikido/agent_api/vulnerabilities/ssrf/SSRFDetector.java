package dev.aikido.agent_api.vulnerabilities.ssrf;

import static dev.aikido.agent_api.helpers.ShouldBlockHelper.shouldBlock;
import static dev.aikido.agent_api.helpers.StackTrace.getCurrentStackTrace;
import static dev.aikido.agent_api.helpers.url.PortParser.getPortFromURL;
import static dev.aikido.agent_api.vulnerabilities.SkipVulnerabilityScanDecider.shouldSkipVulnerabilityScan;
import static dev.aikido.agent_api.vulnerabilities.ssrf.FindHostnameInContext.canMatchHostnameInContext;
import static dev.aikido.agent_api.vulnerabilities.ssrf.FindHostnameInContext.findHostnameInInputs;
import static dev.aikido.agent_api.vulnerabilities.ssrf.IsPrivateIP.containsPrivateIP;
import static dev.aikido.agent_api.vulnerabilities.ssrf.PrivateIPRedirectFinder.getMatchableRedirectOrigin;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.vulnerabilities.Attack;
import dev.aikido.agent_api.vulnerabilities.IncompleteScanException;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import dev.aikido.agent_api.vulnerabilities.Vulnerabilities;
import java.net.URL;
import java.util.List;
import java.util.Map;

public final class SSRFDetector {
    private static final Logger logger = LogManager.getLogger(SSRFDetector.class);

    public static Attack run(String hostname, int port, List<String> ipAddresses, String operation) {
        if (hostname == null || hostname.isEmpty()) {
            return null;
        }

        if (!containsPrivateIP(ipAddresses)) {
            // No real danger, returning.
            return null;
        }

        ContextObject context = Context.get();
        if (shouldSkipVulnerabilityScan(context)) {
            return null;
        }
        FindHostnameInContext.Res attackFindings = scanRequestInputs(hostname, port, operation, context);
        if (attackFindings != null) {
            return new Attack(
                    operation,
                    Vulnerabilities.SSRF,
                    attackFindings.source(),
                    attackFindings.pathToPayload(),
                    /*metadata*/ Map.of("hostname", hostname, "port", String.valueOf(port)),
                    attackFindings.payload(),
                    getCurrentStackTrace(),
                    context.getUser());
        }

        return null;
    }

    private static FindHostnameInContext.Res scanRequestInputs(
            String hostname, int port, String operation, ContextObject context) {
        boolean incomplete;
        try {
            boolean directMatchEligible = canMatchHostnameInContext(hostname, context, port);
            URL redirectOrigin = directMatchEligible ? null : getMatchableRedirectOrigin(hostname, port, context);
            if (!directMatchEligible && redirectOrigin == null) {
                return null;
            }
            StringsFromContext inputs = new StringsFromContext(context);
            if (directMatchEligible) {
                var match = findHostnameInInputs(hostname, port, inputs);
                if (match != null) {
                    return match;
                }
                redirectOrigin = getMatchableRedirectOrigin(hostname, port, context);
            }
            if (redirectOrigin != null) {
                var match = findHostnameInInputs(redirectOrigin.getHost(), getPortFromURL(redirectOrigin), inputs);
                if (match != null) {
                    return match;
                }
            }
            incomplete = inputs.isIncomplete();
        } catch (Throwable failure) {
            logger.debug(failure);
            incomplete = true;
        }
        if (incomplete) {
            logger.warn("SSRF scan could not complete for %s", operation);
            if (shouldBlock()) {
                throw new IncompleteScanException();
            }
        }
        return null;
    }
}
