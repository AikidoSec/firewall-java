package dev.aikido.agent_api.helpers.packages;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * The jar or main class the application was started with (`java -jar app.jar` or `java -cp ... com.acme.Main`).
 * Its jar contains the application's own Maven descriptor, which we don't want to report as a dependency.
 */
public record LaunchTarget(String jarKey, String mainClass) {
    private static final LaunchTarget NONE = new LaunchTarget(null, null);

    public static LaunchTarget fromSystemProperties() {
        return parse(System.getProperty("sun.java.command"), System.getProperty("user.dir"));
    }

    public static LaunchTarget parse(String command, String workingDirectory) {
        if (command == null || command.isBlank()) {
            return NONE;
        }
        String trimmed = command.trim();
        int firstSpace = trimmed.indexOf(' ');
        String firstToken = firstSpace < 0 ? trimmed : trimmed.substring(0, firstSpace);
        try {
            if (firstToken.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                return fromJar(resolve(firstToken, workingDirectory));
            }
            // A jar path with spaces gets split up; only accept it if the file actually exists.
            int jarEnd = findJarEnd(trimmed);
            if (jarEnd > firstSpace && firstSpace > 0) {
                Path jar = resolve(trimmed.substring(0, jarEnd), workingDirectory);
                if (Files.isRegularFile(jar)) {
                    return fromJar(jar);
                }
            }
        } catch (RuntimeException ignored) {
            return NONE;
        }
        return new LaunchTarget(null, firstToken.replace('.', '/'));
    }

    private static LaunchTarget fromJar(Path jar) {
        return new LaunchTarget(JarPackageScanner.getJarLocationKey(jar.toUri().toString()), null);
    }

    private static Path resolve(String path, String workingDirectory) {
        Path jar = Path.of(path);
        if (workingDirectory != null) {
            jar = Path.of(workingDirectory).resolve(jar);
        }
        return jar;
    }

    public boolean isMainJar(String locationKey, String className) {
        if (jarKey != null) {
            return jarKey.equals(locationKey);
        }
        return mainClass != null && className != null && mainClass.equals(className.replace('.', '/'));
    }

    private static int findJarEnd(String command) {
        String lowerCase = command.toLowerCase(Locale.ROOT);
        int index = lowerCase.indexOf(".jar");
        while (index >= 0) {
            int end = index + 4;
            if (end == command.length() || command.charAt(end) == ' ') {
                return end;
            }
            index = lowerCase.indexOf(".jar", end);
        }
        return -1;
    }
}
