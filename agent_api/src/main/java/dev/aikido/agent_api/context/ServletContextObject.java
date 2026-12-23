package dev.aikido.agent_api.context;

import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.getIpFromRequest;
import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.isTrustedProxyRequest;
import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromUrl;

import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.helpers.extraction.StringExtractor.Extraction;
import dev.aikido.agent_api.helpers.logging.LogManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

public class ServletContextObject extends ContextObject implements SpringControllerInput, PropagatedRequest {
    private static final ThreadLocal<ForwardQuery> forwardQuery = new ThreadLocal<>();
    private Map<String, Object> bodyElements;
    private Map<String, String> springPathParameters;
    private Extraction capturedBody;
    private Extraction capturedPath;

    public ServletContextObject(
            String method,
            String url,
            String rawIp,
            Map<String, List<String>> query,
            HashMap<String, List<String>> cookies,
            HashMap<String, List<String>> headers) {
        this.method = method;
        this.url = url;
        this.query = new HashMap<>(query);
        this.cookies = cookies;
        this.headers = headers;
        this.route = buildRouteFromUrl(url);
        this.remoteAddress = getIpFromRequest(rawIp, headers);
        this.isBehindTrustedProxy = isTrustedProxyRequest(rawIp);
        this.source = "Servlet";
        this.redirectStartNodes = new ArrayList<>();
    }

    private ServletContextObject(ServletContextObject request) {
        redirectStartNodes = new ArrayList<>();
        copyRequestMetadataFrom(request);
        // Keep scanner inputs without retaining controller arguments or request objects on worker threads.
        capturedBody = captureInput(request::getBodyExtraction);
        capturedPath = captureInput(request::getPathExtraction);
    }

    private static Extraction captureInput(Supplier<Extraction> input) {
        try {
            return input.get();
        } catch (Throwable failure) {
            LogManager.getLogger(ServletContextObject.class).debug(failure);
            return null;
        }
    }

    public Runnable openForwardQuery(Map<String, List<String>> target) {
        var merged = copyValues(getQuery());
        target.forEach((name, values) -> {
            var combined = new ArrayList<>(values);
            combined.addAll(merged.getOrDefault(name, List.of()));
            merged.put(name, combined);
        });
        return installForwardQuery(new ForwardQuery(this, merged));
    }

    public Supplier<Runnable> captureForwardQueryScope() {
        var captured = currentForwardQuery();
        return () -> installForwardQuery(captured);
    }

    private static Runnable installForwardQuery(ForwardQuery scope) {
        var previous = forwardQuery.get();
        setForwardQuery(scope);
        return () -> setForwardQuery(previous);
    }

    private static void setForwardQuery(ForwardQuery scope) {
        if (scope == null) {
            forwardQuery.remove();
        } else {
            forwardQuery.set(scope);
        }
    }

    private ForwardQuery currentForwardQuery() {
        var scope = forwardQuery.get();
        return scope != null && scope.owner == this ? scope : null;
    }

    @Override
    public HashMap<String, List<String>> getQuery() {
        var scope = currentForwardQuery();
        return scope == null ? super.getQuery() : scope.values;
    }

    @Override
    public synchronized Extraction getQueryExtraction() {
        var scope = currentForwardQuery();
        if (scope == null) {
            return super.getQueryExtraction();
        }
        if (scope.extraction == null) {
            scope.extraction = StringExtractor.extract(scope.values);
        }
        return scope.extraction;
    }

    private static final class ForwardQuery {
        private final ServletContextObject owner;
        private final HashMap<String, List<String>> values;
        private Extraction extraction;

        private ForwardQuery(ServletContextObject owner, HashMap<String, List<String>> values) {
            this.owner = owner;
            this.values = values;
        }
    }

    @Override
    public synchronized Extraction getBodyExtraction() {
        return capturedBody == null
                ? super.getBodyExtraction()
                : loadExtraction("body", () -> mergeCapturedInput(capturedBody, getBody()));
    }

    @Override
    public synchronized Extraction getPathExtraction() {
        return capturedPath == null
                ? super.getPathExtraction()
                : loadExtraction("routeParams", () -> mergeCapturedInput(capturedPath, getParams()));
    }

    private static Extraction mergeCapturedInput(Extraction captured, Object input) {
        return input == null ? captured : captured.withAdditionalValues(StringExtractor.extract(input));
    }

    @Override
    public synchronized ServletContextObject copyForAsyncTask() {
        return new ServletContextObject(this);
    }

    @Override
    public synchronized Object getBody() {
        if (bodyElements == null) {
            return super.getBody();
        }
        if (body == null) {
            return bodyElements;
        }
        // A controller can bind values that weren't part of the form already captured by Tomcat.
        return List.of(body, bodyElements);
    }

    @Override
    public synchronized Object getBodyForApiDiscovery() {
        // The parsed form describes the body on the wire; Spring can also bind query values as request params.
        return body != null ? body : bodyElements;
    }

    @Override
    public synchronized void setBody(Object body) {
        capturedBody = null;
        bodyElements = null;
        super.setBody(body);
    }

    public synchronized boolean hasParsedBody() {
        return body != null;
    }

    public synchronized void setParsedForm(Map<String, List<String>> form) {
        super.setBody(form);
    }

    @Override
    public synchronized void setBodyElement(String key, Object value) {
        if (bodyElements == null) {
            bodyElements = new HashMap<>();
        }
        bodyElements.put(key, value);
        cache.remove("body");
    }

    @Override
    public synchronized void setParameter(String key, String value) {
        if (springPathParameters == null) {
            springPathParameters = new HashMap<>();
            params = springPathParameters;
        }
        springPathParameters.put(key, value);
        cache.remove("routeParams");
    }

    public synchronized void setParams(Object params) {
        capturedPath = null;
        springPathParameters = null;
        this.params = params;
        cache.remove("routeParams");
    }
}
