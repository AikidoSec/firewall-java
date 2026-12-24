package dev.aikido.agent_api.helpers.patterns;

import inet.ipaddr.IPAddressString;
import inet.ipaddr.IPAddressStringParameters;
import java.util.regex.Pattern;

public final class LooksLikeValidIpAddress {
    private LooksLikeValidIpAddress() {}

    private static final String IPV4_OCTET = "0*(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
    private static final Pattern IPV4_PATTERN = Pattern.compile(IPV4_OCTET + "(?:\\." + IPV4_OCTET + "){3}");
    private static final Pattern IPV6_HEX_AND_COLONS = Pattern.compile("[0-9a-fA-F:]+");
    private static final Pattern IPV6_ZONE_PATTERN = Pattern.compile("[0-9A-Za-z_.~:-]+");
    private static final IPAddressStringParameters IPV6_PARAMETERS = new IPAddressStringParameters.Builder()
            .getIPv6AddressParametersBuilder()
            .allowBinary(false)
            .allowUnlimitedLeadingZeros(true)
            .allow_mixed_inet_aton(false)
            .getEmbeddedIPv4AddressParametersBuilder()
            .allowLeadingZeros(true)
            .allowUnlimitedLeadingZeros(true)
            .getEmbeddedIPv4AddressParentBuilder()
            .getParentBuilder()
            .toParams();

    private static boolean isValidIPv4(String ip) {
        // Match the JDK's length limit while requiring all four octets to avoid classifying versions as IPs.
        return ip.length() <= 15 && IPV4_PATTERN.matcher(ip).matches();
    }

    private static boolean isValidIPv6(String segment) {
        if (segment.indexOf(':') < 0) {
            return false;
        }
        String ip = segment;
        if (segment.startsWith("[") && segment.endsWith("]")) {
            ip = segment.substring(1, segment.length() - 1);
        }

        int zoneSeparator = ip.indexOf('%');
        if (zoneSeparator >= 0) {
            if (!IPV6_ZONE_PATTERN.matcher(ip.substring(zoneSeparator + 1)).matches()) {
                return false;
            }
            // Classify the literal without looking up a network interface on the host.
            ip = ip.substring(0, zoneSeparator);
        }

        String hexPart = ip;
        if (ip.indexOf('.') >= 0) {
            int tailStart = ip.lastIndexOf(':') + 1;
            if (!isValidIPv4(ip.substring(tailStart))) {
                return false;
            }
            hexPart = ip.substring(0, tailStart);
        }
        return IPV6_HEX_AND_COLONS.matcher(hexPart).matches() && new IPAddressString(ip, IPV6_PARAMETERS).isIPv6();
    }

    public static boolean isValidIpAddress(String segment) {
        return isValidIPv4(segment) || isValidIPv6(segment);
    }
}
