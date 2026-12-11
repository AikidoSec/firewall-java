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
        return parse(
                System.getProperty("sun.java.command"),
                System.getProperty("user.dir"),
                System.getProperty("java.class.path"),
                System.getProperty("jdk.module.main"));
    }

    public static LaunchTarget parse(String command, String workingDirectory) {
        return parse(command, workingDirectory, null, null);
    }

    private static LaunchTarget parse(String command, String workingDirectory, String classPath, String mainModule) {
        if (command == null || command.isBlank()) {
            return NONE;
        }
        String trimmed = command.trim();
        int firstSpace = trimmed.indexOf(' ');
        String firstToken = firstSpace < 0 ? trimmed : trimmed.substring(0, firstSpace);
        if (firstToken.equals(mainModule)) {
            // The launcher sets the module identity before premain, but sets jdk.module.main.class later.
            return ModuleLayer.boot()
                    .findModule(mainModule)
                    .flatMap(module -> module.getDescriptor().mainClass())
                    .map(mainClass -> new LaunchTarget(null, mainClass.replace('.', '/')))
                    .orElse(NONE);
        }
        if (mainModule != null && firstToken.startsWith(mainModule + "/")) {
            return new LaunchTarget(
                    null, firstToken.substring(mainModule.length() + 1).replace('.', '/'));
        }
        try {
            // With -jar the launcher sets the classpath to the exact JAR path, without arguments.
            if (classPath != null && classPath.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                if (trimmed.equals(classPath) || trimmed.startsWith(classPath + " ")) {
                    return fromJar(resolve(classPath, workingDirectory));
                }
            }
            // sun.java.command doesn't quote the path. Prefer an existing full path
            // over a shorter prefix that also happens to end in .jar.
            for (int end = trimmed.length();
                    firstSpace >= 0 && end > firstSpace;
                    end = trimmed.lastIndexOf(' ', end - 1)) {
                if (trimmed.regionMatches(true, end - 4, ".jar", 0, 4)) {
                    Path jar = resolve(trimmed.substring(0, end), workingDirectory);
                    if (Files.isRegularFile(jar)) {
                        return fromJar(jar);
                    }
                }
            }
            if (firstToken.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                return fromJar(resolve(firstToken, workingDirectory));
            }
        } catch (RuntimeException ignored) {
            // An invalid path must not interfere with application startup.
            return NONE;
        }
        int separator = firstToken.indexOf('/');
        return new LaunchTarget(null, firstToken.substring(separator + 1).replace('.', '/'));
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

    public boolean isMainClass(String className) {
        return mainClass != null && className != null && mainClass.equals(className.replace('.', '/'));
    }
}
