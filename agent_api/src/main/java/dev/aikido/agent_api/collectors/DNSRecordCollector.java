package dev.aikido.agent_api.collectors;

import static dev.aikido.agent_api.helpers.ShouldBlockHelper.shouldBlock;
import static dev.aikido.agent_api.storage.AttackQueue.attackDetected;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.helpers.net.IPValidator;
import dev.aikido.agent_api.storage.HostnamesStore;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.OperationKind;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import dev.aikido.agent_api.vulnerabilities.Attack;
import dev.aikido.agent_api.vulnerabilities.IncompleteScanException;
import dev.aikido.agent_api.vulnerabilities.outbound_blocking.BlockedOutboundException;
import dev.aikido.agent_api.vulnerabilities.ssrf.SSRFDetector;
import dev.aikido.agent_api.vulnerabilities.ssrf.SSRFException;
import dev.aikido.agent_api.vulnerabilities.ssrf.StoredSSRFDetector;
import dev.aikido.agent_api.vulnerabilities.ssrf.StoredSSRFException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class DNSRecordCollector {
    private DNSRecordCollector() {}

    private static final Logger logger = LogManager.getLogger(DNSRecordCollector.class);
    private static final String OPERATION_NAME = "java.net.InetAddress.getAllByName";

    public static void report(String hostname, InetAddress[] inetAddresses) {
        try {
            logger.trace("DNSRecordCollector called with %s & inet addresses: %s", hostname, List.of(inetAddresses));

            // store stats
            StatisticsStore.registerCall("java.net.InetAddress.getAllByName", OperationKind.OUTGOING_HTTP_OP);

            // Consume pending ports recorded by URLCollector for this hostname.
            // Removing them here ensures each (hostname, port) pair is counted exactly once.
            Set<Integer> ports = PendingHostnamesStore.getAndRemove(hostname);
            if (!ports.isEmpty()) {
                for (int port : ports) {
                    HostnamesStore.incrementHits(hostname, port);
                }
            } else if (!IPValidator.isIP(hostname)) {
                // Skip literal IPs with no pending port: usually inbound IP parsing rather than an outbound request,
                // and we can't tell them apart here. A real outbound one still hits the SSRF checks below.
                HostnamesStore.incrementHits(hostname, 0);
            }

            // Checked here, not at the HTTP client, since not all clients are instrumented and port/context isn't
            // always available.
            if (!IPValidator.isIP(hostname) && ServiceConfigStore.shouldBlockOutgoingRequest(hostname)) {
                logger.debug("Blocking DNS lookup for domain: %s", hostname);
                throw BlockedOutboundException.get();
            }

            // Convert inetAddresses array to a List of IP strings :
            List<String> ipAddresses = new ArrayList<>();
            for (InetAddress inetAddress : inetAddresses) {
                ipAddresses.add(inetAddress.getHostAddress());
            }

            IncompleteScanException incompleteScan = null;
            Attack attack = null;
            if (!ports.isEmpty()) {
                try {
                    attack = SSRFDetector.run(hostname, ports, ipAddresses, OPERATION_NAME);
                } catch (IncompleteScanException failure) {
                    // The stored SSRF check can still produce a concrete detection.
                    incompleteScan = failure;
                }
            }
            if (attack != null) {
                attackDetected(attack, Context.get());

                if (shouldBlock()) {
                    logger.debug("Blocking SSRF attack...");
                    throw SSRFException.get();
                }

                // We don't want to test for a stored SSRF attack.
                return;
            }

            // We don't need the context object to check for stored ssrf, but we do want to run this after our other
            // SSRF checks, making sure if it's a normal ssrf attack it gets reported like that.
            Attack storedSsrfAttack = new StoredSSRFDetector().run(hostname, ipAddresses, OPERATION_NAME);
            if (storedSsrfAttack != null) {
                attackDetected(storedSsrfAttack, Context.get());

                if (shouldBlock()) {
                    logger.debug("Blocking stored SSRF attack...");
                    throw StoredSSRFException.get();
                }
            }
            if (incompleteScan != null) {
                logger.warn("Blocked %s because request input extraction ran out of stack space", OPERATION_NAME);
                throw incompleteScan;
            }
        } catch (BlockedOutboundException | SSRFException | StoredSSRFException | IncompleteScanException e) {
            throw e;
        } catch (Throwable e) {
            logger.trace(e);
        }
    }
}
