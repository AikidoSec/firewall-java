package dev.aikido.agent.bootstrap;

import dev.aikido.agent.wrappers.spring.SpringMVCForkJoinWrapper.TaskContexts;
import dev.aikido.agent_api.helpers.logging.LogManager;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ForkJoinTask;
import java.util.function.Consumer;
import java.util.function.Function;

public final class ForkJoinContextBridgeInstaller {
    private static final String BRIDGE_RESOURCE = "/bootstrap/java/util/concurrent/ZenForkJoinContextBridge.class";

    private ForkJoinContextBridgeInstaller() {}

    public static boolean install(Instrumentation instrumentation) {
        try (var bytes = ForkJoinContextBridgeInstaller.class.getResourceAsStream(BRIDGE_RESOURCE)) {
            if (bytes == null) {
                throw new IOException("Missing bootstrap bridge class: " + BRIDGE_RESOURCE);
            }
            // Define the bridge alongside ForkJoinTask without appending to the bootstrap search path,
            // which limits class data sharing. Open the package only to the agent's module.
            instrumentation.redefineModule(
                    ForkJoinTask.class.getModule(),
                    Set.of(),
                    Map.of(),
                    Map.of(
                            ForkJoinTask.class.getPackageName(),
                            Set.of(ForkJoinContextBridgeInstaller.class.getModule())),
                    Set.of(),
                    Map.of());
            var lookup = MethodHandles.privateLookupIn(ForkJoinTask.class, MethodHandles.lookup());
            Class<?> bridge = lookup.defineClass(bytes.readAllBytes());

            Function<ForkJoinTask<?>, Runnable> capture = TaskContexts::capture;
            Function<ForkJoinTask<?>, Runnable> open = TaskContexts::open;
            Consumer<ForkJoinTask<?>> discard = TaskContexts::discard;
            var initialize = bridge.getDeclaredMethod("initialize", Function.class, Function.class, Consumer.class);
            initialize.setAccessible(true);
            initialize.invoke(null, capture, open, discard);
            return true;
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError failure) {
            LogManager.getLogger(ForkJoinContextBridgeInstaller.class)
                    .warn("Could not install the ForkJoin context bridge: %s", failure);
            return false;
        }
    }
}
