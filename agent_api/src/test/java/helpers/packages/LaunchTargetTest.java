package helpers.packages;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.aikido.agent_api.helpers.packages.JarPackageScanner;
import dev.aikido.agent_api.helpers.packages.LaunchTarget;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class LaunchTargetTest {
    @Test
    void detectsJarFromJavaJarCommand() {
        Path directory = Path.of("/srv/app");
        LaunchTarget target = LaunchTarget.parse("build/libs/demo.jar --server.port=8080", directory.toString());

        String key = JarPackageScanner.getJarLocationKey("file:/srv/app/build/libs/demo.jar");
        assertTrue(target.isMainJar(key, "org/springframework/boot/loader/launch/JarLauncher"));
        assertFalse(target.isMainJar(JarPackageScanner.getJarLocationKey("file:/srv/app/lib/other.jar"), "x/Y"));
    }

    @Test
    void detectsJarWithSpacesInPathWhenItExists() throws Exception {
        Path directory = Files.createTempDirectory("aikido launch");
        Path jar = Files.createFile(directory.resolve("my app.jar"));

        LaunchTarget target = LaunchTarget.parse(jar + " --flag", null);

        assertTrue(
                target.isMainJar(JarPackageScanner.getJarLocationKey(jar.toUri().toString()), "x/Y"));
    }

    @Test
    void detectsMainClassFromClasspathCommand() {
        LaunchTarget target = LaunchTarget.parse("com.acme.Main --config=settings.jar", "/srv/app");

        assertNull(target.jarKey());
        assertTrue(target.isMainJar("/srv/app/app.jar", "com/acme/Main"));
        assertTrue(target.isMainJar("/srv/app/app.jar", "com.acme.Main"));
        assertFalse(target.isMainJar("/srv/app/lib.jar", "com/acme/Other"));
    }

    @Test
    void handlesMissingCommand() {
        LaunchTarget target = LaunchTarget.parse(null, null);

        assertFalse(target.isMainJar("/srv/app/app.jar", "com/acme/Main"));
    }
}
