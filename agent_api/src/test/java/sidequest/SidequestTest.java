package dev.aikido.agent_api.sidequest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.storage.SidequestWatchlist.Settings;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class SidequestTest {
    private final ReportingApiHTTP api = mock(ReportingApiHTTP.class);
    private final ContextObject context = mock(ContextObject.class);
    private final Settings settings = new Settings(1000, 32768, 1);

    @BeforeEach
    void installClient() {
        Sidequest.useApi(api);
    }

    @AfterEach
    void removeClient() {
        Sidequest.useApi(null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"199", "600", "200.5", "204", "205", "304"})
    void rejectsInvalidStatusOrBodyForStatus(String status) {
        respond("{\"kind\":\"decoy\",\"status\":" + status + ",\"bodyBase64\":\"YQ==\"}");
        assertNull(Sidequest.tryRequest(settings, context, "/", null));
    }

    @Test
    void rejectsBadBase64() {
        respond("""
                {"kind":"decoy","status":200,"bodyBase64":"!"}
                """);
        assertNull(Sidequest.tryRequest(settings, context, "/", null));
    }

    @Test
    void filtersReservedHeadersAndDropsHeadBody() {
        respond("""
                {"kind":"decoy","status":200,"bodyBase64":"YQ==",
                 "headers":{"content-length":"100","Transfer-Encoding":"chunked","X-Test":"decoy",
                            "Set-Cookie":"session=decoy"}}
                """);
        when(context.getMethod()).thenReturn("HEAD");
        var decoy = Sidequest.tryRequest(settings, context, "/", (limit, deadline) -> fail("Unexpected form read"));
        assertEquals(Map.of("X-Test", "decoy", "Cache-Control", "no-store"), decoy.headers());
        assertEquals(0, decoy.body().length);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/login", "login?next=home", "?page=1"})
    void acceptsRelativeDecoyLocations(String location) {
        respond("""
                {"kind":"decoy","status":302,"headers":{"Location":"%s"}}
                """.formatted(location));

        var decoy = Sidequest.tryRequest(settings, context, "/", null);
        assertEquals(location, decoy.headers().get("Location"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.com/login", "//example.com/login", " /login", "/bad path", ""})
    void rejectsNonRelativeOrMalformedDecoyLocations(String location) {
        respond("""
                {"kind":"decoy","status":302,"headers":{"lOcAtIoN":"%s"}}
                """.formatted(location));

        assertNull(Sidequest.tryRequest(settings, context, "/", null));
    }

    @Test
    void rejectsDecoysThatSpecifyContentEncoding() {
        respond("""
                {"kind":"decoy","status":200,"bodyBase64":"YQ==","headers":{"CONTENT-ENCODING":"gzip"}}
                """);

        assertNull(Sidequest.tryRequest(settings, context, "/", null));
    }

    @Test
    void submitsOnlyRequestedFieldsWithTheLookupDeadline() {
        when(context.getMethod()).thenReturn("POST");
        when(context.getRemoteAddress()).thenReturn("127.0.0.1");
        respond("""
                {"kind":"form","continuationId":"test-id","bodyFields":["challenge"]}
                """);
        when(api.submitSidequestForm(any(), anyLong())).thenReturn(json("{\"kind\":\"decoy\",\"status\":204}"));

        var decoy = Sidequest.tryRequest(settings, context, "/", (limit, deadline) -> {
            verify(api).fetchSidequestResponse(any(), eq(deadline));
            assertEquals(settings.maxBodySizeBytes(), limit);
            return "challenge=a%2Bb&other=ignored&other=alsoIgnored".getBytes(StandardCharsets.UTF_8);
        });

        assertEquals(204, decoy.status());
        var deadline = ArgumentCaptor.forClass(Long.class);
        verify(api).fetchSidequestResponse(any(), deadline.capture());
        var payload = ArgumentCaptor.forClass(Object.class);
        verify(api).submitSidequestForm(payload.capture(), eq(deadline.getValue()));
        assertEquals(json("""
                {"ipAddress":"127.0.0.1","continuationId":"test-id","bodyFields":{"challenge":"a+b"}}
                """), new com.google.gson.Gson().toJsonTree(payload.getValue()));
    }

    @Test
    void rejectsAmbiguousValuesForARequestedField() {
        respond("""
                {"kind":"form","continuationId":"test-id","bodyFields":["challenge"]}
                """);
        assertNull(Sidequest.tryRequest(
                settings,
                context,
                "/",
                (limit, deadline) -> "challenge=first&challenge=second".getBytes(StandardCharsets.UTF_8)));
        verify(api, never()).submitSidequestForm(any(), anyLong());
    }

    @Test
    void submitsOnlySupportedJsonValuesWithoutCoercion() {
        when(context.getMethod()).thenReturn("PATCH");
        respond("""
                {"kind":"form","continuationId":"test-id","bodyFields":["a.b","flag","number","max","min",
                "unsafe","negativeUnsafe","overflow","nil","obj","arr","missing"]}
                """);
        Sidequest.tryRequest(
                settings,
                context,
                "/",
                "application/json; charset=UTF-8",
                (limit, deadline) -> """
                {"a.b":"first","a.b":"last","flag":false,"number":1.25,"max":9007199254740991,
                 "min":-9007199254740991,"unsafe":9007199254740992,"negativeUnsafe":-9007199254740992,
                 "overflow":1e400,"nil":null,"obj":{},"arr":[],"private":"ignored"}
                """.getBytes(StandardCharsets.UTF_8),
                () -> fail("JSON used the form charset"));

        var payload = ArgumentCaptor.forClass(Object.class);
        verify(api).submitSidequestForm(payload.capture(), anyLong());
        var fields = new com.google.gson.Gson()
                .toJsonTree(payload.getValue())
                .getAsJsonObject()
                .get("bodyFields");
        assertEquals(json("""
                {"a.b":"last","flag":false,"number":1.25,"max":9007199254740991,"min":-9007199254740991}
                """), fields);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"", "[]", "null", "{challenge:true}", "{\"challenge\":true} trailing", "{\"challenge\":true,}"})
    void doesNotSubmitMalformedJsonOrNonObjects(String body) {
        respond("""
                {"kind":"form","continuationId":"test-id","bodyFields":["challenge"]}
                """);
        assertNull(Sidequest.tryRequest(
                settings,
                context,
                "/",
                "application/json",
                (limit, deadline) -> body.getBytes(StandardCharsets.UTF_8),
                () -> StandardCharsets.UTF_8));
        verify(api, never()).submitSidequestForm(any(), anyLong());
    }

    private void respond(String action) {
        when(api.fetchSidequestResponse(any(), anyLong())).thenReturn(json(action));
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
