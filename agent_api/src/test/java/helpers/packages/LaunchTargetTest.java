package helpers.packages;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.aikido.agent_api.helpers.packages.JarPackageScanner;
import dev.aikido.agent_api.helpers.packages.LaunchTarget;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.spi.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junitpioneer.jupiter.SetSystemProperty;

class LaunchTargetTest {
    @Test
    void detectsJarFromJavaJarCommand() {
        Path directory = Path.of("/srv/app");
        LaunchTarget target = LaunchTarget.parse("build/libs/demo.jar --server.port=8080", directory.toString());

        assertEquals(JarPackageScanner.getJarLocationKey("file:/srv/app/build/libs/demo.jar"), target.jarKey());
        assertNull(target.mainClass());
    }

    @ParameterizedTest
    @ValueSource(strings = {"app blue.jar", "app.jar blue.jar"})
    void detectsJarWithSpacesInPathWhenItExists(String filename, @TempDir Path directory) throws Exception {
        // Make the shorter prefix a real dependency so existence alone can't disambiguate it.
        Files.createFile(directory.resolve("app.jar"));
        Path jar = Files.createFile(directory.resolve(filename));

        LaunchTarget target = LaunchTarget.parse(jar + " --flag", null);

        assertEquals(JarPackageScanner.getJarLocationKey(jar.toUri().toString()), target.jarKey());
    }

    @Test
    @SetSystemProperty(key = "sun.java.command", value = "app.jar blue.jar --flag")
    @SetSystemProperty(key = "java.class.path", value = "app.jar blue.jar")
    void usesExactLauncherClasspathForJarPathsWithSpaces() {
        LaunchTarget target = LaunchTarget.fromSystemProperties();

        String jar = Path.of("app.jar blue.jar").toUri().toString();
        assertEquals(JarPackageScanner.getJarLocationKey(jar), target.jarKey());
    }

    @Test
    void detectsMainClassFromClasspathCommand() {
        LaunchTarget target = LaunchTarget.parse("com.acme.Main --config=settings.jar", "/srv/app");

        assertNull(target.jarKey());
        assertTrue(target.isMainClass("com/acme/Main"));
        assertTrue(target.isMainClass("com.acme.Main"));
        assertFalse(target.isMainClass("com/acme/Other"));
    }

    @Test
    void detectsMainClassFromModuleCommand() {
        LaunchTarget target = LaunchTarget.parse("app.module/com.acme.Main --flag", "/srv/app");

        assertTrue(target.isMainClass("com/acme/Main"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"demo.launch", "demo.jar"})
    void detectsDeclaredMainClassDuringPremain(String moduleName, @TempDir Path directory) throws Exception {
        Path apiJar = Path.of("../dist/agent_api.jar").toAbsolutePath().normalize();
        Path moduleInfo = Files.writeString(directory.resolve("module-info.java"), "module " + moduleName + " {}");
        Path main = Files.writeString(directory.resolve("Main.java"), """
                package demo;
                public class Main {
                    public static void main(String[] args) {}
                }
                """);
        Path probe = Files.writeString(directory.resolve("Probe.java"), """
                import dev.aikido.agent_api.helpers.packages.LaunchTarget;
                public class Probe {
                    public static void premain(String args) {
                        if (!LaunchTarget.fromSystemProperties().isMainClass("demo/Main")) {
                            throw new AssertionError("Module main class was not resolved during premain");
                        }
                    }
                }
                """);
        Path moduleClasses = Files.createDirectory(directory.resolve("module-classes"));
        Path probeClasses = Files.createDirectory(directory.resolve("probe-classes"));
        Path moduleJar = directory.resolve("app.jar");
        Path probeJar = directory.resolve("probe.jar");
        Path manifest = Files.writeString(directory.resolve("MANIFEST.MF"), "Premain-Class: Probe\n");
        runTool("javac", "-d", moduleClasses.toString(), moduleInfo.toString(), main.toString());
        runTool("javac", "-cp", apiJar.toString(), "-d", probeClasses.toString(), probe.toString());
        runTool(
                "jar",
                "--create",
                "--file",
                moduleJar.toString(),
                "--main-class",
                "demo.Main",
                "-C",
                moduleClasses.toString(),
                ".");
        runTool(
                "jar",
                "--create",
                "--file",
                probeJar.toString(),
                "--manifest",
                manifest.toString(),
                "-C",
                probeClasses.toString(),
                ".");

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path output = directory.resolve("java.log");
        Process process = new ProcessBuilder(
                        java,
                        "-javaagent:" + probeJar,
                        "-cp",
                        apiJar.toString(),
                        "--module-path",
                        moduleJar.toString(),
                        "-m",
                        moduleName)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Module launch did not exit");
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            process.destroyForcibly();
        }
    }

    private static void runTool(String tool, String... args) {
        assertEquals(0, ToolProvider.findFirst(tool).orElseThrow().run(System.out, System.err, args));
    }

    @Test
    void handlesMissingCommand() {
        LaunchTarget target = LaunchTarget.parse(null, null);

        assertFalse(target.isMainClass("com/acme/Main"));
    }
}
