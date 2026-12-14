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
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimePackageCollectorTest {
    @AfterEach
    void tearDown() {
        RuntimePackagesStore.acknowledge(RuntimePackagesStore.nextBatch());
        JavaArtifactsStore.acknowledge(JavaArtifactsStore.nextBatch());
    }

    @Test
    void excludesClasspathAppJarWhenMainArrivesAfterLaunchResolutionTimeout(@TempDir Path directory) throws Exception {
        Path agentJar = createJar(directory.resolve("agent.jar"), "com.google.code.gson", "gson", "2.11.0");
        Path appJar = createJar(directory.resolve("app-lib.jar"), "org.example", "demo", "1.2.3");
        Path unresolvedJar = createJarWithoutMetadata(directory.resolve("unresolved.jar"), "org/example/Unresolved");
        Path mainJar = createJarWithoutMetadata(directory.resolve("my-app.jar"), "com/acme/Helper");
        Path launchLink = Files.createSymbolicLink(directory.resolve("launch.jar"), mainJar);

        // The agent jar is passed the way `-javaagent:../dist/agent.jar` would resolve it.
        String agentLocation = directory.resolve("sub/../agent.jar").toUri().toString();
        LaunchTarget launchTarget = LaunchTarget.parse("com.acme.App --server.port=8080", directory.toString());
        RuntimePackageCollector.start(List.of(agentLocation), launchTarget);

        RuntimePackageCollector.observeClass("com/google/gson/Gson", protectionDomain(agentJar));
        ProtectionDomain appDomain = protectionDomain(mainJar);
        RuntimePackageCollector.observeClass("com/acme/Helper", appDomain);
        RuntimePackageCollector.observeClass("org/example/Unresolved", protectionDomain(unresolvedJar));
        RuntimePackageCollector.observeClass("org/example/Demo", protectionDomain(appJar));

        // Seeing Maven coordinates proves the scanner has timed out and processed the earlier JARs.
        List<RuntimePackage> packages = waitForBatch(RuntimePackagesStore::nextBatch);
        assertEquals(1, packages.size());
        assertEquals("org.example:demo", packages.get(0).name());
        assertEquals("1.2.3", packages.get(0).version());
        assertEquals(List.of(), JavaArtifactsStore.nextBatch());

        RuntimePackageCollector.observeClass("com/acme/App", protectionDomain(launchLink));

        byte[] hash = MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(unresolvedJar));
        assertEquals(
                List.of(HexFormat.of().formatHex(hash)),
                waitForBatch(JavaArtifactsStore::nextBatch).stream()
                        .map(JavaArtifact::sha1)
                        .toList());
    }

    private static <T> List<T> waitForBatch(Supplier<List<T>> nextBatch) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            List<T> batch = nextBatch.get();
            if (!batch.isEmpty()) {
                return batch;
            }
            Thread.sleep(20);
        }
        return nextBatch.get();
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
