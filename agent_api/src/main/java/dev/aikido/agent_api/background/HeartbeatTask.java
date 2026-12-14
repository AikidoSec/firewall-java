package dev.aikido.agent_api.background;

import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.background.cloud.api.events.Heartbeat;
import dev.aikido.agent_api.context.User;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.storage.*;
import dev.aikido.agent_api.storage.routes.RouteEntry;
import dev.aikido.agent_api.storage.routes.RoutesStore;
import dev.aikido.agent_api.storage.statistics.Statistics;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import java.util.List;
import java.util.Optional;
import java.util.TimerTask;

public class HeartbeatTask extends TimerTask {
    private static final Logger logger = LogManager.getLogger(HeartbeatTask.class);
    private final ReportingApiHTTP api;

    public HeartbeatTask(ReportingApiHTTP api) {
        this.api = api;
    }

    @Override
    public void run() {
        // This gets executed as task (every x seconds)
        logger.debug("Sending out a heartbeat");

        // Get data :
        Statistics.StatsRecord stats = StatisticsStore.getStatsRecord();
        Hostnames.HostnameEntry[] hostnames = HostnamesStore.getHostnamesAsList();
        RouteEntry[] routes = RoutesStore.getRoutesAsList();
        List<User> users = UsersStore.getUsersAsList();
        List<RuntimePackage> packages = RuntimePackagesStore.nextBatch();
        List<JavaArtifact> javaArtifacts = JavaArtifactsStore.nextBatch();

        // Clear data :
        StatisticsStore.clear();
        HostnamesStore.clear();
        RoutesStore.clear();
        UsersStore.clear();

        // Create and send event :
        Heartbeat.HeartbeatEvent event = Heartbeat.get(stats, hostnames, routes, users, packages, javaArtifacts);
        Optional<APIResponse> res = api.report(event);
        if (res.filter(APIResponse::success).isPresent()) {
            RuntimePackagesStore.acknowledge(packages);
            JavaArtifactsStore.acknowledge(javaArtifacts);
        }
        res.ifPresent(ServiceConfigStore::updateFromAPIResponse);
    }
}
