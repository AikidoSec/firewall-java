package background.cloud.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.GetManagerInfo;
import dev.aikido.agent_api.background.cloud.api.events.Heartbeat;
import dev.aikido.agent_api.context.User;
import dev.aikido.agent_api.storage.Hostnames;
import dev.aikido.agent_api.storage.JavaArtifact;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.routes.RouteEntry;
import dev.aikido.agent_api.storage.statistics.Statistics;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

public class HeartbeatEventTest {

    private GetManagerInfo.ManagerInfo managerInfo;
    private MockedStatic<GetManagerInfo> mockedGetManagerInfo;

    @BeforeEach
    public void setUp() {
        managerInfo = new GetManagerInfo.ManagerInfo(
                false, // dryMode
                "localhost", // hostname
                "1.0.0", // version
                "firewall-java", // library
                "127.0.0.1", // ipAddress
                Collections.emptyMap(), // packages
                "serverless", // serverless
                Collections.emptyList(), // stack
                new GetManagerInfo.OS("Linux", "5.4.0"), // os
                false, // preventedPrototypePollution
                "development", // nodeEnv
                new GetManagerInfo.Platform("Java", "11") // platform
                );

        mockedGetManagerInfo = mockStatic(GetManagerInfo.class);
    }

    @Test
    public void testGetHeartbeatEvent() {
        // Arrange
        Statistics.StatsRecord stats = new Statistics.StatsRecord(0, 1, null, null, null, null);
        var hostnames = new Hostnames(5000);
        hostnames.add("aikido.dev", 8080);
        hostnames.add("aikido.dev", Hostnames.UNKNOWN_PORT);
        hostnames.add("aikido.dev", 0);
        RouteEntry[] routes = new RouteEntry[0]; // Replace with actual RouteEntry array if needed
        List<User> users = Collections.emptyList(); // Replace with actual User list if needed
        List<JavaArtifact> artifacts = List.of(new JavaArtifact("0123456789012345678901234567890123456789", 123L));

        mockedGetManagerInfo.when(GetManagerInfo::getManagerInfo).thenReturn(managerInfo);
        ServiceConfigStore.setMiddlewareInstalled(false);

        // Act
        Heartbeat.HeartbeatEvent event =
                Heartbeat.get(stats, hostnames.asArray(), routes, users, Collections.emptyList(), artifacts);

        // Assert
        assertEquals("heartbeat", event.type());
        assertEquals(managerInfo, event.agent());
        assertEquals(stats, event.stats());
        assertArrayEquals(hostnames.asArray(), event.hostnames());
        assertEquals(routes, event.routes());
        assertEquals(users, event.users());
        assertEquals(artifacts, event.javaArtifacts());
        assertFalse(event.middlewareInstalled());

        var reportedHostnames = JsonParser.parseString(new Gson().toJson(event))
                .getAsJsonObject()
                .getAsJsonArray("hostnames");
        assertEquals(3, reportedHostnames.size());
        assertEquals(
                8080, reportedHostnames.get(0).getAsJsonObject().get("port").getAsInt());
        var unknownPort = reportedHostnames.get(1).getAsJsonObject();
        assertEquals("aikido.dev", unknownPort.get("hostname").getAsString());
        assertEquals(1, unknownPort.get("hits").getAsInt());
        assertFalse(unknownPort.has("port"));
        assertEquals(0, reportedHostnames.get(2).getAsJsonObject().get("port").getAsInt());

        // Test middleware installed as well :
        ServiceConfigStore.setMiddlewareInstalled(true);
        Heartbeat.HeartbeatEvent event2 =
                Heartbeat.get(stats, hostnames.asArray(), routes, users, Collections.emptyList(), artifacts);
        assertTrue(event2.middlewareInstalled());
    }
}
