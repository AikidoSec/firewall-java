package dev.aikido.agent_api.background.cloud.api.events;

import static dev.aikido.agent_api.background.cloud.GetManagerInfo.getManagerInfo;
import static dev.aikido.agent_api.helpers.UnixTimeMS.getUnixTimeMS;

import dev.aikido.agent_api.background.cloud.GetManagerInfo;
import java.util.List;

public final class Started {
    private static final List<String> SUPPORTED_FEATURES =
            List.of("sidequest", "request_count_exclusions", "rate_limit_user_exclusions");

    private Started() {}

    public record StartedEvent(String type, GetManagerInfo.ManagerInfo agent, long time, List<String> supportedFeatures)
            implements APIEvent {
        public StartedEvent(String type, GetManagerInfo.ManagerInfo agent, long time) {
            this(type, agent, time, SUPPORTED_FEATURES);
        }
    }

    public static StartedEvent get() {
        return new StartedEvent("started", getManagerInfo(), getUnixTimeMS());
    }
}
