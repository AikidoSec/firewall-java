package dev.aikido.agent.wrappers.sidequest;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

public abstract class SidequestFormTestSupport {
    protected static final String FORM = "challenge=a%2Bb+z&extra=ignored";
    protected static final String CONTENT_TYPE = "application/x-www-form-urlencoded";
    private static final AtomicLong CONFIG_VERSION = new AtomicLong(System.currentTimeMillis());
    private final AtomicInteger submissions = new AtomicInteger();
    private final long configVersion = CONFIG_VERSION.getAndAdd(2);

    @BeforeEach
    void configureSidequest() {
        applyConfig(configVersion, true);
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return JsonParser.parseString("""
                        {"kind":"form","continuationId":"test","bodyFields":["challenge"]}
                        """).getAsJsonObject();
            }

            @Override
            public JsonObject submitSidequestForm(Object payload, long deadline) {
                submissions.incrementAndGet();
                return null;
            }
        });
    }

    @AfterEach
    void resetSidequest() {
        Sidequest.useApi(null);
        applyConfig(configVersion + 1, false);
        Context.reset();
    }

    protected int submissionCount() {
        return submissions.get();
    }

    private static void applyConfig(long version, boolean enabled) {
        SidequestWatchlist.getInstance()
                .applyConfig(
                        JsonParser.parseString("""
                {"enabled":%s,"updatedAt":%d,"sidequestIPs":["127.0.0.1"],
                 "responseTimeoutMs":1000,"maxBodySizeBytes":32768,"maxInflightRequests":4}
                """.formatted(enabled, version)).getAsJsonObject());
    }
}
