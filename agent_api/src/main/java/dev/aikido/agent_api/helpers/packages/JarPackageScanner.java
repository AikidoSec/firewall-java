package dev.aikido.agent_api.helpers.packages;

import dev.aikido.agent_api.storage.RuntimePackage;
import dev.aikido.agent_api.storage.RuntimePackagesStore;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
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

    private JarPackageScanner() {}

    public static List<RuntimePackage> findMavenPackages(String classResourceUrl, long requiredAt) {
        return findMavenPackages(classResourceUrl, requiredAt, false);
    }

    /**
     * When {@code mainJar} is set and the jar only describes a single artifact, that artifact is the
     * application itself and nothing is returned. A main jar with several descriptors is a shaded jar
     * that bundles its dependencies, so all of them are kept.
     */
    public static List<RuntimePackage> findMavenPackages(String classResourceUrl, long requiredAt, boolean mainJar) {
        List<RuntimePackage> packages = scan(classResourceUrl, requiredAt);
        if (mainJar && packages.size() == 1) {
            return List.of();
        }
        return packages;
    }

    private static List<RuntimePackage> scan(String classResourceUrl, long requiredAt) {
        try {
            JarLocation location = JarLocation.parse(classResourceUrl);
            if (location == null) {
                return List.of();
            }
            try (JarFile outerJar = new JarFile(location.outerJar().toFile(), false)) {
                if (location.nestedEntry() == null) {
                    return findMavenPackages(outerJar, requiredAt);
                }
                JarEntry nestedJar = outerJar.getJarEntry(location.nestedEntry());
                if (nestedJar == null) {
                    return List.of();
                }
                try (InputStream input = new BufferedInputStream(outerJar.getInputStream(nestedJar))) {
                    return findMavenPackages(input, requiredAt);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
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

    private static List<RuntimePackage> findMavenPackages(JarFile jar, long requiredAt) throws IOException {
        var manifest = jar.getManifest();
        Attributes attributes = manifest == null ? null : manifest.getMainAttributes();
        if (attributes != null && attributes.getValue("Spring-Boot-Classes") != null) {
            // The launcher is loaded from the outer archive, whose Maven metadata describes the app itself.
            return List.of();
        }

        Map<String, RuntimePackage> packages = new LinkedHashMap<>();
        var entries = jar.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            String name = entry.getName();
            // App layout markers can appear after the metadata entries. Keep checking after
            // the cap so we don't report the application's own coordinates as dependencies.
            if (name.startsWith("BOOT-INF/") || name.startsWith("WEB-INF/classes/")) {
                return List.of();
            }
            if (packages.size() >= RuntimePackagesStore.MAX_PACKAGES || entry.isDirectory() || !isPomProperties(name)) {
                continue;
            }
            try (InputStream input = jar.getInputStream(entry)) {
                addMavenPackage(input, requiredAt, packages);
            }
        }
        return new ArrayList<>(packages.values());
    }

    private static List<RuntimePackage> findMavenPackages(InputStream input, long requiredAt) throws IOException {
        Map<String, RuntimePackage> packages = new LinkedHashMap<>();

        try (JarInputStream jar = new JarInputStream(input, false)) {
            JarEntry entry;
            while (packages.size() < RuntimePackagesStore.MAX_PACKAGES && (entry = jar.getNextJarEntry()) != null) {
                if (entry.isDirectory() || !isPomProperties(entry.getName())) {
                    continue;
                }
                addMavenPackage(jar, requiredAt, packages);
            }
        }

        return new ArrayList<>(packages.values());
    }

    private static boolean isPomProperties(String name) {
        return name.startsWith("META-INF/maven/") && name.endsWith("/pom.properties");
    }

    private static void addMavenPackage(InputStream input, long requiredAt, Map<String, RuntimePackage> packages)
            throws IOException {
        byte[] metadata = input.readNBytes(MAX_METADATA_BYTES + 1);
        if (metadata.length > MAX_METADATA_BYTES) {
            return;
        }
        Properties properties = new Properties();
        try {
            properties.load(new ByteArrayInputStream(metadata));
        } catch (IllegalArgumentException ignored) {
            return;
        }
        String groupId = clean(properties.getProperty("groupId"));
        String artifactId = clean(properties.getProperty("artifactId"));
        String version = clean(properties.getProperty("version"));
        if (groupId == null || artifactId == null || version == null) {
            return;
        }
        String packageName = groupId + ":" + artifactId;
        if (packageName.length() > MAX_COORDINATE_BYTES
                || !MAVEN_PACKAGE_NAME.matcher(packageName).matches()
                || version.length() > MAX_COORDINATE_BYTES
                || version.indexOf('\0') >= 0
                || version.getBytes(StandardCharsets.UTF_8).length > MAX_COORDINATE_BYTES) {
            return;
        }
        packages.putIfAbsent(packageName + '\0' + version, new RuntimePackage(packageName, version, requiredAt));
    }

    private static String clean(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private record JarLocation(Path outerJar, String nestedEntry) {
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
