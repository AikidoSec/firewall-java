package dev.aikido.agent_api.storage;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent_api.storage.SidequestWatchlist.IpChangeResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SidequestWatchlistTest {
    private final SidequestWatchlist watchlist = new SidequestWatchlist();

    @Test
    void delayedPollCannotOverwriteNewerSseUpdate() {
        assertTrue(watchlist.applyConfig(config(10, true)));
        assertTrue(watchlist.isSidequestIp("::ffff:192.0.2.1"));
        assertTrue(watchlist.isSidequestIp("2001:db8::1"));

        assertEquals(IpChangeResult.APPLIED, watchlist.applyIpChanges(json("""
                {"updatedAt": 12, "added": ["192.0.2.2"], "removed": ["2001:db8::1", "192.0.2.1"]}
                """)));
        assertFalse(watchlist.applyConfig(config(11, true)));
        assertTrue(watchlist.isSidequestIp("192.0.2.2"));
        assertFalse(watchlist.isSidequestIp("192.0.2.1"));
        assertFalse(watchlist.isSidequestIp("2001:db8::1"));

        assertFalse(watchlist.applyConfig(config(12, false)));
        assertFalse(watchlist.applyConfig(config(12, true)));
        assertTrue(watchlist.isSidequestIp("192.0.2.2"));
        assertTrue(watchlist.applyConfig(config(13, false)));
        assertFalse(watchlist.isSidequestIp("192.0.2.1"));
        assertFalse(watchlist.isSidequestIp("192.0.2.2"));
    }

    @Test
    void invalidUpdatesDoNotChangeWatchlistOrAdvanceVersion() {
        JsonObject valid = config(10, true);
        JsonObject invalid = config(11, false);
        invalid.addProperty("enabled", "false");
        assertTrue(watchlist.applyConfig(valid));
        assertFalse(watchlist.applyConfig(invalid));

        assertEquals(IpChangeResult.IGNORED, watchlist.applyIpChanges(json("""
                {"updatedAt": 11, "added": ["::ffff:192.0.2.1"], "removed": ["192.0.2.1"]}
                """)));
        assertEquals(IpChangeResult.IGNORED, watchlist.applyIpChanges(json("""
                {"updatedAt": 11, "added": ["192.0.2.2", "192.0.2.0/24"], "removed": ["192.0.2.1"]}
                """)));
        assertTrue(watchlist.isSidequestIp("192.0.2.1"));
        assertFalse(watchlist.isSidequestIp("192.0.2.2"));
        assertTrue(watchlist.applyConfig(config(11, false)));
    }

    @Test
    void onlyValidDeltasReportAMissingBaseline() {
        assertEquals(IpChangeResult.IGNORED, watchlist.applyIpChanges(json("""
                {"updatedAt": 2, "added": ["192.0.2.2"]}
                """)));
        JsonObject delta = json("""
                {"updatedAt": 2, "added": ["192.0.2.2"], "removed": []}
                """);
        assertEquals(IpChangeResult.MISSING_BASELINE, watchlist.applyIpChanges(delta));
        assertFalse(watchlist.isEnabled());

        assertTrue(watchlist.applyConfig(config(2, true)));
        assertEquals(IpChangeResult.IGNORED, watchlist.applyIpChanges(delta));
        assertFalse(watchlist.isSidequestIp("192.0.2.2"));
    }

    @Test
    void requiresAFullConfigAtLeastAsNewAsTheNewestDeltaSeenWithoutABaseline() {
        JsonObject firstDelta = json("""
                {"updatedAt": 2, "added": ["192.0.2.2"], "removed": []}
                """);
        JsonObject secondDelta = json("""
                {"updatedAt": 3, "added": ["192.0.2.3"], "removed": []}
                """);
        assertEquals(IpChangeResult.MISSING_BASELINE, watchlist.applyIpChanges(firstDelta));
        assertEquals(IpChangeResult.MISSING_BASELINE, watchlist.applyIpChanges(secondDelta));
        assertEquals(IpChangeResult.IGNORED, watchlist.applyIpChanges(firstDelta));

        assertFalse(watchlist.applyConfig(config(2, false)));
        assertTrue(watchlist.applyConfig(config(3, false)));
    }

    @ParameterizedTest
    @CsvSource(
            value = {
                "updatedAt | 11.5",
                "enabled | {}",
                "enabled | 1",
                "sidequestIPs | {}",
                "sidequestIPs | [null]",
                "sidequestIPs | [\"fe80::1%eth0\"]"
            },
            delimiter = '|')
    void rejectsInvalidConfigWithoutChangingTheActiveSnapshot(String field, String value) {
        assertTrue(watchlist.applyConfig(config(10, true)));
        JsonObject invalid = config(11, false);
        invalid.add(field, JsonParser.parseString(value));

        assertFalse(watchlist.applyConfig(invalid));
        assertTrue(watchlist.isSidequestIp("192.0.2.1"));
        assertTrue(watchlist.applyConfig(config(11, false)));
    }

    @Test
    void matchesNoRequestsWhenAnEnabledWatchlistIsEmpty() {
        JsonObject empty = config(10, true);
        empty.add("sidequestIPs", JsonParser.parseString("[]"));

        assertTrue(watchlist.applyConfig(empty));
        assertTrue(watchlist.isEnabled());
        assertFalse(watchlist.isSidequestIp("192.0.2.1"));
    }

    private static JsonObject config(long version, boolean enabled) {
        return json("""
                {"updatedAt": %d, "enabled": %b, "sidequestIPs": ["192.0.2.1", "2001:0DB8:0:0:0:0:0:1"]}
                """.formatted(version, enabled));
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
