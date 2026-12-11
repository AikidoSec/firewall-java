package dev.aikido.agent_api.background.cloud.api.events;

import static dev.aikido.agent_api.background.cloud.GetManagerInfo.getManagerInfo;
import static dev.aikido.agent_api.helpers.UnixTimeMS.getUnixTimeMS;

import dev.aikido.agent_api.background.cloud.GetManagerInfo;
import dev.aikido.agent_api.context.User;
import dev.aikido.agent_api.storage.Hostnames;
import dev.aikido.agent_api.storage.JavaArtifact;
import dev.aikido.agent_api.storage.RuntimePackage;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.routes.RouteEntry;
import dev.aikido.agent_api.storage.statistics.Statistics;
import java.util.List;

public final class Heartbeat {
    private Heartbeat() {}

    public record HeartbeatEvent(
            String type,
            GetManagerInfo.ManagerInfo agent,
            long time,
            Statistics.StatsRecord stats,
            Hostnames.HostnameEntry[] hostnames,
            RouteEntry[] routes,
            List<User> users,
            List<RuntimePackage> packages,
            List<JavaArtifact> javaArtifacts,
            boolean middlewareInstalled)
            implements APIEvent {}

    public static HeartbeatEvent get(
            Statistics.StatsRecord stats,
            Hostnames.HostnameEntry[] hostnames,
            RouteEntry[] routes,
            List<User> users,
            List<RuntimePackage> packages,
            List<JavaArtifact> javaArtifacts) {
        long time = getUnixTimeMS(); // Get current time
        GetManagerInfo.ManagerInfo agent = getManagerInfo();
        boolean middlewareInstalled = ServiceConfigStore.getConfig().isMiddlewareInstalled();
        return new HeartbeatEvent(
                "heartbeat",
                agent,
                time,
                stats,
                hostnames,
                routes,
                users,
                packages,
                javaArtifacts,
                middlewareInstalled);
    }
}
