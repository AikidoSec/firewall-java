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
        return run(hostname, List.of(port), ipAddresses, operation);
    }

    public static Attack run(String hostname, Iterable<Integer> ports, List<String> ipAddresses, String operation) {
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
        return scanRequestInputs(hostname, ports, operation, context);
    }

    private static Attack scanRequestInputs(
            String hostname, Iterable<Integer> ports, String operation, ContextObject context) {
        StringsFromContext inputs = null;
        for (int port : ports) {
            try {
                boolean directMatchEligible = canMatchHostnameInContext(hostname, context, port);
                URL redirectOrigin = directMatchEligible ? null : getMatchableRedirectOrigin(hostname, port, context);
                if (!directMatchEligible && redirectOrigin == null) {
                    continue;
                }
                // Use the same extraction for all ports, including partial results after an overflow.
                if (inputs == null) {
                    inputs = new StringsFromContext(context);
                    inputs.reportDeepNesting(operation, context);
                }
                var match = directMatchEligible ? findHostnameInInputs(hostname, port, inputs) : null;
                if (match == null && directMatchEligible) {
                    redirectOrigin = getMatchableRedirectOrigin(hostname, port, context);
                }
                if (match == null && redirectOrigin != null) {
                    match = findHostnameInInputs(redirectOrigin.getHost(), getPortFromURL(redirectOrigin), inputs);
                }
                if (match != null) {
                    return new Attack(
                            operation,
                            Vulnerabilities.SSRF,
                            match.source(),
                            match.pathToPayload(),
                            Map.of("hostname", hostname, "port", String.valueOf(port)),
                            match.payload(),
                            getCurrentStackTrace(),
                            context.getUser());
                }
            } catch (Throwable failure) {
                logger.debug(failure);
            }
        }
        if (inputs != null && inputs.hadStackOverflow() && shouldBlock()) {
            throw new IncompleteScanException();
        }
        return null;
    }
}
