package dev.aikido.agent_api.storage;

import static dev.aikido.agent_api.helpers.IPListBuilder.createIPList;
import static dev.aikido.agent_api.vulnerabilities.ssrf.IsPrivateIP.isPrivateIp;

import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApi;
import dev.aikido.agent_api.helpers.net.IPList;
import dev.aikido.agent_api.storage.service_configuration.ParsedFirewallLists;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import dev.aikido.agent_api.vulnerabilities.outbound_blocking.OutboundDomains;
import java.util.*;

/**
 * This class holds all config objects from Aikido's servers, i.e. endpoints, blocked IPs, bypassed users, ...
 * It is essential for e.g. rate limiting
 */
public class ServiceConfiguration {
    private static final long defaultHeartbeatIntervalInMS = 10 * 60 * 1000L; // 10 minutes
    private final ParsedFirewallLists firewallLists = new ParsedFirewallLists();
    private boolean blockingEnabled;
    private boolean receivedAnyStats;
    private volatile long heartbeatIntervalInMS = defaultHeartbeatIntervalInMS;
    private boolean middlewareInstalled;
    private IPList bypassedIPs = new IPList();
    private HashSet<String> blockedUserIDs = new HashSet<>();
    private HashSet<String> excludedUserIdsFromRateLimiting = new HashSet<>();
    private Set<String> requestCountExclusionsExact = Set.of();
    private List<String> requestCountExclusionsSuffix = List.of();
    private HashSet<String> enabledFeatures = new HashSet<>();
    private List<Endpoint> endpoints = new ArrayList<>();
    private OutboundDomains outboundDomains = new OutboundDomains();

    public ServiceConfiguration() {
        this.receivedAnyStats = true; // true by default, waiting for the startup event
        this.middlewareInstalled = false; // false by default, since it has to be set to true by middleware
    }

    public void updateConfig(APIResponse apiResponse) {
        if (apiResponse == null || !apiResponse.success()) {
            return;
        }
        this.blockingEnabled = apiResponse.block();
        if (apiResponse.heartbeatIntervalInMS() >= 60_000) {
            this.heartbeatIntervalInMS = apiResponse.heartbeatIntervalInMS();
        }
        if (apiResponse.allowedIPAddresses() != null) {
            this.bypassedIPs = createIPList(apiResponse.allowedIPAddresses());
        }
        if (apiResponse.blockedUserIds() != null) {
            this.blockedUserIDs = new HashSet<>(apiResponse.blockedUserIds());
        }
        if (apiResponse.excludedUserIdsFromRateLimiting() != null) {
            this.excludedUserIdsFromRateLimiting = new HashSet<>(apiResponse.excludedUserIdsFromRateLimiting());
        }
        APIResponse.RequestCountExclusions exclusions = apiResponse.requestCountExclusions();
        this.requestCountExclusionsExact =
                exclusions == null || exclusions.exact() == null ? Set.of() : new HashSet<>(exclusions.exact());
        this.requestCountExclusionsSuffix = exclusions == null || exclusions.suffix() == null
                ? List.of()
                : exclusions.suffix().stream()
                        .filter(suffix -> suffix != null && !suffix.isEmpty())
                        .toList();
        if (apiResponse.enabledFeatures() != null) {
            this.enabledFeatures = new HashSet<>(apiResponse.enabledFeatures());
        }
        if (apiResponse.endpoints() != null) {
            this.endpoints = apiResponse.endpoints();
        }
        this.outboundDomains.update(apiResponse.domains(), apiResponse.blockNewOutgoingRequests());
        this.receivedAnyStats = apiResponse.receivedAnyStats();
    }

    public boolean isBlockingEnabled() {
        return blockingEnabled;
    }

    public boolean isRealtimeUpdatesEnabled() {
        return enabledFeatures.contains("realtime_updates");
    }

    public void setBlocking(boolean block) {
        this.blockingEnabled = block;
    }

    public boolean hasReceivedAnyStats() {
        return receivedAnyStats;
    }

    public long getHeartbeatIntervalInMS() {
        return heartbeatIntervalInMS;
    }

    public boolean isMiddlewareInstalled() {
        return middlewareInstalled;
    }

    public void setMiddlewareInstalled(boolean middlewareInstalled) {
        this.middlewareInstalled = middlewareInstalled;
    }

    public List<Endpoint> getEndpoints() {
        return endpoints;
    }

    public boolean isUserBlocked(String userId) {
        return this.blockedUserIDs.contains(userId);
    }

    public boolean isUserExcludedFromRateLimiting(String userId) {
        return this.excludedUserIdsFromRateLimiting.contains(userId);
    }

    public boolean isExcludedFromRequestCount(String route) {
        if (route == null || route.isEmpty()) {
            return false;
        }
        if (requestCountExclusionsExact.contains(route)) {
            return true;
        }
        for (String suffix : requestCountExclusionsSuffix) {
            if (route.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    public boolean isIpBypassed(String ip) {
        return this.bypassedIPs.matches(ip);
    }

    /**
     * Check if the IP is blocked (e.g. Geo IP Restrictions)
     */
    public BlockedResult isIpBlocked(String ip) {
        // Check for allowed ip addresses (i.e. only one country is allowed to visit the site)
        // Always allow access from private IP addresses (those include local IP addresses)
        if (!isPrivateIp(ip) && !firewallLists.matchesAllowedIps(ip)) {
            return new BlockedResult(true, "not allowed");
        }

        // Check for monitored IP addresses
        List<ParsedFirewallLists.Match> monitoredIpMatches = firewallLists.matchMonitoredIps(ip);
        for (ParsedFirewallLists.Match monitoredMatch : monitoredIpMatches) {
            StatisticsStore.incrementIpHits(monitoredMatch.key());
        }

        // Check for blocked IP addresses
        List<ParsedFirewallLists.Match> blockedIpMatches = firewallLists.matchBlockedIps(ip);
        for (ParsedFirewallLists.Match blockedMatch : blockedIpMatches) {
            StatisticsStore.incrementIpHits(blockedMatch.key());
        }
        if (!blockedIpMatches.isEmpty()) {
            String description = blockedIpMatches.get(0).description();
            return new BlockedResult(true, description);
        }

        return new BlockedResult(false, null);
    }

    public void updateBlockedLists(ReportingApi.APIListsResponse res) {
        this.firewallLists.update(res);
    }

    /**
     * Check if a given User-Agent is blocked or not :
     */
    public boolean isBlockedUserAgent(String userAgent) {
        ParsedFirewallLists.UABlockedResult result = this.firewallLists.matchBlockedUserAgents(userAgent);
        for (String matchedKey : result.matchedKeys()) {
            StatisticsStore.incrementUAHits(matchedKey);
        }
        return result.block();
    }

    public record BlockedResult(boolean blocked, String description) {}

    public boolean shouldBlockOutgoingRequest(String hostname) {
        return this.outboundDomains.shouldBlockOutgoingRequest(hostname);
    }
}
