package helpers.packages;

import dev.aikido.agent_api.helpers.packages.JarPackageScanner;
import dev.aikido.agent_api.storage.RuntimePackage;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class JarPackageScannerTest {
    @Test
    void readsMavenCoordinates() throws IOException {
        Path jar = Files.createTempFile("aikido-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write("groupId=org.example\nartifactId=demo\nversion=1.2.3\n"
                    .getBytes(StandardCharsets.UTF_8));
        }

        List<RuntimePackage> packages = JarPackageScanner.findMavenPackages(jar.toUri().toString(), 123L);

        assertEquals(List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)), packages);
        Files.deleteIfExists(jar);
    }

    @Test
    void readsMavenCoordinatesFromSpringBootNestedJar() throws IOException {
        Path nestedJar = Files.createTempFile("aikido-nested-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(nestedJar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write("groupId=org.example\nartifactId=demo\nversion=1.2.3\n"
                    .getBytes(StandardCharsets.UTF_8));
        }

        Path outerJar = Files.createTempFile("aikido-spring-boot", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(outerJar))) {
            output.putNextEntry(new JarEntry("BOOT-INF/lib/demo.jar"));
            output.write(Files.readAllBytes(nestedJar));
        }

        String codeSourceUrl = "nested:" + outerJar + "/!BOOT-INF/lib/demo.jar";
        List<RuntimePackage> packages = JarPackageScanner.findMavenPackages(codeSourceUrl, 123L);

        assertEquals(List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)), packages);
        Files.deleteIfExists(nestedJar);
        Files.deleteIfExists(outerJar);
    }

    @Test
    void readsMavenCoordinatesFromLegacySpringBootNestedJar() throws IOException {
        Path outerJar = createSpringBootJar();

        String codeSourceUrl = "jar:" + outerJar.toUri() + "!/BOOT-INF/lib/demo.jar!/";
        List<RuntimePackage> packages = JarPackageScanner.findMavenPackages(codeSourceUrl, 123L);

        assertEquals(List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)), packages);
        Files.deleteIfExists(outerJar);
    }

    @Test
    void ignoresApplicationClassesInsideSpringBootJar() throws IOException {
        Path outerJar = createSpringBootJar();

        List<String> codeSourceUrls = List.of(
                "nested:" + outerJar + "/!BOOT-INF/classes/",
                "jar:" + outerJar.toUri() + "!/BOOT-INF/classes!/"
        );
        for (String codeSourceUrl : codeSourceUrls) {
            assertEquals(List.of(), JarPackageScanner.findMavenPackages(codeSourceUrl, 123L), codeSourceUrl);
            assertNull(JarPackageScanner.getJarLocationKey(codeSourceUrl), codeSourceUrl);
        }
        Files.deleteIfExists(outerJar);
    }

    @Test
    void readsOuterJarWhenUrlPointsToItsRoot() throws IOException {
        Path jar = Files.createTempFile("aikido-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write("groupId=org.example\nartifactId=demo\nversion=1.2.3\n"
                    .getBytes(StandardCharsets.UTF_8));
        }

        List<RuntimePackage> packages = JarPackageScanner.findMavenPackages("jar:" + jar.toUri() + "!/", 123L);

        assertEquals(List.of(new RuntimePackage("org.example:demo", "1.2.3", 123L)), packages);
        Files.deleteIfExists(jar);
    }

    private static Path createSpringBootJar() throws IOException {
        Path nestedJar = Files.createTempFile("aikido-nested-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(nestedJar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/org.example/demo/pom.properties"));
            output.write("groupId=org.example\nartifactId=demo\nversion=1.2.3\n"
                    .getBytes(StandardCharsets.UTF_8));
        }

        Path outerJar = Files.createTempFile("aikido-spring-boot", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(outerJar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/com.acme/my-app/pom.properties"));
            output.write("groupId=com.acme\nartifactId=my-app\nversion=0.0.1\n"
                    .getBytes(StandardCharsets.UTF_8));
            output.putNextEntry(new JarEntry("BOOT-INF/classes/com/acme/App.class"));
            output.write(new byte[]{0});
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

        List<RuntimePackage> packages = JarPackageScanner.findMavenPackages(jar.toUri().toString(), 456L);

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

        List<RuntimePackage> packages = JarPackageScanner.findMavenPackages(jar.toUri().toString(), 123L);

        assertEquals(List.of(), packages);
        Files.deleteIfExists(jar);
    }

    @Test
    void ignoresUnresolvedMavenProperties() throws IOException {
        Path jar = Files.createTempFile("aikido-package", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/unknown/demo/pom.properties"));
            output.write(("groupId=${project.groupId}\n"
                    + "artifactId=demo\n"
                    + "version=1.2.3\n").getBytes(StandardCharsets.UTF_8));
        }

        List<RuntimePackage> packages = JarPackageScanner.findMavenPackages(jar.toUri().toString(), 123L);

        assertEquals(List.of(), packages);
        Files.deleteIfExists(jar);
    }
}
