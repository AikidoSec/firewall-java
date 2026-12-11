package helpers.packages;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.aikido.agent_api.helpers.packages.LaunchTarget;
import dev.aikido.agent_api.helpers.packages.RuntimePackageCollector;
import dev.aikido.agent_api.storage.JavaArtifact;
import dev.aikido.agent_api.storage.JavaArtifactsStore;
import dev.aikido.agent_api.storage.RuntimePackage;
import dev.aikido.agent_api.storage.RuntimePackagesStore;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RuntimePackageCollectorTest {
    @AfterEach
    void tearDown() {
        RuntimePackagesStore.acknowledge(RuntimePackagesStore.nextBatch());
        JavaArtifactsStore.acknowledge(JavaArtifactsStore.nextBatch());
    }

    @Test
    void ignoresZenJarsAndTheAppItselfButReportsDependencies() throws Exception {
        Path directory = Files.createTempDirectory("aikido-collector");
        Path agentJar = createJar(directory.resolve("agent.jar"), "com.google.code.gson", "gson", "2.11.0");
        Path appJar = createJar(directory.resolve("app-lib.jar"), "org.example", "demo", "1.2.3");
        Path unresolvedJar = createJarWithoutMetadata(directory.resolve("unresolved.jar"), "org/example/Unresolved");
        Path mainJar = createJarWithoutMetadata(directory.resolve("my-app.jar"), "com/acme/App");

        // The agent jar is passed the way `-javaagent:../dist/agent.jar` would resolve it.
        String agentLocation = directory.resolve("sub/../agent.jar").toUri().toString();
        // Like `java -jar my-app.jar --server.port=8080` started from `directory`.
        LaunchTarget launchTarget = LaunchTarget.parse("my-app.jar --server.port=8080", directory.toString());
        RuntimePackageCollector.start(List.of(agentLocation), launchTarget);

        RuntimePackageCollector.observeClass("com/google/gson/Gson", protectionDomain(agentJar));
        RuntimePackageCollector.observeClass("com/acme/App", protectionDomain(mainJar));
        RuntimePackageCollector.observeClass("org/example/Unresolved", protectionDomain(unresolvedJar));
        RuntimePackageCollector.observeClass("org/example/Demo", protectionDomain(appJar));

        List<RuntimePackage> packages = waitForPackages();
        assertEquals(1, packages.size());
        assertEquals("org.example:demo", packages.get(0).name());
        assertEquals("1.2.3", packages.get(0).version());
        byte[] hash = MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(unresolvedJar));
        assertEquals(
                List.of(HexFormat.of().formatHex(hash)),
                JavaArtifactsStore.nextBatch().stream().map(JavaArtifact::sha1).toList());
    }

    private static List<RuntimePackage> waitForPackages() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            List<RuntimePackage> packages = RuntimePackagesStore.nextBatch();
            if (!packages.isEmpty()) {
                return packages;
            }
            Thread.sleep(20);
        }
        return RuntimePackagesStore.nextBatch();
    }

    private static ProtectionDomain protectionDomain(Path jar) throws Exception {
        URL location = jar.toUri().toURL();
        return new ProtectionDomain(new CodeSource(location, (Certificate[]) null), null);
    }

    private static Path createJarWithoutMetadata(Path jar, String className) throws IOException {
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry(className + ".class"));
            output.write(new byte[] {1, 2, 3});
        }
        return jar;
    }

    private static Path createJar(Path jar, String groupId, String artifactId, String version) throws IOException {
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("META-INF/maven/" + groupId + "/" + artifactId + "/pom.properties"));
            output.write(("groupId=" + groupId + "\nartifactId=" + artifactId + "\nversion=" + version + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        return jar;
    }
}
