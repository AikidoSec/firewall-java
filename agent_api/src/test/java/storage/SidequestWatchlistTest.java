package storage;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import org.junit.jupiter.api.Test;

class SidequestWatchlistTest {
    private final SidequestWatchlist watchlist = new SidequestWatchlist();

    @Test
    void delayedPollCannotOverwriteNewerSseUpdate() {
        assertTrue(watchlist.applyConfig(config(10, true)));
        assertTrue(watchlist.isSidequestIp("::ffff:192.0.2.1"));
        assertTrue(watchlist.isSidequestIp("2001:db8::1"));

        assertTrue(watchlist.applyIpChanges(json("""
                {"updatedAt": 12, "added": ["192.0.2.2"], "removed": ["2001:db8::1", "192.0.2.1"]}
                """)));
        assertFalse(watchlist.applyConfig(config(11, true)));
        assertTrue(watchlist.isSidequestIp("192.0.2.2"));
        assertFalse(watchlist.isSidequestIp("192.0.2.1"));
        assertFalse(watchlist.isSidequestIp("2001:db8::1"));

        assertTrue(watchlist.applyConfig(config(12, false)));
        assertFalse(watchlist.applyConfig(config(12, true)));
        assertFalse(watchlist.isSidequestIp("192.0.2.1"));
        assertFalse(watchlist.isSidequestIp("192.0.2.2"));
        assertEquals(new SidequestWatchlist.Settings(1_000, 32 * 1024, 8), watchlist.getSettings());
    }

    @Test
    void invalidUpdatesDoNotChangeWatchlistOrAdvanceVersion() {
        JsonObject valid = config(10, true);
        JsonObject invalid = config(11, false);
        invalid.addProperty("responseTimeoutMs", "100");
        assertTrue(watchlist.applyConfig(valid));
        assertFalse(watchlist.applyConfig(invalid));

        assertFalse(watchlist.applyIpChanges(json("""
                {"updatedAt": 11, "added": ["::ffff:192.0.2.1"], "removed": ["192.0.2.1"]}
                """)));
        assertFalse(watchlist.applyIpChanges(json("""
                {"updatedAt": 11, "added": ["192.0.2.2", "192.0.2.0/24"], "removed": ["192.0.2.1"]}
                """)));
        assertTrue(watchlist.isSidequestIp("192.0.2.1"));
        assertFalse(watchlist.isSidequestIp("192.0.2.2"));
        assertTrue(watchlist.applyConfig(config(11, false)));
    }

    private static JsonObject config(long version, boolean enabled) {
        return json("""
                {"updatedAt": %d, "enabled": %b, "sidequestIPs": ["192.0.2.1", "2001:0DB8:0:0:0:0:0:1"],
                 "responseTimeoutMs": 3000, "maxBodySizeBytes": 65536, "maxInflightRequests": 8}
                """.formatted(version, enabled));
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
