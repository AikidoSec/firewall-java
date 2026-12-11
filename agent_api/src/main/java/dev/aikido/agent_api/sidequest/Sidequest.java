package dev.aikido.agent_api.sidequest;

import static dev.aikido.agent_api.vulnerabilities.SkipVulnerabilityScanDecider.shouldSkipVulnerabilityScan;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;

public final class Sidequest {
    private static final Gson STRICT_JSON =
            new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final double MAX_SAFE_INTEGER = 9_007_199_254_740_991d;
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Set<String> RESERVED_HEADERS = Set.of(
            "cache-control",
            "content-length",
            "transfer-encoding",
            "trailer",
            "connection",
            "upgrade",
            "keep-alive",
            "refresh", // This browser navigation header has no same-origin validation.
            "set-cookie2");
    private static final Set<String> REPLACED_RESPONSE_HEADERS = Set.of(
            "accept-ranges",
            "content-disposition",
            "content-encoding",
            "content-language",
            "content-length",
            "content-location",
            "content-range",
            "content-type",
            "digest",
            "etag",
            "last-modified",
            "location",
            "refresh",
            "set-cookie",
            "set-cookie2",
            "trailer",
            "transfer-encoding");
    private static final AtomicInteger inflight = new AtomicInteger();
    private static volatile ReportingApiHTTP api;

    private Sidequest() {}

    public record Decoy(int status, Map<String, String> headers, byte[] body) {}

    public static boolean keepOriginalResponseHeader(String name) {
        return !REPLACED_RESPONSE_HEADERS.contains(name.toLowerCase(Locale.ROOT));
    }

    private record Lookup(String ipAddress, String userId, String method, String path) {}

    private record Submission(String ipAddress, String continuationId, Map<String, Object> bodyFields) {}

    @FunctionalInterface
    public interface FormBody {
        byte[] read(int limit, long deadline) throws IOException;
    }

    public static void useApi(ReportingApiHTTP client) {
        api = client;
    }

    public static SidequestWatchlist.Settings settingsFor(ContextObject context, String path) {
        if (api == null
                || context == null
                || Context.isBypassed()
                || path == null
                || !path.startsWith("/")
                || context.getMethod() == null) {
            return null;
        }
        var settings = SidequestWatchlist.getInstance().settingsForIp(context.getRemoteAddress());
        return settings == null || shouldSkipVulnerabilityScan(context) ? null : settings;
    }

    public static Decoy tryRequest(
            SidequestWatchlist.Settings settings, ContextObject context, String path, FormBody formBody) {
        return tryRequest(
                settings, context, path, "application/x-www-form-urlencoded", formBody, () -> StandardCharsets.UTF_8);
    }

    public static Decoy tryRequest(
            SidequestWatchlist.Settings settings,
            ContextObject context,
            String path,
            String contentType,
            FormBody formBody,
            Supplier<Charset> formCharset) {
        return tryRequest(settings, context, path, context.getMethod(), contentType, formBody, formCharset);
    }

    public static Decoy tryRequest(
            SidequestWatchlist.Settings settings,
            ContextObject context,
            String path,
            String method,
            String contentType,
            FormBody formBody,
            Supplier<Charset> formCharset) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.responseTimeoutMs());
        try (var attempt = reserveAttempt(settings)) {
            return attempt == null
                    ? null
                    : attempt.resolve(context, path, method, contentType, formBody, formCharset, deadline);
        }
    }

    public static Attempt reserveAttempt(SidequestWatchlist.Settings settings) {
        int current;
        do {
            current = inflight.get();
            if (current >= settings.maxInflightRequests() || current == Integer.MAX_VALUE) {
                return null;
            }
        } while (!inflight.compareAndSet(current, current + 1));
        return new Attempt(settings);
    }

    public static final class Attempt implements AutoCloseable {
        private final SidequestWatchlist.Settings settings;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private Attempt(SidequestWatchlist.Settings settings) {
            this.settings = settings;
        }

        public Decoy resolve(
                ContextObject context,
                String path,
                String method,
                String contentType,
                FormBody formBody,
                Supplier<Charset> formCharset,
                long deadline) {
            if (!claimed.compareAndSet(false, true)) {
                return null;
            }
            try {
                return resolveRequest(context, path, method, contentType, formBody, formCharset, settings, deadline);
            } finally {
                inflight.decrementAndGet();
            }
        }

        @Override
        public void close() {
            // Once resolution starts, its finally block owns the slot even if the caller cancels.
            if (claimed.compareAndSet(false, true)) {
                inflight.decrementAndGet();
            }
        }
    }

    private static Decoy resolveRequest(
            ContextObject context,
            String path,
            String method,
            String contentType,
            FormBody formBody,
            Supplier<Charset> formCharset,
            SidequestWatchlist.Settings settings,
            long deadline) {
        if (expired(deadline)) {
            return null;
        }
        Runnable restore = Context.openAsyncScope(null, false);
        try {
            String ip = context.getRemoteAddress();
            var user = context.getUser();
            var action =
                    api.fetchSidequestResponse(new Lookup(ip, user == null ? null : user.id(), method, path), deadline);
            if (action == null || expired(deadline)) {
                return null;
            }
            if ("form".equals(string(action.get("kind"))) && formBody != null) {
                boolean json = isJsonForm(contentType);
                if (!json && !isUrlEncodedForm(contentType)) {
                    return null;
                }
                String continuationId = string(action.get("continuationId"));
                Set<String> allowedFields = parseFieldNames(action.get("bodyFields"));
                if (continuationId == null || continuationId.isEmpty() || allowedFields == null) {
                    return null;
                }
                byte[] body = formBody.read(settings.maxBodySizeBytes(), deadline);
                if (body == null || body.length > settings.maxBodySizeBytes() || expired(deadline)) {
                    return null;
                }
                Map<String, Object> fields = json
                        ? extractJsonFields(body, allowedFields)
                        : extractFormFields(body, allowedFields, formCharset.get());
                if (fields == null || expired(deadline)) {
                    return null;
                }
                action = api.submitSidequestForm(new Submission(ip, continuationId, fields), deadline);
            }
            Decoy decoy = parseDecoy(action, method);
            return expired(deadline) ? null : decoy;
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            restore.run();
        }
    }

    public static boolean canReadForm(String contentType, String contentEncoding, long length, int limit) {
        return contentEncoding == null && length <= limit && (isUrlEncodedForm(contentType) || isJsonForm(contentType));
    }

    public static boolean isUrlEncodedForm(String contentType) {
        return "application/x-www-form-urlencoded".equalsIgnoreCase(mediaType(contentType));
    }

    private static boolean isJsonForm(String contentType) {
        return "application/json".equalsIgnoreCase(mediaType(contentType));
    }

    private static String mediaType(String contentType) {
        return contentType == null ? null : contentType.split(";", 2)[0].trim();
    }

    private static boolean expired(long deadline) {
        return deadline - System.nanoTime() <= 0;
    }

    private static Set<String> parseFieldNames(JsonElement names) {
        if (names == null || !names.isJsonArray()) {
            return null;
        }
        Set<String> fields = new HashSet<>();
        for (JsonElement entry : names.getAsJsonArray()) {
            String name = string(entry);
            if (name == null) {
                return null;
            }
            fields.add(name);
        }
        return fields;
    }

    private static Map<String, Object> extractJsonFields(byte[] bytes, Set<String> allowed) throws IOException {
        String text = StandardCharsets.UTF_8
                .newDecoder()
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        JsonObject body = STRICT_JSON.fromJson(text, JsonObject.class);
        if (body == null) {
            return null;
        }
        Map<String, Object> fields = new HashMap<>();
        for (String name : allowed) {
            JsonElement value = body.get(name);
            if (value == null || !value.isJsonPrimitive()) {
                continue;
            }
            var primitive = value.getAsJsonPrimitive();
            if (primitive.isNumber()) {
                double number = primitive.getAsDouble();
                if (Double.isFinite(number) && (number != Math.rint(number) || Math.abs(number) <= MAX_SAFE_INTEGER)) {
                    fields.put(name, number);
                }
            } else {
                fields.put(name, primitive.isBoolean() ? primitive.getAsBoolean() : primitive.getAsString());
            }
        }
        return fields;
    }

    private static Map<String, Object> extractFormFields(byte[] bytes, Set<String> allowed, Charset charset) {
        Map<String, Object> fields = new HashMap<>();
        for (String pair : new String(bytes, charset).split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            String[] parts = pair.split("=", 2);
            String name = URLDecoder.decode(parts[0], charset);
            String value = parts.length == 2 ? URLDecoder.decode(parts[1], charset) : "";
            if (allowed.contains(name)) {
                if (fields.containsKey(name)) {
                    return null;
                }
                fields.put(name, value);
            }
        }
        return fields;
    }

    private static Decoy parseDecoy(JsonObject action, String method) {
        if (action == null || !"decoy".equals(string(action.get("kind")))) {
            return null;
        }
        JsonElement status = action.get("status");
        if (status == null
                || !status.isJsonPrimitive()
                || !status.getAsJsonPrimitive().isNumber()) {
            return null;
        }
        int code = status.getAsBigDecimal().intValueExact();
        if (code < 200 || code > 599) {
            return null;
        }

        Map<String, String> headers = parseHeaders(action.get("headers"));
        if (headers == null) {
            return null;
        }
        JsonElement encoded = action.get("bodyBase64");
        String body = string(encoded);
        if (encoded != null && !encoded.isJsonNull() && body == null) {
            return null;
        }
        byte[] bytes = body == null ? new byte[0] : Base64.getDecoder().decode(body);
        if (bytes.length > 0 && (code == 204 || code == 205 || code == 304)) {
            return null;
        }
        return new Decoy(code, headers, "HEAD".equals(method) ? new byte[0] : bytes);
    }

    private static Map<String, String> parseHeaders(JsonElement element) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (element != null && !element.isJsonNull()) {
            if (!element.isJsonObject()) {
                return null;
            }
            for (var entry : element.getAsJsonObject().entrySet()) {
                String name = entry.getKey();
                String value = string(entry.getValue());
                if (!HEADER_NAME.matcher(name).matches() || value == null || !validHeaderValue(value)) {
                    return null;
                }
                String normalizedName = name.toLowerCase(Locale.ROOT);
                if ("location".equals(normalizedName) && !isRelativeLocation(value)) {
                    return null;
                }
                if (!RESERVED_HEADERS.contains(normalizedName)) {
                    headers.put(name, value);
                }
            }
        }
        headers.put("Cache-Control", "no-store");
        return headers;
    }

    private static boolean isRelativeLocation(String value) {
        if (value.isEmpty() || value.startsWith("//") || value.indexOf('\\') >= 0) {
            return false;
        }
        try {
            URI target = new URI(value);
            return !target.isAbsolute() && target.getRawAuthority() == null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static boolean validHeaderValue(String value) {
        return value.chars().allMatch(c -> c == '\t' || (c >= 32 && c <= 255 && c != 127));
    }

    private static String string(JsonElement element) {
        return element != null
                        && element.isJsonPrimitive()
                        && element.getAsJsonPrimitive().isString()
                ? element.getAsString()
                : null;
    }
}
