package collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.background.cloud.api.events.DetectedAttack;
import dev.aikido.agent_api.collectors.DNSRecordCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.storage.AttackQueue;
import dev.aikido.agent_api.storage.Hostnames;
import dev.aikido.agent_api.storage.HostnamesStore;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.service_configuration.Domain;
import dev.aikido.agent_api.vulnerabilities.outbound_blocking.BlockedOutboundException;
import dev.aikido.agent_api.vulnerabilities.ssrf.SSRFException;
import dev.aikido.agent_api.vulnerabilities.ssrf.StoredSSRFException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import org.junit.jupiter.api.*;
import utils.EmptySampleContextObject;

public class DNSRecordCollectorTest {
    InetAddress inetAddress1;
    InetAddress inetAddress2;
    InetAddress imdsAddress1;

    @BeforeEach
    void setup() throws UnknownHostException {
        inetAddress1 = InetAddress.getByName("1.1.1.1");
        inetAddress2 = InetAddress.getByName("127.0.0.1");
        imdsAddress1 = InetAddress.getByName("169.254.169.254");
        AttackQueue.clear();
        HostnamesStore.clear();
        PendingHostnamesStore.clear();
        Context.reset();
    }

    @AfterEach
    public void cleanup() {
        HostnamesStore.clear();
        PendingHostnamesStore.clear();
        Context.reset();
        AttackQueue.clear();
        // Reset domain config
        ServiceConfigStore.updateFromAPIResponse(
                new APIResponse(true, null, 0L, null, null, null, false, List.of(), true, false, List.of(), 0));
    }

    public static class SampleContextObject extends EmptySampleContextObject {
        public SampleContextObject() {
            super();
            this.query.put("search", List.of("example", "dev.aikido:80"));
            this.cookies.put("sessionId", List.of("dev.aikido"));
        }
    }

    @Test
    public void testNoPendingHostnames() {
        // No pending hostnames → port 0 recorded, no SSRF check
        Context.set(new EmptySampleContextObject());
        DNSRecordCollector.report("dev.aikido", new InetAddress[] {inetAddress1, inetAddress2});
        Hostnames.HostnameEntry[] entries = HostnamesStore.getHostnamesAsList();
        assertEquals(1, entries.length);
        assertEquals("dev.aikido", entries[0].getHostname());
        assertEquals(0, entries[0].getPort());
    }

    @Test
    public void testPendingHostnameOtherThanLookedUp() {
        // A pending entry for a different hostname should not affect the looked-up hostname
        PendingHostnamesStore.add("dev.aikido.not", 80);
        Context.set(new EmptySampleContextObject());
        DNSRecordCollector.report("dev.aikido", new InetAddress[] {inetAddress1, inetAddress2});
        Hostnames.HostnameEntry[] entries = HostnamesStore.getHostnamesAsList();
        assertEquals(1, entries.length);
        assertEquals("dev.aikido", entries[0].getHostname());
        assertEquals(0, entries[0].getPort());
    }

    @Test
    public void testSSRFWithPendingHostname() {
        ServiceConfigStore.updateBlocking(true);

        PendingHostnamesStore.add("dev.aikido", 80);
        Context.set(new SampleContextObject());

        Exception exception = assertThrows(SSRFException.class, () -> {
            DNSRecordCollector.report("dev.aikido", new InetAddress[] {inetAddress1, inetAddress2});
        });
        assertEquals("Aikido Zen has blocked a server-side request forgery", exception.getMessage());
    }

    @Test
    public void testHostnameSameWithContextAsAStoredSSRFAttack() {
        ServiceConfigStore.updateBlocking(true);

        Context.set(new SampleContextObject());

        Exception exception = assertThrows(StoredSSRFException.class, () -> {
            DNSRecordCollector.report("dev.aikido", new InetAddress[] {imdsAddress1, inetAddress2});
        });
        assertEquals("Aikido Zen has blocked a stored server-side request forgery", exception.getMessage());

        assertDoesNotThrow(() -> {
            DNSRecordCollector.report("metadata.goog", new InetAddress[] {imdsAddress1, inetAddress2});
            DNSRecordCollector.report("metadata.google.internal", new InetAddress[] {imdsAddress1, inetAddress2});
        });
    }

    @Test
    public void testBlockedDomain() {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                null,
                0L,
                null,
                null,
                null,
                false,
                List.of(new Domain("blocked.example.com", "block")),
                true,
                true,
                List.of(),
                0));
        assertThrows(
                BlockedOutboundException.class,
                () -> DNSRecordCollector.report("blocked.example.com", new InetAddress[] {inetAddress1}));
    }

    @Test
    public void testAllowedDomainNotBlocked() {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                null,
                0L,
                null,
                null,
                null,
                false,
                List.of(new Domain("allowed.example.com", "allow")),
                true,
                true,
                List.of(),
                0));
        assertDoesNotThrow(() -> DNSRecordCollector.report("allowed.example.com", new InetAddress[] {inetAddress1}));
    }

    @Test
    public void testBlockedDomainNotBlockedWhenIpBypassed() {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                null,
                0L,
                null,
                null,
                null,
                false,
                List.of(new Domain("blocked.example.com", "block")),
                true,
                true,
                List.of(),
                0));
        Context.markBypassed();
        assertDoesNotThrow(() -> DNSRecordCollector.report("blocked.example.com", new InetAddress[] {inetAddress1}));
        Hostnames.HostnameEntry[] entries = HostnamesStore.getHostnamesAsList();
        assertEquals(1, entries.length);
        assertEquals("blocked.example.com", entries[0].getHostname());
    }

    @Test
    public void testUnknownDomainBlockedWhenBlockNewOutgoingRequests() {
        ServiceConfigStore.updateFromAPIResponse(
                new APIResponse(true, null, 0L, null, null, null, true, List.of(), true, true, List.of(), 0));
        assertThrows(
                BlockedOutboundException.class,
                () -> DNSRecordCollector.report("unknown.example.com", new InetAddress[] {inetAddress1}));
    }

    @Test
    public void testHostnamesStorePort0WhenNoPendingEntry() {
        Context.set(null);
        DNSRecordCollector.report("dev.aikido", new InetAddress[] {inetAddress1});
        Hostnames.HostnameEntry[] entries = HostnamesStore.getHostnamesAsList();
        assertEquals(1, entries.length);
        assertEquals("dev.aikido", entries[0].getHostname());
        assertEquals(0, entries[0].getPort());
    }

    @Test
    public void testHostnamesStoreUsesPortFromPendingStore() {
        PendingHostnamesStore.add("dev.aikido", 8080);
        Context.set(mock(ContextObject.class));

        DNSRecordCollector.report("dev.aikido", new InetAddress[] {inetAddress1});
        Hostnames.HostnameEntry[] entries = HostnamesStore.getHostnamesAsList();
        assertEquals(1, entries.length);
        assertEquals("dev.aikido", entries[0].getHostname());
        assertEquals(8080, entries[0].getPort());
    }

    @Test
    public void testHostnamesStoreIncrementedForAllPendingPorts() {
        PendingHostnamesStore.add("dev.aikido", 80);
        PendingHostnamesStore.add("dev.aikido", 443);
        Context.set(mock(ContextObject.class));

        DNSRecordCollector.report("dev.aikido", new InetAddress[] {inetAddress1});
        Hostnames.HostnameEntry[] entries = HostnamesStore.getHostnamesAsList();
        assertEquals(2, entries.length);
        assertEquals(80, entries[0].getPort());
        assertEquals(443, entries[1].getPort());
    }

    @Test
    public void testPendingEntryRemovedAfterDNSLookup() {
        PendingHostnamesStore.add("dev.aikido", 8080);
        Context.set(mock(ContextObject.class));

        DNSRecordCollector.report("dev.aikido", new InetAddress[] {inetAddress1});
        // Entry should have been consumed
        assertTrue(PendingHostnamesStore.getPorts("dev.aikido").isEmpty());
    }

    @Test
    public void testSSRFStillRunsWhenPendingPortIsZero() {
        ServiceConfigStore.updateBlocking(true);

        PendingHostnamesStore.add("dev.aikido", 0);
        Context.set(new SampleContextObject());

        Exception exception = assertThrows(SSRFException.class, () -> {
            DNSRecordCollector.report("dev.aikido", new InetAddress[] {inetAddress1, inetAddress2});
        });
        assertEquals("Aikido Zen has blocked a server-side request forgery", exception.getMessage());
    }

    @Test
    public void testPrivateIpLiteralWithNoPendingPortNotRecorded() {
        Context.set(null);
        DNSRecordCollector.report("10.20.11.143", new InetAddress[] {inetAddress2});
        assertEquals(0, HostnamesStore.getHostnamesAsList().length);
    }

    @Test
    public void testPrivateIpLiteralWithNoPendingPortNotRecordedOrBlockedInLockdown() {
        ServiceConfigStore.updateFromAPIResponse(
                new APIResponse(true, null, 0L, null, null, null, true, List.of(), true, true, List.of(), 0));
        Context.set(null);
        assertDoesNotThrow(() -> DNSRecordCollector.report("10.20.11.143", new InetAddress[] {inetAddress2}));
        assertEquals(0, HostnamesStore.getHostnamesAsList().length);
    }

    @Test
    public void testPrivateIpLiteralWithPendingPortStillRecordedButNotBlockedInLockdown() {
        ServiceConfigStore.updateFromAPIResponse(
                new APIResponse(true, null, 0L, null, null, null, true, List.of(), true, true, List.of(), 0));
        PendingHostnamesStore.add("10.20.11.143", 443);
        Context.set(mock(ContextObject.class));

        assertDoesNotThrow(() -> DNSRecordCollector.report("10.20.11.143", new InetAddress[] {inetAddress2}));
        Hostnames.HostnameEntry[] entries = HostnamesStore.getHostnamesAsList();
        assertEquals(1, entries.length);
        assertEquals(443, entries[0].getPort());
    }

    @Test
    public void testSsrfStillDetectedForPrivateIpLiteralWithPendingPort() {
        ServiceConfigStore.updateBlocking(true);
        PendingHostnamesStore.add("169.254.169.254", 80);
        Context.set(new EmptySampleContextObject("http://169.254.169.254:80/latest/meta-data/"));

        Exception exception = assertThrows(
                SSRFException.class,
                () -> DNSRecordCollector.report("169.254.169.254", new InetAddress[] {imdsAddress1}));
        assertEquals("Aikido Zen has blocked a server-side request forgery", exception.getMessage());
    }

    @Test
    public void testNamedHostnameResolvingToPrivateIpWithNoPendingPortStillRecorded() {
        Context.set(null);
        DNSRecordCollector.report("internal-service.local", new InetAddress[] {inetAddress2});
        Hostnames.HostnameEntry[] entries = HostnamesStore.getHostnamesAsList();
        assertEquals(1, entries.length);
        assertEquals("internal-service.local", entries[0].getHostname());
    }

    @Test
    public void testPublicIpLiteralWithNoPendingPortNotRecorded() {
        Context.set(null);
        DNSRecordCollector.report("8.8.8.8", new InetAddress[] {inetAddress1});
        assertEquals(0, HostnamesStore.getHostnamesAsList().length);
    }

    @Test
    public void testPublicIpv6LiteralWithNoPendingPortNotRecorded() {
        Context.set(null);
        DNSRecordCollector.report("2606:4700:4700::1111", new InetAddress[] {inetAddress1});
        assertEquals(0, HostnamesStore.getHostnamesAsList().length);
    }

    @Test
    public void testPublicIpLiteralWithPendingPortStillRecorded() {
        PendingHostnamesStore.add("8.8.8.8", 443);
        Context.set(mock(ContextObject.class));
        DNSRecordCollector.report("8.8.8.8", new InetAddress[] {inetAddress1});
        Hostnames.HostnameEntry[] entries = HostnamesStore.getHostnamesAsList();
        assertEquals(1, entries.length);
        assertEquals(443, entries[0].getPort());
    }

    @Test
    public void testPublicIpLiteralWithNoPendingPortNotRecordedOrBlockedInLockdown() {
        ServiceConfigStore.updateFromAPIResponse(
                new APIResponse(true, null, 0L, null, null, null, true, List.of(), true, true, List.of(), 0));
        Context.set(null);
        assertDoesNotThrow(() -> DNSRecordCollector.report("8.8.8.8", new InetAddress[] {inetAddress1}));
        assertEquals(0, HostnamesStore.getHostnamesAsList().length);
    }

    @Test
    public void testStoredSSRFWithNoContext() throws InterruptedException {
        ServiceConfigStore.updateBlocking(true);

        Context.set(null);

        Exception exception = assertThrows(StoredSSRFException.class, () -> {
            DNSRecordCollector.report("dev.aikido", new InetAddress[] {imdsAddress1, inetAddress2});
        });
        DetectedAttack.DetectedAttackEvent event = (DetectedAttack.DetectedAttackEvent) AttackQueue.get();
        assertEquals("stored_ssrf", event.attack().kind());
        assertNull(event.request());

        assertEquals("Aikido Zen has blocked a stored server-side request forgery", exception.getMessage());

        assertDoesNotThrow(() -> {
            DNSRecordCollector.report("metadata.goog", new InetAddress[] {imdsAddress1, inetAddress2});
            DNSRecordCollector.report("metadata.google.internal", new InetAddress[] {imdsAddress1, inetAddress2});
        });
    }
}
