package vulnerabilities;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.background.cloud.api.events.DetectedAttack.DetectedAttackEvent;
import dev.aikido.agent_api.collectors.DNSRecordCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.storage.AttackQueue;
import dev.aikido.agent_api.storage.HostnamesStore;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import dev.aikido.agent_api.storage.RedirectNode;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.vulnerabilities.AikidoException;
import dev.aikido.agent_api.vulnerabilities.IncompleteScanException;
import dev.aikido.agent_api.vulnerabilities.Scanner;
import dev.aikido.agent_api.vulnerabilities.Vulnerabilities;
import dev.aikido.agent_api.vulnerabilities.path_traversal.PathTraversalException;
import dev.aikido.agent_api.vulnerabilities.ssrf.SSRFDetector;
import dev.aikido.agent_api.vulnerabilities.ssrf.SSRFException;
import java.io.File;
import java.net.InetAddress;
import java.net.URI;
import java.util.AbstractList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import utils.EmptySampleContextObject;

class ScannerIncompleteInputTest {
    private static final String FILE_NAME = "../fixture.txt";
    private boolean originalBlocking;

    private record RequestBody(List<String> items, String label) {}

    @BeforeEach
    void setUp() {
        originalBlocking = ServiceConfigStore.getConfig().isBlockingEnabled();
        AttackQueue.clear();
    }

    @AfterEach
    void cleanUp() {
        Context.set(null);
        ServiceConfigStore.updateBlocking(originalBlocking);
        AttackQueue.clear();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testIncompleteScanRespectsBlockingMode(boolean blocking) {
        ServiceConfigStore.updateBlocking(blocking);
        Context.set(new EmptySampleContextObject() {
            @Override
            public Object getBody() {
                throw new StackOverflowError("simulated extraction failure");
            }
        });

        if (blocking) {
            AikidoException failure = assertThrows(AikidoException.class, ScannerIncompleteInputTest::scan);
            assertTrue(failure.getMessage().contains("scan could not complete"));
        } else {
            assertDoesNotThrow(ScannerIncompleteInputTest::scan);
        }
    }

    @Test
    void testIncompleteScanBlocksInstrumentedFileOperation() {
        Assumptions.assumeFalse("1".equals(System.getProperty("AIK_INTERNAL_coverage_run")));
        ServiceConfigStore.updateBlocking(true);
        Context.set(new EmptySampleContextObject() {
            @Override
            public Object getBody() {
                throw new IllegalStateException("simulated extraction failure");
            }
        });

        AikidoException failure = assertThrows(AikidoException.class, () -> new File(FILE_NAME));
        assertTrue(failure.getMessage().contains("scan could not complete"));
    }

    @Test
    void testReportsAttackFromPartiallyTraversedFieldInMonitoringMode() throws InterruptedException {
        ServiceConfigStore.updateBlocking(false);
        var context = new EmptySampleContextObject();
        context.setBody(new RequestBody(failingList(FILE_NAME), "sibling"));
        Context.set(context);

        assertDoesNotThrow(ScannerIncompleteInputTest::scan);

        assertEquals(1, AttackQueue.getSize());
        var event = (DetectedAttackEvent) AttackQueue.get();
        assertEquals(".items.[0]", event.attack().path());
        assertFalse(event.attack().blocked());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testReportsAttackAfterReflectedFieldFails(boolean sameSource) throws InterruptedException {
        ServiceConfigStore.updateBlocking(false);
        var context = sameSource ? new EmptySampleContextObject() : new EmptySampleContextObject(FILE_NAME);
        context.setBody(new RequestBody(failingList("ordinary value"), sameSource ? FILE_NAME : "sibling"));
        Context.set(context);

        assertDoesNotThrow(ScannerIncompleteInputTest::scan);

        assertEquals(1, AttackQueue.getSize());
        var event = (DetectedAttackEvent) AttackQueue.get();
        assertEquals(sameSource ? "body" : "query", event.attack().source());
        assertFalse(event.attack().blocked());
    }

    @Test
    void testIncompleteReflectedFieldStillBlocksAcrossAsyncSnapshot() {
        ServiceConfigStore.updateBlocking(true);
        var request = new SpringWebfluxContextObject(
                "POST", "http://localhost/test", null, new HashMap<>(), Map.of(), Map.of());
        request.setBody(new RequestBody(failingList("ordinary value"), "sibling"));
        Context.set(request.copyForAsyncTask());

        AikidoException failure = assertThrows(AikidoException.class, ScannerIncompleteInputTest::scan);
        assertTrue(failure.getMessage().contains("scan could not complete"));
        assertEquals(0, AttackQueue.getSize());
    }

    private static List<String> failingList(String firstValue) {
        return new AbstractList<>() {
            @Override
            public String get(int index) {
                if (index == 0) {
                    return firstValue;
                }
                throw new IllegalStateException("simulated failure while reading a collection");
            }

            @Override
            public int size() {
                return 2;
            }
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testTopLevelBodyFailureDoesNotHideQueryDetection(boolean blocking) throws InterruptedException {
        ServiceConfigStore.updateBlocking(blocking);
        var request = new EmptySampleContextObject(FILE_NAME);
        request.setBody(failingList("ordinary value"));
        Context.set(request);

        if (blocking) {
            assertThrows(PathTraversalException.class, ScannerIncompleteInputTest::scan);
        } else {
            assertDoesNotThrow(ScannerIncompleteInputTest::scan);
        }
        assertEquals(1, AttackQueue.getSize());
        var event = (DetectedAttackEvent) AttackQueue.get();
        assertEquals("query", event.attack().source());
        assertEquals(blocking, event.attack().blocked());
    }

    @ParameterizedTest
    @CsvSource({"app.example, 127.0.0.1", "internal-service, 127.0.0.1", "fixture.example, 8.8.8.8"})
    void testIncompleteInputDoesNotBlockExemptOutboundRequests(String hostname, String address) {
        ServiceConfigStore.updateBlocking(true);
        var request = new EmptySampleContextObject(hostname, "http://app.example/test");
        request.setBehindTrustedProxy(true);
        request.setBody(failingList("ordinary value"));
        Context.set(request);

        assertNull(SSRFDetector.run(hostname, 80, List.of(address), "test"));
    }

    @Test
    void testTopLevelBodyFailureDoesNotHideSsrfRedirectDetection() throws Exception {
        ServiceConfigStore.updateBlocking(true);
        var origin = URI.create("http://origin.example").toURL();
        var target = URI.create("http://internal-service").toURL();
        var request = new EmptySampleContextObject(origin.toString());
        request.setBody(failingList("ordinary value"));
        var start = new RedirectNode(origin);
        new RedirectNode(start, target);
        request.addRedirectNode(start);
        Context.set(request);

        var attack = SSRFDetector.run(target.getHost(), 80, List.of("127.0.0.1"), "test");

        assertNotNull(attack);
        assertEquals("query", attack.source);
        assertEquals(origin.toString(), attack.payload);
    }

    @Test
    void testFailedBodyExtractionIsPreservedAcrossAsyncSnapshot() {
        ServiceConfigStore.updateBlocking(true);
        var request =
                new SpringWebfluxContextObject(
                        "POST", "http://localhost/test", null, new HashMap<>(), Map.of(), Map.of()) {
                    @Override
                    public synchronized Object getBody() {
                        throw new IllegalStateException("simulated extraction failure");
                    }
                };
        Context.set(request.copyForAsyncTask());

        assertThrows(AikidoException.class, ScannerIncompleteInputTest::scan);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testDnsCollectorStillScansQueryAfterAsyncBodyExtractionFails(boolean blocking) throws Exception {
        ServiceConfigStore.updateBlocking(blocking);
        String hostname = "fixture.example";
        var request =
                new SpringWebfluxContextObject(
                        "GET",
                        "http://localhost/test",
                        null,
                        new HashMap<>(),
                        Map.of("url", List.of(hostname)),
                        Map.of()) {
                    @Override
                    public synchronized Object getBody() {
                        throw new IllegalStateException("simulated extraction failure");
                    }
                };
        var snapshot = request.copyForAsyncTask();
        assertTrue(snapshot.didBodyExtractionFail());
        Context.set(snapshot);

        PendingHostnamesStore.add(hostname, 80);
        try {
            InetAddress[] addresses = {InetAddress.getLoopbackAddress()};
            if (blocking) {
                assertThrows(SSRFException.class, () -> DNSRecordCollector.report(hostname, addresses));
            } else {
                assertDoesNotThrow(() -> DNSRecordCollector.report(hostname, addresses));
            }
            assertEquals(1, AttackQueue.getSize());
            var event = (DetectedAttackEvent) AttackQueue.get();
            assertEquals("ssrf", event.attack().kind());
            assertEquals("query", event.attack().source());
            assertEquals(blocking, event.attack().blocked());
        } finally {
            PendingHostnamesStore.getAndRemove(hostname);
            HostnamesStore.clear();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testDnsCollectorHandlesIncompleteScanWithoutHostnameMatch(boolean blocking) {
        ServiceConfigStore.updateBlocking(blocking);
        var request =
                new SpringWebfluxContextObject(
                        "GET", "http://localhost/test", null, new HashMap<>(), Map.of(), Map.of()) {
                    @Override
                    public synchronized Object getBody() {
                        throw new IllegalStateException("simulated extraction failure");
                    }
                };
        Context.set(request.copyForAsyncTask());
        String hostname = "fixture.example";
        PendingHostnamesStore.add(hostname, 80);
        try {
            InetAddress[] addresses = {InetAddress.getLoopbackAddress()};
            if (blocking) {
                assertThrows(IncompleteScanException.class, () -> DNSRecordCollector.report(hostname, addresses));
            } else {
                assertDoesNotThrow(() -> DNSRecordCollector.report(hostname, addresses));
            }
            assertEquals(0, AttackQueue.getSize());
        } finally {
            PendingHostnamesStore.getAndRemove(hostname);
            HostnamesStore.clear();
        }
    }

    private static void scan() {
        Scanner.scanForGivenVulnerability(Vulnerabilities.PATH_TRAVERSAL, "java.io.File", new String[] {FILE_NAME});
    }
}
