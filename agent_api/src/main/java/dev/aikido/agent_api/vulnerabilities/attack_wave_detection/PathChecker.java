package dev.aikido.agent_api.vulnerabilities.attack_wave_detection;

import static dev.aikido.agent_api.helpers.ArrayHelpers.containsIgnoreCase;
import static dev.aikido.agent_api.helpers.url.UrlParser.tryParseUrlPath;
import static dev.aikido.agent_api.vulnerabilities.attack_wave_detection.Paths.*;

import dev.aikido.agent_api.helpers.ArrayHelpers;
import java.util.Locale;
import java.util.Set;

public final class PathChecker {
    private PathChecker() {}

    // Applications can serve these extensions legitimately, especially JSP in Java apps.
    private static final Set<String> NOT_FOUND_EXTENSIONS =
            Set.of("php", "php3", "php4", "php5", "phtml", "java", "jsp", "jspx");

    public static boolean isWebScanPath(String path, int statusCode) {
        return isWebScanPath(path, statusCode, null);
    }

    static boolean isWebScanPath(String path, int statusCode, String requestUrl) {
        String normalized = path.toLowerCase(Locale.ROOT);
        String[] segments = normalized.split("/");
        String filename = ArrayHelpers.lastElement(segments);

        if (filename != null) {
            if (containsIgnoreCase(FILE_NAMES, filename)) {
                return true;
            }
            // Check file extension
            int dotIndex = filename.lastIndexOf('.');
            if (dotIndex != -1) {
                String ext = filename.substring(dotIndex + 1);
                if (containsIgnoreCase(FILE_EXTENSIONS, ext)) {
                    return true;
                }
                if (statusCode == 404 && NOT_FOUND_EXTENSIONS.contains(ext)) {
                    return true;
                }
            }
        }

        for (int i = 0; i < segments.length - 1; i++) {
            if (containsIgnoreCase(DIRECTORY_NAMES, segments[i])) {
                return true;
            }
        }

        if (filename == null || !containsIgnoreCase(DIRECTORY_NAMES, filename)) {
            return false;
        }

        // Route normalization drops trailing slashes. Only consult the URL for a potential directory match.
        String requestPath = requestUrl == null ? path : tryParseUrlPath(requestUrl);
        return requestPath != null && requestPath.endsWith("/");
    }
}
