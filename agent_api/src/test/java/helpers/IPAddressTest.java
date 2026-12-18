package helpers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.aikido.agent_api.helpers.net.IPAddress;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IPAddressTest {
    @Test
    void returnsUnknownWhenLocalHostCannotBeResolved(@TempDir Path directory) throws Exception {
        Path emptyHostsFile = Files.createFile(directory.resolve("hosts"));
        Path output = directory.resolve("java.log");
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = classpathEntry(Probe.class) + File.pathSeparator + classpathEntry(IPAddress.class);

        // The resolver and instance IP are cached, so run with an empty hosts file in a fresh JVM.
        Process process = new ProcessBuilder(
                        java.toString(),
                        "-Djdk.net.hosts.file=" + emptyHostsFile,
                        "-cp",
                        classpath,
                        Probe.class.getName())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Instance IP probe did not exit");
            String result = Files.readString(output);
            assertEquals(0, process.exitValue(), result);
            assertEquals("unknown", result);
        } finally {
            process.destroyForcibly();
        }
    }

    private static Path classpathEntry(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    public static class Probe {
        public static void main(String[] args) {
            System.out.print(IPAddress.get());
        }
    }
}
