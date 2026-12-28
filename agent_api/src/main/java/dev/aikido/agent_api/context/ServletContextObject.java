package dev.aikido.agent_api.context;

import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.getIpFromRequest;
import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.isTrustedProxyRequest;
import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromUrl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ServletContextObject extends ContextObject {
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
}
