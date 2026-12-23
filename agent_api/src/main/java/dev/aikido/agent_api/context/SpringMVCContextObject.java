package dev.aikido.agent_api.context;

import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.getIpFromRequest;
import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.isTrustedProxyRequest;
import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromUrl;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

public class SpringMVCContextObject extends SpringContextObject implements PropagatedRequest {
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
        this.redirectStartNodes = new CopyOnWriteArrayList<>();
    }

    @Override
    public synchronized SpringMVCContextObject copyForAsyncTask() {
        return new SpringMVCContextObject(this);
    }

    public void setRequestParameters(Map<String, String[]> parameters) {
        query = extractQueryParameters(parameters);
    }

    private SpringMVCContextObject(SpringMVCContextObject request) {
        redirectStartNodes = new CopyOnWriteArrayList<>();
        copyAsyncStateFrom(request);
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
    public synchronized Object getBody() {
        if (this.body != null) {
            // @RequestBody was used, all data is available :
            return this.body;
        }
        return new HashMap<>(this.bodyMap); // Use the selected fields that were extracted.
    }

    @Override
    public synchronized void setBody(Object body) {
        super.setBody(body);
    }

    @Override
    public synchronized void setBodyElement(String key, Object value) {
        super.setBodyElement(key, value);
    }

    @Override
    public synchronized void setParameter(String key, String value) {
        super.setParameter(key, value);
    }

    @Override
    public synchronized Map<String, String> getParams() {
        return new HashMap<>(params);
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
