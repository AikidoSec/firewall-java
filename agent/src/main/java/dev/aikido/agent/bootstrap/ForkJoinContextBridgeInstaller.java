package dev.aikido.agent.bootstrap;

import dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper.TaskContext;
import dev.aikido.agent.wrappers.spring.SpringMVCForkJoinWrapper.TaskContexts;
import dev.aikido.agent.wrappers.spring.SpringMVCSpringTaskExecutorWrapper.Decorators;
import dev.aikido.agent.wrappers.spring.StageCallbacks;
import dev.aikido.agent_api.helpers.logging.LogManager;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

public final class ForkJoinContextBridgeInstaller {
    private static final String BRIDGE_RESOURCE = "/bootstrap/java/util/concurrent/ZenForkJoinContextBridge.class";
    private static final String DEFINER_RESOURCE = "/dev/aikido/agent/bootstrap/ForkJoinContextBridgeDefiner.class";

    private ForkJoinContextBridgeInstaller() {}

    public static boolean install(Instrumentation instrumentation) {
        try {
            byte[] bridge = readClass(BRIDGE_RESOURCE);
            Class<?> definer = openPackageToDefiner(instrumentation);
            Function<ForkJoinTask<?>, Runnable> capture = TaskContexts::capture;
            Function<ForkJoinTask<?>, Runnable> open = TaskContexts::open;
            Consumer<ForkJoinTask<?>> discard = TaskContexts::discard;
            definer.getMethod("defineAndInitialize", byte[].class, Function.class, Function.class, Consumer.class)
                    .invoke(null, bridge, capture, open, discard);
            return true;
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError failure) {
            LogManager.getLogger(ForkJoinContextBridgeInstaller.class)
                    .warn("Could not install the ForkJoin context bridge: %s", failure);
            return false;
        }
    }

    public static boolean installExecutorBridge(Instrumentation instrumentation) {
        try {
            byte[] bridge = readClass("/bootstrap/java/util/concurrent/ZenExecutorContextBridge.class");
            Class<?> definer = openPackageToDefiner(instrumentation);
            BiFunction<Object, String, Object> wrap = TaskContext::wrap;
            BiFunction<ThreadPoolExecutor, Runnable, Runnable> command = Decorators::poolCommand;
            BiFunction<ThreadPoolExecutor, Runnable, Boolean> remove = TaskContext::removeWrappedCommand;
            BiFunction<Object, String, Object> stageCallback = StageCallbacks::wrap;
            BiConsumer<Object, Object> stageRegistered = StageCallbacks::track;
            definer.getMethod(
                            "defineExecutorBridge",
                            byte[].class,
                            BiFunction.class,
                            BiFunction.class,
                            BiFunction.class,
                            BiFunction.class,
                            BiConsumer.class)
                    .invoke(null, bridge, wrap, command, remove, stageCallback, stageRegistered);
            return true;
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError failure) {
            LogManager.getLogger(ForkJoinContextBridgeInstaller.class)
                    .warn("Could not install the executor context bridge: %s", failure);
            return false;
        }
    }

    private static Class<?> openPackageToDefiner(Instrumentation instrumentation) throws IOException {
        // Define the bridge alongside ForkJoinTask without appending to the bootstrap search path,
        // which limits class data sharing. Only the isolated definer's module gets access.
        Class<?> definer = new DefinerLoader().define(readClass(DEFINER_RESOURCE));
        instrumentation.redefineModule(
                ForkJoinTask.class.getModule(),
                Set.of(),
                Map.of(),
                Map.of(ForkJoinTask.class.getPackageName(), Set.of(definer.getModule())),
                Set.of(),
                Map.of());
        return definer;
    }

    private static byte[] readClass(String resource) throws IOException {
        try (var bytes = ForkJoinContextBridgeInstaller.class.getResourceAsStream(resource)) {
            if (bytes == null) {
                throw new IOException("Missing bridge resource: " + resource);
            }
            return bytes.readAllBytes();
        }
    }

    private static final class DefinerLoader extends ClassLoader {
        DefinerLoader() {
            super(null); // The definer only needs bootstrap classes, never application classes.
        }

        Class<?> define(byte[] bytes) {
            return defineClass(null, bytes, 0, bytes.length);
        }
    }
}
