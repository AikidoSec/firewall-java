package dev.aikido.agent.bootstrap;

import dev.aikido.agent.wrappers.spring.SpringMVCForkJoinWrapper.TaskContexts;
import dev.aikido.agent_api.helpers.logging.LogManager;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ForkJoinTask;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

public final class ForkJoinContextBridgeInstaller {
    private static final String BRIDGE = "dev.aikido.agent.bootstrap.ForkJoinContextBridge";

    private ForkJoinContextBridgeInstaller() {}

    public static boolean install(Instrumentation instrumentation) {
        try {
            // Append only the bridge. The callbacks and all Zen context state stay in the agent loader.
            var jar = Files.createTempFile("zen-forkjoin-bridge-", ".jar");
            jar.toFile().deleteOnExit();
            String entry = BRIDGE.replace('.', '/') + ".class";
            try (var bytes = ForkJoinContextBridgeInstaller.class.getResourceAsStream("/" + entry);
                    var output = new JarOutputStream(Files.newOutputStream(jar))) {
                if (bytes == null) {
                    throw new IOException("Missing bootstrap bridge class: " + entry);
                }
                output.putNextEntry(new JarEntry(entry));
                bytes.transferTo(output);
            }
            // The VM needs to keep reading this JAR after installation.
            instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(jar.toFile()));
            Class<?> bridge = Class.forName(BRIDGE, true, null);
            instrumentation.redefineModule(
                    Object.class.getModule(), Set.of(bridge.getModule()), Map.of(), Map.of(), Set.of(), Map.of());

            Function<ForkJoinTask<?>, Runnable> capture = TaskContexts::capture;
            Function<ForkJoinTask<?>, Runnable> open = TaskContexts::open;
            Consumer<ForkJoinTask<?>> discard = TaskContexts::discard;
            bridge.getMethod("initialize", Function.class, Function.class, Consumer.class)
                    .invoke(null, capture, open, discard);
            return true;
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError failure) {
            LogManager.getLogger(ForkJoinContextBridgeInstaller.class)
                    .warn("Could not install the ForkJoin context bridge: %s", failure);
            return false;
        }
    }
}
