package vulnerabilities.ssrf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.aikido.agent_api.vulnerabilities.ssrf.imds.Resolver;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

public class ResolverTest {
    @Test
    void testResolvesToImdsIp_WithTrustedHostname() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("192.168.1.1"); // Non-IMDS IP

        assertNull(Resolver.resolvesToImdsIp(resolvedIps, "metadata.google.internal"));
    }

    @Test
    void testResolvesToImdsIp_WithImdsIp() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("169.254.169.254"); // IMDS IP

        assertEquals("169.254.169.254", Resolver.resolvesToImdsIp(resolvedIps, "example.com"));
    }

    @Test
    void testResolvesToImdsIp_WithIpv4MappedIP() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("::ffff:169.254.169.254"); // IMDS IP

        assertEquals("::ffff:169.254.169.254", Resolver.resolvesToImdsIp(resolvedIps, "example.com"));
    }

    @Test
    void testResolvesToImdsIp_WithIpv4MappedIP2() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("::ffff:100.100.100.200"); // IMDS IP

        assertEquals("::ffff:100.100.100.200", Resolver.resolvesToImdsIp(resolvedIps, "example.com"));
    }

    @Test
    void testDoesntResolveToImdsIp_WithHostnameImdsIp() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("169.254.169.254"); // IMDS IP

        assertNull(Resolver.resolvesToImdsIp(resolvedIps, " 169.254.169.254 "));
    }

    @Test
    void testResolvesToImdsIp_WithMultipleResolvedIps_OneImdsIp() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("192.168.1.1"); // Non-IMDS IP
        resolvedIps.add("fd00:ec2::254"); // IMDS IP

        assertEquals("fd00:ec2::254", Resolver.resolvesToImdsIp(resolvedIps, "example.com"));
    }

    @Test
    void testResolvesToImdsIp_WithNoImdsIp() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("192.168.1.1"); // Non-IMDS IP
        resolvedIps.add("10.0.0.1"); // Another Non-IMDS IP

        assertNull(Resolver.resolvesToImdsIp(resolvedIps, "example.com"));
    }

    @Test
    void testResolvesToImdsIp_WithMultipleResolvedIps_NoImdsIp() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("192.168.1.1"); // Non-IMDS IP
        resolvedIps.add("10.0.0.1"); // Another Non-IMDS IP

        assertNull(Resolver.resolvesToImdsIp(resolvedIps, "example.com"));
    }

    @Test
    void testResolvesToImdsIp_WithMultipleResolvedIps_OnlyTrustedHostname() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("169.254.169.254"); // IMDS IP

        assertNull(Resolver.resolvesToImdsIp(resolvedIps, "metadata.google.internal"));
    }

    @Test
    void testResolvesToImdsIp_TrustedHostnameWithTrailingDot() {
        Set<String> resolvedIps = new HashSet<>();
        resolvedIps.add("169.254.169.254"); // IMDS IP

        assertNull(Resolver.resolvesToImdsIp(resolvedIps, "metadata.google.internal."));
        assertNull(Resolver.resolvesToImdsIp(resolvedIps, "metadata.goog."));
    }

    @Test
    @ResourceLock(Resources.LOCALE)
    void testResolvesToImdsIp_TrustedHostnameWithTurkishDefaultLocale() {
        Locale originalLocale = Locale.getDefault();
        Locale originalDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
        Locale originalFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertNull(Resolver.resolvesToImdsIp(Set.of("169.254.169.254"), "METADATA.GOOGLE.INTERNAL."));
        } finally {
            Locale.setDefault(originalLocale);
            Locale.setDefault(Locale.Category.DISPLAY, originalDisplayLocale);
            Locale.setDefault(Locale.Category.FORMAT, originalFormatLocale);
        }
    }
}
