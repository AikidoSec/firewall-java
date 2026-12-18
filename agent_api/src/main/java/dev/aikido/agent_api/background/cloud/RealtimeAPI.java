package dev.aikido.agent_api.background.cloud;

import static dev.aikido.agent_api.background.cloud.SSLContextHelper.createDefaultSSLContext;
import static dev.aikido.agent_api.helpers.env.Endpoints.getAikidoRealtimeEndpoint;

import com.google.gson.Gson;
import dev.aikido.agent_api.helpers.env.Token;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class RealtimeAPI {
    private static final Logger logger = LogManager.getLogger(RealtimeAPI.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration CONFIG_TIMEOUT = Duration.ofSeconds(30);
    private final String endpoint;
    private final Token token;
    private final Duration configTimeout;
    private HttpClient httpClient;

    public RealtimeAPI(Token token) {
        this(token, getAikidoRealtimeEndpoint(token), CONFIG_TIMEOUT);
    }

    RealtimeAPI(Token token, String endpoint, Duration configTimeout) {
        this.token = token;
        this.endpoint = endpoint;
        this.configTimeout = configTimeout;
    }

    public record ConfigResponse(long configUpdatedAt) {}

    private synchronized HttpClient getHttpClient() throws Exception {
        if (httpClient == null) {
            httpClient = HttpClient.newBuilder()
                    .connectTimeout(CONNECT_TIMEOUT)
                    .sslContext(createDefaultSSLContext())
                    .build();
        }
        return httpClient;
    }

    public Optional<ConfigResponse> getConfig() {
        try {
            URI uri = URI.create(endpoint + "config");
            HttpRequest request = createConfigRequest(token.get(), uri);
            return toConfigResponse(sendConfigRequest(request));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException e) {
            logger.debug("Realtime config request timed out");
        } catch (ExecutionException e) {
            logger.debug("Error while communicating with cloud: %s", e.getCause());
        } catch (Exception e) {
            logger.debug("Error while communicating with cloud: %s", e.getMessage());
        }
        return Optional.empty();
    }

    private HttpResponse<String> sendConfigRequest(HttpRequest request) throws Exception {
        HttpClient client = getHttpClient();
        long deadline = System.nanoTime() + configTimeout.toNanos();
        var pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            // HttpRequest.timeout() does not cover the response body on all supported JDKs.
            return pending.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException e) {
            pending.cancel(true);
            throw e;
        }
    }

    public Optional<ConfigResponse> toConfigResponse(HttpResponse<String> res) {
        int status = res.statusCode();
        if (status != 200) {
            logger.debug("Error occurred whilst fetching realtime config: Status code %s", status);
            return Optional.empty();
        }
        Gson gson = new Gson();
        return Optional.of(gson.fromJson(res.body(), ConfigResponse.class));
    }

    private static HttpRequest createConfigRequest(String token, URI uri) {
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(uri) // Change to your target URL
                .header("Content-Type", "application/json") // Set Content-Type header
                .header("Authorization", token); // Set Authorization header
        AgentHeaders.get().forEach(requestBuilder::header);
        return requestBuilder.build();
    }
}
