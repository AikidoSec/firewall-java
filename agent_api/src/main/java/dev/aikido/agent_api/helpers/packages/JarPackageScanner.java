package dev.aikido.agent_api.helpers.packages;

import dev.aikido.agent_api.helpers.Hashing;
import dev.aikido.agent_api.storage.RuntimePackage;
import dev.aikido.agent_api.storage.RuntimePackagesStore;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.regex.Pattern;

public final class JarPackageScanner {
    private static final int MAX_METADATA_BYTES = 1024 * 1024;
    private static final int MAX_COORDINATE_BYTES = 255;
    private static final Pattern MAVEN_PACKAGE_NAME = Pattern.compile("[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+");
    private static final JarScanResult EMPTY_RESULT = new JarScanResult(List.of(), null);

    private JarPackageScanner() {}

    public static JarScanResult scan(String classResourceUrl, long requiredAt) {
        return scan(classResourceUrl, requiredAt, false);
    }

    public static JarScanResult scan(String classResourceUrl, long requiredAt, boolean mainJar) {
        return scan(classResourceUrl, requiredAt, mainJar, null);
    }

    static JarScanResult scan(String classResourceUrl, long requiredAt, String launchJarKey) {
        return scan(classResourceUrl, requiredAt, false, launchJarKey);
    }

    private static JarScanResult scan(String classResourceUrl, long requiredAt, boolean mainJar, String launchJarKey) {
        try {
            JarLocation location = JarLocation.parse(classResourceUrl);
            if (location == null) {
                return EMPTY_RESULT;
            }
            try (JarFile outerJar = new JarFile(location.outerJar().toFile(), false)) {
                if (location.nestedEntry() == null) {
                    return scanOuterJar(
                            outerJar, location.outerJar(), requiredAt, mainJar || location.isSameJar(launchJarKey));
                }
                JarEntry nestedJar = outerJar.getJarEntry(location.nestedEntry());
                if (nestedJar == null || nestedJar.isDirectory()) {
                    return EMPTY_RESULT;
                }
                try (var input = new BufferedInputStream(outerJar.getInputStream(nestedJar))) {
                    return scanNestedJar(input, requiredAt);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            return EMPTY_RESULT;
        }
    }

    public record JarScanResult(List<RuntimePackage> packages, String sha1) {}

    static boolean isLaunchJar(String classResourceUrl, String launchJarKey) {
        if (launchJarKey == null) {
            return false;
        }
        JarLocation location = JarLocation.parse(classResourceUrl);
        return location != null && location.nestedEntry() == null && location.isSameJar(launchJarKey);
    }

    public static String getJarLocationKey(String classResourceUrl) {
        try {
            JarLocation location = JarLocation.parse(classResourceUrl);
            if (location == null) {
                return null;
            }
            return location.getKey();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static JarScanResult scanOuterJar(JarFile jar, Path path, long requiredAt, boolean mainJar)
            throws IOException {
        var manifest = jar.getManifest();
        Attributes attributes = manifest == null ? null : manifest.getMainAttributes();
        if (attributes != null && attributes.getValue("Spring-Boot-Classes") != null) {
            // The launcher is loaded from the outer archive, whose Maven metadata describes the app itself.
            return EMPTY_RESULT;
        }

        Map<String, RuntimePackage> packages = new LinkedHashMap<>();
        var entries = jar.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            String name = entry.getName();
            // App layout markers can appear after the metadata entries. Keep checking after
            // the cap so we don't report the application's own coordinates as dependencies.
            if (name.startsWith("BOOT-INF/") || name.startsWith("WEB-INF/classes/")) {
                return EMPTY_RESULT;
            }
            if (packages.size() >= RuntimePackagesStore.MAX_PACKAGES || entry.isDirectory() || !isPomProperties(name)) {
                continue;
            }
            try (InputStream input = jar.getInputStream(entry)) {
                RuntimePackage pkg = readMavenPackage(input, requiredAt);
                if (pkg == null) {
                    continue;
                }
                if (mainJar && matchesMavenJarName(path, pkg)) {
                    continue;
                }
                addMavenPackage(packages, pkg);
            }
        }
        if (!packages.isEmpty()) {
            return new JarScanResult(new ArrayList<>(packages.values()), null);
        }
        if (mainJar) {
            return EMPTY_RESULT;
        }
        if (!JarLocation.hasExtension(path.getFileName().toString(), ".jar")) {
            return EMPTY_RESULT;
        }
        try (InputStream input = Files.newInputStream(path)) {
            return new JarScanResult(List.of(), Hashing.sha1(input));
        }
    }

    private static boolean matchesMavenJarName(Path path, RuntimePackage pkg) {
        // A shaded JAR can contain only a dependency's descriptor. Match the conventional
        // Maven filename before treating a descriptor as belonging to the application.
        String artifactId = pkg.name().substring(pkg.name().indexOf(':') + 1);
        return path.getFileName().toString().equals(artifactId + "-" + pkg.version() + ".jar");
    }

    private static JarScanResult scanNestedJar(BufferedInputStream input, long requiredAt) throws IOException {
        input.mark(Integer.BYTES);
        byte[] signature = input.readNBytes(Integer.BYTES);
        input.reset();
        // A nested entry must start with a ZIP local header or the end record of an empty ZIP.
        if (!Arrays.equals(signature, new byte[] {'P', 'K', 3, 4})
                && !Arrays.equals(signature, new byte[] {'P', 'K', 5, 6})) {
            return EMPTY_RESULT;
        }

        Map<String, RuntimePackage> packages = new LinkedHashMap<>();
        var digest = Hashing.sha1Digest();
        var digestInput = new DigestInputStream(input, digest);
        try (JarInputStream jar = new JarInputStream(digestInput, false)) {
            JarEntry entry;
            while (packages.size() < RuntimePackagesStore.MAX_PACKAGES && (entry = jar.getNextJarEntry()) != null) {
                if (entry.isDirectory() || !isPomProperties(entry.getName())) {
                    continue;
                }
                RuntimePackage pkg = readMavenPackage(jar, requiredAt);
                if (pkg != null) {
                    addMavenPackage(packages, pkg);
                }
            }
            if (!packages.isEmpty()) {
                return new JarScanResult(new ArrayList<>(packages.values()), null);
            }
            // JarInputStream stops at the central directory; hash the rest of the original archive too.
            digestInput.transferTo(OutputStream.nullOutputStream());
            return new JarScanResult(List.of(), Hashing.toHex(digest.digest()));
        }
    }

    private static boolean isPomProperties(String name) {
        return name.startsWith("META-INF/maven/") && name.endsWith("/pom.properties");
    }

    private static void addMavenPackage(Map<String, RuntimePackage> packages, RuntimePackage pkg) {
        packages.putIfAbsent(pkg.name() + '\0' + pkg.version(), pkg);
    }

    private static RuntimePackage readMavenPackage(InputStream input, long requiredAt) throws IOException {
        byte[] metadata = input.readNBytes(MAX_METADATA_BYTES + 1);
        if (metadata.length > MAX_METADATA_BYTES) {
            return null;
        }
        Properties properties = new Properties();
        try {
            properties.load(new ByteArrayInputStream(metadata));
        } catch (IllegalArgumentException ignored) {
            // Invalid property escapes make this descriptor unusable.
            return null;
        }
        String groupId = clean(properties.getProperty("groupId"));
        String artifactId = clean(properties.getProperty("artifactId"));
        String version = clean(properties.getProperty("version"));
        if (groupId == null || artifactId == null || version == null) {
            return null;
        }
        String packageName = groupId + ":" + artifactId;
        if (packageName.length() > MAX_COORDINATE_BYTES
                || !MAVEN_PACKAGE_NAME.matcher(packageName).matches()
                || version.length() > MAX_COORDINATE_BYTES
                || version.indexOf('\0') >= 0
                || version.getBytes(StandardCharsets.UTF_8).length > MAX_COORDINATE_BYTES) {
            return null;
        }
        return new RuntimePackage(packageName, version, requiredAt);
    }

    private static String clean(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private record JarLocation(Path outerJar, String nestedEntry) {
        private boolean isSameJar(String launchJarKey) {
            if (launchJarKey == null) {
                return false;
            }
            if (getKey().equals(launchJarKey)) {
                return true;
            }
            try {
                return Files.isSameFile(outerJar, Path.of(launchJarKey));
            } catch (IOException | RuntimeException ignored) {
                // File identity may be unavailable for a removed or inaccessible launch path.
                return false;
            }
        }

        private static JarLocation parse(String url) {
            if (url == null) {
                return null;
            }
            boolean jarUrl = url.startsWith("jar:");
            String value = jarUrl ? url.substring(4) : url;
            boolean bootNested = value.startsWith("nested:");
            if (bootNested) {
                value = value.substring(7);
            } else if (!value.startsWith("file:")) {
                return null;
            }
            int separator = -1;
            if (bootNested) {
                separator = value.indexOf("/!");
            } else if (jarUrl) {
                separator = value.indexOf("!/");
            }
            String outerUrl = separator < 0 ? value : value.substring(0, separator);
            Path outerJar = Path.of(URI.create(bootNested ? "file:" + outerUrl : outerUrl));
            String filename =
                    outerJar.getFileName() == null ? "" : outerJar.getFileName().toString();
            if (!hasExtension(filename, ".jar") && !hasExtension(filename, ".war")) {
                return null;
            }
            if (separator < 0 || separator + 2 == value.length()) {
                return bootNested ? null : new JarLocation(outerJar, null);
            }
            String nestedEntry = value.substring(separator + 2);
            int nestedEnd = nestedEntry.indexOf("!/");
            if (nestedEnd >= 0) {
                nestedEntry = nestedEntry.substring(0, nestedEnd);
            }
            // Decode URL escapes but keep literal '+' characters in archive entry names.
            nestedEntry = URLDecoder.decode(nestedEntry.replace("+", "%2B"), StandardCharsets.UTF_8);
            // Internal directories such as BOOT-INF/classes contain the app's own classes.
            return hasExtension(nestedEntry, ".jar") ? new JarLocation(outerJar, nestedEntry) : null;
        }

        private static boolean hasExtension(String name, String extension) {
            return name.toLowerCase(Locale.ROOT).endsWith(extension);
        }

        private String getKey() {
            String key = outerJar.toAbsolutePath().normalize().toString();
            if (nestedEntry != null) {
                key += "!/" + nestedEntry;
            }
            return key;
        }
    }
}
