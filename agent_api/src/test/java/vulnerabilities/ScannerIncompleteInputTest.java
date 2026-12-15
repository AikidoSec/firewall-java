package vulnerabilities;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.background.cloud.api.events.DetectedAttack.DetectedAttackEvent;
import dev.aikido.agent_api.collectors.DNSRecordCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.storage.AttackQueue;
import dev.aikido.agent_api.storage.HostnamesStore;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import dev.aikido.agent_api.storage.RedirectNode;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import dev.aikido.agent_api.vulnerabilities.IncompleteScanException;
import dev.aikido.agent_api.vulnerabilities.Scanner;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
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
import java.util.concurrent.atomic.AtomicInteger;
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
    void testOverflowReadingBodyRespectsBlockingMode(boolean blocking) {
        ServiceConfigStore.updateBlocking(blocking);
        Context.set(new EmptySampleContextObject() {
            @Override
            public Object getBody() {
                throw new StackOverflowError("simulated extraction failure");
            }
        });

        if (blocking) {
            assertThrows(IncompleteScanException.class, ScannerIncompleteInputTest::scan);
        } else {
            assertDoesNotThrow(ScannerIncompleteInputTest::scan);
        }
        assertEquals(0, AttackQueue.getSize());
    }

    @Test
    void testIncompleteScanAllowsInstrumentedFileOperation() {
        Assumptions.assumeFalse("1".equals(System.getProperty("AIK_INTERNAL_coverage_run")));
        ServiceConfigStore.updateBlocking(true);
        Context.set(new EmptySampleContextObject() {
            @Override
            public Object getBody() {
                throw new IllegalStateException("simulated extraction failure");
            }
        });

        assertDoesNotThrow(() -> new File(FILE_NAME));
        assertEquals(0, AttackQueue.getSize());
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testAsyncSnapshotKeepsPartialBodyStrings(boolean webflux) {
        ServiceConfigStore.updateBlocking(true);
        if (webflux) {
            var request = new SpringWebfluxContextObject(
                    "POST", "http://localhost/test", null, new HashMap<>(), Map.of(), Map.of());
            request.setBody(failingList(FILE_NAME, ScannerIncompleteInputTest::stackOverflow));
            Context.set(request.copyForAsyncTask());
        } else {
            var request = new SpringMVCContextObject(
                    "POST",
                    new StringBuffer("http://localhost/test"),
                    null,
                    Map.of(),
                    new HashMap<>(),
                    new HashMap<>(),
                    null);
            request.setBody(failingList(FILE_NAME, ScannerIncompleteInputTest::stackOverflow));
            Context.set(request.copyForAsyncTask());
        }

        assertThrows(PathTraversalException.class, ScannerIncompleteInputTest::scan);
        assertThrows(IncompleteScanException.class, ScannerIncompleteInputTest::scanUnrelatedFile);
    }

    private static List<String> failingList(String firstValue) {
        return failingList(firstValue, () -> {});
    }

    private static List<String> failingList(String firstValue, Runnable onFailure) {
        return new AbstractList<>() {
            @Override
            public String get(int index) {
                if (index == 0) {
                    return firstValue;
                }
                onFailure.run();
                throw new IllegalStateException("simulated failure while reading a collection");
            }

            @Override
            public int size() {
                return 2;
            }
        };
    }

    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void testPartialRootCollectionIsScannedAndOnlyRetriedAfterOverflow(boolean blocking, boolean overflow)
            throws InterruptedException {
        ServiceConfigStore.updateBlocking(blocking);
        var failures = new AtomicInteger();
        var request = new EmptySampleContextObject();
        request.setBody(failingList(FILE_NAME, () -> {
            failures.incrementAndGet();
            if (overflow) {
                stackOverflow();
            }
        }));
        Context.set(request);

        if (blocking && overflow) {
            assertThrows(IncompleteScanException.class, ScannerIncompleteInputTest::scanUnrelatedFile);
        } else {
            assertDoesNotThrow(ScannerIncompleteInputTest::scanUnrelatedFile);
        }
        assertEquals(0, AttackQueue.getSize());
        if (blocking) {
            assertThrows(PathTraversalException.class, ScannerIncompleteInputTest::scan);
        } else {
            assertDoesNotThrow(ScannerIncompleteInputTest::scan);
        }
        assertEquals(overflow ? 2 : 1, failures.get());
        assertEquals(1, AttackQueue.getSize());
        var event = (DetectedAttackEvent) AttackQueue.get();
        assertEquals("body", event.attack().source());
        assertEquals(".[0]", event.attack().path());
        assertEquals(blocking, event.attack().blocked());

        request.setBody(List.of("replacement"));
        assertDoesNotThrow(ScannerIncompleteInputTest::scan);
        assertEquals(0, AttackQueue.getSize());
    }

    @Test
    void testOverflowIsRetriedAtNextSinkWithoutChangingBody() {
        ServiceConfigStore.updateBlocking(true);
        var reads = new AtomicInteger();
        Context.set(new EmptySampleContextObject() {
            @Override
            public Object getBody() {
                if (reads.incrementAndGet() == 1) {
                    stackOverflow();
                }
                return List.of(FILE_NAME);
            }
        });

        assertThrows(IncompleteScanException.class, ScannerIncompleteInputTest::scanUnrelatedFile);
        assertDoesNotThrow(ScannerIncompleteInputTest::scanUnrelatedFile);
        assertThrows(PathTraversalException.class, ScannerIncompleteInputTest::scan);
        assertEquals(2, reads.get());
    }

    @Test
    void testDnsLookupWithMultiplePortsRetriesOnlyOnNextLookup() {
        ServiceConfigStore.updateBlocking(true);
        String hostname = "fixture.example";
        var reads = new AtomicInteger();
        Context.set(new EmptySampleContextObject() {
            @Override
            public Object getBody() {
                if (reads.incrementAndGet() == 1) {
                    stackOverflow();
                }
                return List.of("ordinary value");
            }
        });

        InetAddress[] addresses = {InetAddress.getLoopbackAddress()};
        try {
            PendingHostnamesStore.add(hostname, 80);
            PendingHostnamesStore.add(hostname, 443);
            assertThrows(IncompleteScanException.class, () -> DNSRecordCollector.report(hostname, addresses));
            assertEquals(1, reads.get());

            PendingHostnamesStore.add(hostname, 80);
            assertDoesNotThrow(() -> DNSRecordCollector.report(hostname, addresses));
            assertEquals(2, reads.get());
            assertEquals(0, AttackQueue.getSize());
        } finally {
            PendingHostnamesStore.getAndRemove(hostname);
            HostnamesStore.clear();
        }
    }

    @Test
    void testNestedScanSkipsInProgressSourceAndScansQuery() throws InterruptedException {
        ServiceConfigStore.updateBlocking(false);
        var request = new EmptySampleContextObject(FILE_NAME);
        Context.set(request);
        var attempts = new AtomicInteger();
        request.setBody(failingList("body value", () -> {
            if (attempts.incrementAndGet() == 1) {
                scan();
            }
        }));

        var sources = new StringsFromContext(request).getAll();

        assertEquals(1, attempts.get());
        assertEquals(Map.of("body value", ".[0]"), sources.get("body"));
        assertEquals(1, AttackQueue.getSize());
        var event = (DetectedAttackEvent) AttackQueue.get();
        assertEquals("query", event.attack().source());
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testReportsDeepNestingOnceAcrossAsyncSnapshots(boolean blocking) throws InterruptedException {
        ServiceConfigStore.updateBlocking(blocking);
        var attackCounts = StatisticsStore.getStatsRecord().requests().attacksDetected();
        var request = new SpringWebfluxContextObject(
                "POST", "http://localhost/test", null, new HashMap<>(), Map.of(), Map.of());
        request.setBody(Map.of("nested", deepValue()));
        Context.set(request.copyForAsyncTask());
        assertDoesNotThrow(ScannerIncompleteInputTest::scan);
        Context.set(request);
        assertDoesNotThrow(ScannerIncompleteInputTest::scan);

        assertEquals(1, AttackQueue.getSize());
        var event = (DetectedAttackEvent) AttackQueue.get();
        assertEquals("suspicious_payload", event.attack().kind());
        assertEquals("body", event.attack().source());
        assertEquals(
                Map.of("type", "deep_nesting", "isBeta", "true", "maxDepth", "256"),
                event.attack().metadata());
        assertFalse(event.attack().blocked());
        assertEquals(attackCounts, StatisticsStore.getStatsRecord().requests().attacksDetected());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testDnsCollectorPrefersQueryDetectionAfterAsyncBodyStackOverflow(boolean blocking) throws Exception {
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
                        throw new StackOverflowError("simulated extraction failure");
                    }
                };
        Context.set(request.copyForAsyncTask());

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
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void testDnsCollectorHandlesIncompleteScanWithoutHostnameMatch(boolean blocking, boolean overflow) {
        ServiceConfigStore.updateBlocking(blocking);
        var request =
                new SpringWebfluxContextObject(
                        "GET", "http://localhost/test", null, new HashMap<>(), Map.of(), Map.of()) {
                    @Override
                    public synchronized Object getBody() {
                        if (overflow) {
                            stackOverflow();
                        }
                        throw new IllegalStateException("simulated extraction failure");
                    }
                };
        Context.set(request.copyForAsyncTask());
        String hostname = "fixture.example";
        PendingHostnamesStore.add(hostname, 80);
        try {
            InetAddress[] addresses = {InetAddress.getLoopbackAddress()};
            if (blocking && overflow) {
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

    @Test
    void testDnsCollectorReportsDeepNestingWithoutBlockingOrReportingTwice() throws InterruptedException {
        ServiceConfigStore.updateBlocking(true);
        var request = new EmptySampleContextObject();
        request.setBody(Map.of("nested", deepValue()));
        Context.set(request);
        String hostname = "fixture.example";
        PendingHostnamesStore.add(hostname, 80);
        try {
            InetAddress[] addresses = {InetAddress.getLoopbackAddress()};
            assertDoesNotThrow(() -> DNSRecordCollector.report(hostname, addresses));
            assertDoesNotThrow(ScannerIncompleteInputTest::scan);
            assertEquals(1, AttackQueue.getSize());
            var event = (DetectedAttackEvent) AttackQueue.get();
            assertEquals("suspicious_payload", event.attack().kind());
            assertEquals("deep_nesting", event.attack().metadata().get("type"));
            assertFalse(event.attack().blocked());
        } finally {
            PendingHostnamesStore.getAndRemove(hostname);
            HostnamesStore.clear();
        }
    }

    @Test
    void testReportsDeepNestingAndStillBlocksDetectedAttack() {
        ServiceConfigStore.updateBlocking(true);
        var context = new EmptySampleContextObject();
        context.setBody(Map.of("nested", deepValue(), "fileName", FILE_NAME));
        Context.set(context);

        assertThrows(PathTraversalException.class, ScannerIncompleteInputTest::scan);
        assertEquals(2, AttackQueue.getSize());
    }

    private static Object deepValue() {
        Object value = "sample";
        for (int i = 0; i < StringExtractor.MAX_TRAVERSAL_DEPTH; i++) {
            value = List.of(value);
        }
        return value;
    }

    private static void scan() {
        Scanner.scanForGivenVulnerability(Vulnerabilities.PATH_TRAVERSAL, "java.io.File", new String[] {FILE_NAME});
    }

    private static void scanUnrelatedFile() {
        Scanner.scanForGivenVulnerability(
                Vulnerabilities.PATH_TRAVERSAL, "java.io.File", new String[] {"../unrelated.txt"});
    }

    private static void stackOverflow() {
        throw new StackOverflowError("simulated extraction failure");
    }
}
