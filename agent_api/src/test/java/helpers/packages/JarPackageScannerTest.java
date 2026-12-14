package helpers.packages;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.aikido.agent_api.helpers.packages.JarPackageScanner;
import dev.aikido.agent_api.storage.RuntimePackage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class JarPackageScannerTest {
    @ParameterizedTest
    @CsvSource({"false", "true"})
    void hashesExactJarBytesWhenCoordinatesAreMissing(boolean nested, @TempDir Path tempDir) throws Exception {
        Path jar = tempDir.resolve("demo.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("org/example/Demo.class"));
            output.write(new byte[] {1, 2, 3});
            output.setComment("archive comment");
        }

        String location = jar.toUri().toString();
        if (nested) {
            Path outer = tempDir.resolve("app.jar");
            try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(outer))) {
                output.putNextEntry(new JarEntry("BOOT-INF/lib/demo.jar"));
                Files.copy(jar, output);
            }
            location = "jar:nested:" + outer.toUri().getRawPath() + "/!BOOT-INF/lib/demo.jar!/";
        }

        var result = JarPackageScanner.scan(location, 123L, null);
        assertEquals(List.of(), result.packages());
        byte[] hash = MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(jar));
        assertEquals(HexFormat.of().formatHex(hash), result.sha1());
    }

    @Test
    void readsAllMavenCoordinatesFromFlattenedUberJarWithoutHashingIt(@TempDir Path tempDir) throws IOException {
        Path jar = tempDir.resolve("uber.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/first/pom.properties"));
            output.write("groupId=org.example\nartifactId=first\nversion=1.0.0\n".getBytes(StandardCharsets.UTF_8));
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/second/pom.properties"));
            output.write("groupId=org.example\nartifactId=second\nversion=2.0.0\n".getBytes(StandardCharsets.UTF_8));
        }

        var result = JarPackageScanner.scan(jar.toUri().toString(), 123L, null);
        assertEquals(
                List.of(
                        new RuntimePackage("org.example:first", "1.0.0", 123L),
                        new RuntimePackage("org.example:second", "2.0.0", 123L)),
                result.packages());
        assertNull(result.sha1());
    }

    @Test
    void readsMavenCoordinates() throws IOException {
        Path jar = Files.createTempFile("aikido-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write("groupId=org.example\nartifactId=demo\nversion=1.2.3\n".getBytes(StandardCharsets.UTF_8));
        }

        List<RuntimePackage> packages =
                JarPackageScanner.scan(jar.toUri().toString(), 123L, null).packages();

        assertEquals(List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)), packages);
        Files.deleteIfExists(jar);
    }

    @Test
    void skipsTheAppsOwnDescriptorInThePlainMainJar(@TempDir Path tempDir) throws IOException {
        Path jar = tempDir.resolve("my-app-0.0.1.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/com.acme/my-app/pom.properties"));
            output.write("groupId=com.acme\nartifactId=my-app\nversion=0.0.1\n".getBytes(StandardCharsets.UTF_8));
            output.putNextEntry(new JarEntry("com/acme/App.class"));
            output.write(new byte[] {0});
        }

        String url = jar.toUri().toString();
        var result = JarPackageScanner.scan(url, 123L, JarPackageScanner.getJarLocationKey(url));
        assertEquals(List.of(), result.packages());
        assertNull(result.sha1());
        // The same jar as a regular dependency is still reported.
        assertEquals(
                List.of(new RuntimePackage("com.acme:my-app", "0.0.1", 123L)),
                JarPackageScanner.scan(url, 123L, null).packages());

        Path renamedJar = Files.move(jar, tempDir.resolve("app.jar"));
        var renamed = JarPackageScanner.scan(renamedJar.toUri().toString(), 123L, renamedJar.toString());
        assertEquals(List.of(new RuntimePackage("com.acme:my-app", "0.0.1", 123L)), renamed.packages());
        assertNull(renamed.sha1());
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void keepsShadedDependencyInMainJar(boolean appHasDescriptor, @TempDir Path tempDir) throws IOException {
        Path jar = tempDir.resolve("my-app-0.0.1.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            if (appHasDescriptor) {
                output.putNextEntry(new JarEntry("META-INF/maven/com.acme/my-app/pom.properties"));
                output.write("groupId=com.acme\nartifactId=my-app\nversion=0.0.1\n".getBytes(StandardCharsets.UTF_8));
            }
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write("groupId=org.example\nartifactId=demo\nversion=1.2.3\n".getBytes(StandardCharsets.UTF_8));
        }

        var result = JarPackageScanner.scan(jar.toUri().toString(), 123L, jar.toString());

        assertEquals(List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)), result.packages());
        assertNull(result.sha1());
    }

    @Test
    void readsMavenCoordinatesFromSpringBootNestedJar() throws IOException {
        Path nestedJar = Files.createTempFile("aikido-nested-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(nestedJar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write("groupId=org.example\nartifactId=demo\nversion=1.2.3\n".getBytes(StandardCharsets.UTF_8));
        }

        Path outerJar = Files.createTempFile("aikido-spring-boot", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(outerJar))) {
            output.putNextEntry(new JarEntry("BOOT-INF/lib/demo.jar"));
            output.write(Files.readAllBytes(nestedJar));
        }

        String codeSourceUrl = "jar:nested:" + outerJar.toUri().getRawPath() + "/!BOOT-INF/lib/demo.jar!/";
        var result = JarPackageScanner.scan(codeSourceUrl, 123L, outerJar.toString());

        assertEquals(List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)), result.packages());
        assertNull(result.sha1());
        Files.deleteIfExists(nestedJar);
        Files.deleteIfExists(outerJar);
    }

    @Test
    void readsMavenCoordinatesFromLegacySpringBootNestedJar() throws IOException {
        Path outerJar = createSpringBootJar();

        String codeSourceUrl = "jar:" + outerJar.toUri() + "!/BOOT-INF/lib/demo.jar!/";
        List<RuntimePackage> packages =
                JarPackageScanner.scan(codeSourceUrl, 123L, null).packages();

        assertEquals(List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)), packages);
        Files.deleteIfExists(outerJar);
    }

    @Test
    void ignoresApplicationClassesInsideSpringBootJar() throws IOException {
        Path outerJar = createSpringBootJar();

        List<String> codeSourceUrls = List.of(
                "jar:nested:" + outerJar.toUri().getRawPath() + "/!BOOT-INF/classes/!/",
                "jar:" + outerJar.toUri() + "!/BOOT-INF/classes!/");
        for (String codeSourceUrl : codeSourceUrls) {
            var result = JarPackageScanner.scan(codeSourceUrl, 123L, null);
            assertEquals(List.of(), result.packages(), codeSourceUrl);
            assertNull(result.sha1(), codeSourceUrl);
            assertNull(JarPackageScanner.getJarLocationKey(codeSourceUrl), codeSourceUrl);
        }
        Files.deleteIfExists(outerJar);
    }

    @Test
    void ignoresMavenMetadataInTheRootOfAnExecutableSpringBootJar() throws IOException {
        Path outerJar = createSpringBootJar();
        try {
            var result = JarPackageScanner.scan(outerJar.toUri().toString(), 123L, null);
            assertEquals(List.of(), result.packages());
            assertNull(result.sha1());
        } finally {
            Files.deleteIfExists(outerJar);
        }
    }

    @ParameterizedTest
    @CsvSource({"app.jar, BOOT-INF/lib/demo!+.jar", "app.war, WEB-INF/lib/demo!+.jar"})
    void readsNestedDependenciesFromEncodedPaths(String archiveName, String entryName, @TempDir Path tempDir)
            throws IOException {
        Path directory = Files.createDirectory(tempDir.resolve("release café!"));
        Path dependency = writeMavenJar(directory.resolve("demo.jar"), "1.2.3");
        Path archive = directory.resolve(archiveName);
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(archive))) {
            output.putNextEntry(new JarEntry(entryName));
            Files.copy(dependency, output);
        }

        String rawPath = archive.toUri().getRawPath().replace("!", "%21");
        String url = "jar:nested:" + rawPath + "/!" + entryName.replace("!", "%21") + "!/";
        assertEquals(
                List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)),
                JarPackageScanner.scan(url, 123L, null).packages());
    }

    @Test
    void readsAJarInsideADirectoryWithDotJarInItsName(@TempDir Path tempDir) throws IOException {
        Path directory = Files.createDirectory(tempDir.resolve("my.jars"));
        Path jar = writeMavenJar(directory.resolve("demo.jar"), "1.2.3");
        assertEquals(
                List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)),
                JarPackageScanner.scan(jar.toUri().toString(), 123L, null).packages());
    }

    @Test
    void skipsVersionsExceedingTheBackendUtf8Limit(@TempDir Path tempDir) throws IOException {
        Path jar = writeMavenJar(tempDir.resolve("demo.jar"), "\\u00E9".repeat(128));
        assertEquals(
                List.of(),
                JarPackageScanner.scan(jar.toUri().toString(), 123L, null).packages());
    }

    private static Path writeMavenJar(Path jar, String version) throws IOException {
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write(("groupId=org.example\nartifactId=demo\nversion=" + version + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        return jar;
    }

    @Test
    void readsOuterJarWhenUrlPointsToItsRoot() throws IOException {
        Path jar = Files.createTempFile("aikido-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write("groupId=org.example\nartifactId=demo\nversion=1.2.3\n".getBytes(StandardCharsets.UTF_8));
        }

        List<RuntimePackage> packages =
                JarPackageScanner.scan("jar:" + jar.toUri() + "!/", 123L, null).packages();

        assertEquals(List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)), packages);
        Files.deleteIfExists(jar);
    }

    private static Path createSpringBootJar() throws IOException {
        Path nestedJar = Files.createTempFile("aikido-nested-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(nestedJar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write("groupId=org.example\nartifactId=demo\nversion=1.2.3\n".getBytes(StandardCharsets.UTF_8));
        }

        Path outerJar = Files.createTempFile("aikido-spring-boot", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(outerJar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/com.acme/my-app/pom.properties"));
            output.write("groupId=com.acme\nartifactId=my-app\nversion=0.0.1\n".getBytes(StandardCharsets.UTF_8));
            output.putNextEntry(new JarEntry("BOOT-INF/classes/com/acme/App.class"));
            output.write(new byte[] {0});
            output.putNextEntry(new JarEntry("BOOT-INF/lib/demo.jar"));
            output.write(Files.readAllBytes(nestedJar));
        }
        Files.deleteIfExists(nestedJar);
        return outerJar;
    }

    @Test
    void ignoresManifestMetadataWithoutMavenCoordinates() throws IOException {
        Path jar = Files.createTempFile("aikido-package", ".jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Implementation-Title", "demo");
        manifest.getMainAttributes().putValue("Implementation-Version", "2.0.0");
        try (JarOutputStream ignored = new JarOutputStream(Files.newOutputStream(jar), manifest)) {}

        List<RuntimePackage> packages =
                JarPackageScanner.scan(jar.toUri().toString(), 456L, null).packages();

        assertEquals(List.of(), packages);
        Files.deleteIfExists(jar);
    }

    @Test
    void ignoresIncompleteMavenCoordinates() throws IOException {
        Path jar = Files.createTempFile("aikido-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/unknown/demo/pom.properties"));
            output.write("artifactId=demo\nversion=1.2.3\n".getBytes(StandardCharsets.UTF_8));
        }

        List<RuntimePackage> packages =
                JarPackageScanner.scan(jar.toUri().toString(), 123L, null).packages();

        assertEquals(List.of(), packages);
        Files.deleteIfExists(jar);
    }

    @Test
    void ignoresUnresolvedMavenProperties() throws IOException {
        Path jar = Files.createTempFile("aikido-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/unknown/demo/pom.properties"));
            output.write(("groupId=${project.groupId}\n" + "artifactId=demo\n" + "version=1.2.3\n")
                    .getBytes(StandardCharsets.UTF_8));
        }

        List<RuntimePackage> packages =
                JarPackageScanner.scan(jar.toUri().toString(), 123L, null).packages();

        assertEquals(List.of(), packages);
        Files.deleteIfExists(jar);
    }
}
