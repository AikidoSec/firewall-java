package dev.aikido.agent_api.background.cloud.api;

import static dev.aikido.agent_api.background.cloud.SSLContextHelper.createDefaultSSLContext;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import dev.aikido.agent_api.background.cloud.AgentHeaders;
import dev.aikido.agent_api.background.cloud.api.events.APIEvent;
import dev.aikido.agent_api.helpers.env.Token;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.GZIPInputStream;

public class ReportingApiHTTP extends ReportingApi {
    private static final int SIDEQUEST_CONFIG_TIMEOUT_SECONDS = 10;
    private final Logger logger = LogManager.getLogger(ReportingApiHTTP.class);
    private final String reportingUrl;
    private final Token token;
    private final Gson gson = new Gson();
    private HttpClient httpClient;

    public ReportingApiHTTP(String reportingUrl, int timeoutInSec, Token token) {
        // Reporting URL should end with trailing slash for now.
        super(timeoutInSec);
        this.reportingUrl = reportingUrl;
        this.token = token;
    }

    private synchronized HttpClient getHttpClient() throws Exception {
        if (httpClient == null) {
            httpClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(timeoutInSec))
                    .sslContext(createDefaultSSLContext())
                    .build();
        }
        return httpClient;
    }

    public Optional<APIResponse> fetchNewConfig() {
        try {
            URI uri = URI.create(reportingUrl + "api/runtime/config");
            HttpRequest request = createHttpRequest(Optional.empty(), uri);

            // Send the request and get the response
            HttpResponse<String> httpResponse = getHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            logger.trace("Got response for %s: %s", uri.toString(), httpResponse.body());
            return Optional.of(toApiResponse(httpResponse));
        } catch (Exception e) {
            logger.debug("Error while fetching new config from cloud: %s", e.getMessage());
        }
        return Optional.empty();
    }

    public Optional<JsonObject> fetchSidequestConfig() {
        if (token == null) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(sendSidequestRequest(
                    "config", null, System.nanoTime() + TimeUnit.SECONDS.toNanos(SIDEQUEST_CONFIG_TIMEOUT_SECONDS)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            logger.debug("Failed to fetch Sidequest config: %s", e.getCause());
        } catch (TimeoutException e) {
            logger.debug("Sidequest config request timed out");
        } catch (Exception e) {
            logger.debug("Failed to fetch Sidequest config: %s", e.getMessage());
        }
        return Optional.empty();
    }

    public JsonObject fetchSidequestResponse(Object payload, long deadline) {
        return fetchSidequestAction("response", payload, deadline);
    }

    public JsonObject submitSidequestForm(Object payload, long deadline) {
        return fetchSidequestAction("submit", payload, deadline);
    }

    private JsonObject fetchSidequestAction(String path, Object payload, long deadline) {
        try {
            return sendSidequestRequest(path, payload, deadline);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.debug("Sidequest %s request failed (%s)", path, e.getClass().getSimpleName());
        }
        return null;
    }

    private JsonObject sendSidequestRequest(String path, Object payload, long deadline) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(reportingUrl + "api/runtime/sidequest/" + path))
                .header("Authorization", token.get());
        AgentHeaders.get().forEach(request::header);
        if (payload != null) {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)));
        }
        HttpClient client = getHttpClient();
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            return null;
        }
        HttpRequest configRequest =
                request.timeout(Duration.ofNanos(remainingNanos)).build();
        var pending = client.sendAsync(configRequest, HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> response = awaitResponse(pending, deadline);
        if (response.statusCode() == HttpURLConnection.HTTP_OK) {
            return gson.fromJson(response.body(), JsonObject.class);
        }
        if (response.statusCode() != HttpURLConnection.HTTP_NO_CONTENT) {
            logger.debug("Sidequest %s request returned status %s", path, response.statusCode());
        }
        return null;
    }

    private static HttpResponse<String> awaitResponse(CompletableFuture<HttpResponse<String>> pending, long deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            // The deadline also covers reading the response body after the headers arrive.
            return pending.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException e) {
            pending.cancel(true);
            throw e;
        }
    }

    @Override
    public Optional<APIResponse> report(APIEvent event) {
        try {
            URI uri = URI.create(reportingUrl + "api/runtime/events");
            HttpRequest request = createHttpRequest(Optional.of(event), uri);

            // Send the request and get the response
            HttpResponse<String> httpResponse = getHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            logger.trace("Got response for %s: %s", uri.toString(), httpResponse.body());
            return Optional.of(toApiResponse(httpResponse));
        } catch (Exception e) {
            logger.debug("Error while communicating with cloud: %s", e.getMessage());
        }
        return Optional.empty();
    }

    @Override
    public Optional<APIListsResponse> fetchBlockedLists() {
        if (token == null) {
            return Optional.empty();
        }
        try {
            URI uri = URI.create(reportingUrl + "api/runtime/firewall/lists");
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(timeoutInSec))
                    .header("Accept-Encoding", "gzip")
                    .header("Authorization", token.get());
            AgentHeaders.get().forEach(requestBuilder::header);
            HttpRequest request = requestBuilder.build();

            // Send the request and get the response
            HttpResponse<InputStream> httpResponse =
                    getHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = httpResponse.body()) {
                if (httpResponse.statusCode() != HttpURLConnection.HTTP_OK) {
                    return Optional.empty();
                }

                boolean gzipped = "gzip"
                        .equalsIgnoreCase(httpResponse
                                .headers()
                                .firstValue("Content-Encoding")
                                .orElse(""));
                try (InputStream inputStream = gzipped ? new GZIPInputStream(body) : body) {
                    return Optional.of(gson.fromJson(new InputStreamReader(inputStream), APIListsResponse.class));
                }
            }
        } catch (Exception e) {
            logger.debug("Failed to fetch blocked lists: %s", e.getMessage());
        }
        return Optional.empty();
    }

    @Override
    public APIResponse toApiResponse(HttpResponse<String> res) {
        int status = res.statusCode();
        if (status == 429) {
            return getUnsuccessfulAPIResponse("rate_limited");
        } else if (status == 401) {
            return getUnsuccessfulAPIResponse("invalid_token");
        } else if (status == 200) {
            try {
                return new Gson().fromJson(res.body(), APIResponse.class);
            } catch (Throwable e) {
                logger.debug("json error: %s", e);
                return getUnsuccessfulAPIResponse("json_deserialize");
            }
        }
        return getUnsuccessfulAPIResponse("unknown_error");
    }

    private HttpRequest createHttpRequest(Optional<APIEvent> event, URI uri) {
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(uri) // Change to your target URL
                .timeout(Duration.ofSeconds(timeoutInSec))
                .header("Content-Type", "application/json") // Set Content-Type header
                .header("Authorization", token.get()); // Set Authorization header
        AgentHeaders.get().forEach(requestBuilder::header);
        if (event.isPresent()) {
            Gson gson = new Gson();
            String requestPayload = gson.toJson(event.get());
            logger.trace("New request payload: %s", requestPayload);
            return requestBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(requestPayload)) // Set the request body
                    .build();
        }
        return requestBuilder.build();
    }

    private static APIResponse getUnsuccessfulAPIResponse(String error) {
        return new APIResponse(
                false, // Success
                error,
                0,
                null,
                null,
                null,
                false,
                null,
                false,
                false,
                null,
                0 // Unimportant values.
                );
    }
}
