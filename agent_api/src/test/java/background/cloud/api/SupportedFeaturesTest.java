package background.cloud.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.api.events.Heartbeat;
import dev.aikido.agent_api.background.cloud.api.events.Started;
import dev.aikido.agent_api.storage.Hostnames;
import dev.aikido.agent_api.storage.routes.RouteEntry;
import java.util.List;
import org.junit.jupiter.api.Test;

class SupportedFeaturesTest {
    @Test
    void reportsCapabilitiesOnlyAtTheTopLevelOfTheStartedEvent() {
        Gson gson = new Gson();
        JsonObject started = gson.toJsonTree(Started.get()).getAsJsonObject();
        JsonObject heartbeat = gson.toJsonTree(Heartbeat.get(
                        null, new Hostnames.HostnameEntry[0], new RouteEntry[0], List.of(), List.of(), List.of()))
                .getAsJsonObject();

        assertEquals("started", started.get("type").getAsString());
        assertEquals(
                JsonParser.parseString(
                        "[\"sidequest\",\"request_count_exclusions\",\"rate_limit_user_exclusions\",\"packages\"]"),
                started.get("supportedFeatures"));
        assertFalse(started.getAsJsonObject("agent").has("supportedFeatures"));
        assertFalse(heartbeat.has("supportedFeatures"));
        assertFalse(heartbeat.getAsJsonObject("agent").has("supportedFeatures"));
    }
}
