package dev.aikido.agent_api.context;

import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.getIpFromRequest;
import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.isTrustedProxyRequest;
import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromUrl;

import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.storage.RedirectNode;
import java.util.*;

public class SpringMVCContextObject extends SpringContextObject {
    private static final Logger logger = LogManager.getLogger(SpringMVCContextObject.class);

    public SpringMVCContextObject(
            String method,
            StringBuffer url,
            String rawIp,
            Map<String, String[]> queryParams,
            HashMap<String, List<String>> cookies,
            HashMap<String, Enumeration<String>> headers,
            String queryString) {
        this.method = method;
        if (url != null) {
            this.url = url.toString();
            if (queryString != null && !queryString.isEmpty()) {
                this.url = this.url + "?" + queryString;
            }
        }
        this.query = extractQueryParameters(queryParams);
        this.cookies = cookies;
        this.headers = extractHeaders(headers);
        this.route = buildRouteFromUrl(this.url);
        this.remoteAddress = getIpFromRequest(rawIp, this.headers);
        this.isBehindTrustedProxy = isTrustedProxyRequest(rawIp);
        this.source = "SpringFramework";
        this.redirectStartNodes = new ArrayList<>();
    }

    public SpringMVCContextObject copyForAsyncTask() {
        return new SpringMVCContextObject(this);
    }

    public void setRequestParameters(Map<String, String[]> parameters) {
        query = extractQueryParameters(parameters);
    }

    private SpringMVCContextObject(SpringMVCContextObject request) {
        method = request.method;
        source = request.source;
        url = request.url;
        route = request.route;
        remoteAddress = request.remoteAddress;
        isBehindTrustedProxy = request.isBehindTrustedProxy;
        headers = copyValues(request.headers);
        query = copyValues(request.query);
        cookies = copyValues(request.cookies);
        params = new HashMap<>(request.params);
        user = request.user;
        rateLimitGroup = request.rateLimitGroup;
        executedMiddleware = request.executedMiddleware;
        forcedProtectionOff = request.forcedProtectionOff;
        trackedEventCount = request.trackedEventCount;
        redirectStartNodes = new ArrayList<>(request.redirectStartNodes.size());
        for (RedirectNode start : request.redirectStartNodes) {
            redirectStartNodes.add(start.copyChain());
        }

        // Keep extracted strings and paths rather than sharing the request's body object.
        try {
            Map<String, String> bodyStrings = request.cache.get("body");
            if (bodyStrings != null) {
                // An existing async snapshot may only have the extracted strings.
                cache.put("body", new HashMap<>(bodyStrings));
            } else if (request.body != null || !request.bodyMap.isEmpty()) {
                cache.put("body", StringExtractor.extractStringsFromObject(request.getBody()));
            } else {
                // Cache the empty result so the scanner skips body extraction when it reads this snapshot.
                cache.put("body", Map.of());
            }
        } catch (Throwable e) {
            logger.debug(e);
        }
    }

    private static HashMap<String, List<String>> copyValues(HashMap<String, List<String>> values) {
        HashMap<String, List<String>> copy = new HashMap<>();
        values.forEach((key, value) -> copy.put(key, new ArrayList<>(value)));
        return copy;
    }

    private HashMap<String, List<String>> extractHeaders(HashMap<String, Enumeration<String>> headers) {
        HashMap<String, List<String>> extractedHeaders = new HashMap<>();

        for (Map.Entry<String, Enumeration<String>> entry : headers.entrySet()) {
            Enumeration<String> valuesEnum = entry.getValue();
            List<String> valuesList = new ArrayList<>();
            while (valuesEnum.hasMoreElements()) {
                valuesList.add(valuesEnum.nextElement()); // Add each value to the list
            }

            String key = entry.getKey().toLowerCase(); // Convert key to lowercase
            extractedHeaders.put(key, valuesList);
        }

        return extractedHeaders;
    }

    @Override
    public Object getBody() {
        if (this.body != null) {
            // @RequestBody was used, all data is available :
            return this.body;
        }
        return this.bodyMap; // Use the selected fields that were extracted.
    }

    private static HashMap<String, List<String>> extractQueryParameters(Map<String, String[]> parameterMap) {
        HashMap<String, List<String>> query = new HashMap<>();

        for (Map.Entry<String, String[]> entry : parameterMap.entrySet()) {
            // Convert String[] to List<String>
            List<String> list = Arrays.asList(entry.getValue());
            query.put(entry.getKey(), list);
        }
        return query;
    }
}
