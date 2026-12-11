package context;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.helpers.net.TrustProxy;
import dev.aikido.agent_api.storage.RedirectNode;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.SetEnvironmentVariable;

class SpringWebfluxContextObjectTest {

    private String method;
    private String uri;
    private InetSocketAddress rawIp;
    private HashMap<String, List<String>> cookies;
    private Map<String, List<String>> query;
    private Map<String, List<String>> headers;

    @BeforeEach
    void setUp() {
        method = "GET";
        uri = "/api/test";
        rawIp = new InetSocketAddress("192.168.1.1", 8080);
        cookies = new HashMap<>();
        query = new HashMap<>();
        headers = new HashMap<>();
    }

    @Test
    void testConstructorWithValidInputs() {
        headers.put("Content-Type", List.of("application/json"));
        cookies.put("sessionId", Collections.singletonList("abc123"));
        query.put("param", Collections.singletonList("value"));

        SpringWebfluxContextObject contextObject =
                new SpringWebfluxContextObject(method, uri, rawIp, cookies, query, headers);

        assertEquals(method, contextObject.getMethod());
        assertEquals(uri, contextObject.getUrl());
        assertEquals(cookies, contextObject.getCookies());
        assertEquals(query, contextObject.getQuery());
        assertEquals("application/json", contextObject.getHeader("content-type"));
        assertEquals("192.168.1.1", contextObject.getRemoteAddress());
        assertEquals("SpringWebflux", contextObject.getSource());
        assertNotNull(contextObject.getRoute());
        assertTrue(contextObject.getRedirectStartNodes().isEmpty());
    }

    @Test
    void testConstructorWithEmptyHeaders() {
        SpringWebfluxContextObject contextObject =
                new SpringWebfluxContextObject(method, uri, rawIp, cookies, query, new HashMap<>());

        assertTrue(contextObject.getHeaders().isEmpty());
    }

    @Test
    @SetEnvironmentVariable(key = "AIKIDO_TRUST_PROXY", value = "192.168.1.1/32")
    void detachedCopyRetainsProxyTrustExtractedBodyAndRedirectChain() throws Exception {
        TrustProxy.clearCache();
        try {
            headers.put("X-Forwarded-For", List.of("8.8.8.8"));
            var request = new SpringWebfluxContextObject(method, uri, rawIp, cookies, query, headers);
            request.setBody(Map.of("name", "original"));
            var root = new RedirectNode(URI.create("https://example.com/").toURL());
            var child =
                    new RedirectNode(root, URI.create("https://example.org/").toURL());
            request.addRedirectNode(root);

            var copy = request.copyForAsyncTask();
            request.setBody(Map.of("name", "changed"));
            new RedirectNode(child, URI.create("https://example.net/").toURL());

            assertTrue(copy.isBehindTrustedProxy());
            assertEquals("8.8.8.8", copy.getRemoteAddress());
            assertTrue(new StringsFromContext(copy).getAll().get("body").containsKey("original"));
            assertNotSame(root, copy.getRedirectStartNodes().get(0));
            assertEquals(
                    child.getUrl(),
                    copy.getRedirectStartNodes().get(0).getChild().getUrl());
            assertNull(copy.getRedirectStartNodes().get(0).getChild().getChild());
        } finally {
            TrustProxy.clearCache();
        }
    }
}
