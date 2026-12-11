package helpers.packages;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.aikido.agent_api.helpers.packages.JarPackageScanner;
import dev.aikido.agent_api.helpers.packages.LaunchTarget;
import java.nio.file.Files;
import java.nio.file.Path;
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

    @Test
    @SetSystemProperty(key = "sun.java.command", value = "demo.launch --flag")
    @SetSystemProperty(key = "jdk.module.main.class", value = "demo.Main")
    void detectsDeclaredMainClassFromBareModuleCommand() {
        LaunchTarget target = LaunchTarget.fromSystemProperties();

        assertTrue(target.isMainClass("demo/Main"));
        assertFalse(target.isMainClass("demo/launch"));
    }

    @Test
    void handlesMissingCommand() {
        LaunchTarget target = LaunchTarget.parse(null, null);

        assertFalse(target.isMainClass("com/acme/Main"));
    }
}
