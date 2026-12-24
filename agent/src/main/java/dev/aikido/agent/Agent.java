package dev.aikido.agent;

import static dev.aikido.agent.ByteBuddyInitializer.createAgentBuilder;
import static dev.aikido.agent.DaemonStarter.startDaemon;
import static dev.aikido.agent.Wrappers.EXECUTOR_BRIDGE_WRAPPERS;
import static dev.aikido.agent.Wrappers.FORK_JOIN_WRAPPERS;
import static dev.aikido.agent.Wrappers.WRAPPERS;
import static dev.aikido.agent_api.vulnerabilities.sql_injection.WasmSQLInterface.initialize;

import dev.aikido.agent.bootstrap.ForkJoinContextBridgeInstaller;
import dev.aikido.agent.wrappers.*;
import dev.aikido.agent.wrappers.mongo.MongoReadWrapper;
import dev.aikido.agent.wrappers.sidequest.DecoyWriteResult;
import dev.aikido.agent.wrappers.sidequest.ServletForm;
import dev.aikido.agent.wrappers.spring.CoroutineContextWrapper;
import dev.aikido.agent_api.Config;
import dev.aikido.agent_api.collectors.NoSQLCollector;
import dev.aikido.agent_api.helpers.env.BlockingEnv;
import dev.aikido.agent_api.helpers.env.BooleanEnv;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import java.io.File;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.dynamic.loading.ClassInjector;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.utility.JavaModule;

public class Agent {
    private static final Logger logger = LogManager.getLogger(Agent.class);
    private static final Set<ClassLoader> failedAdapterLoaders =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<ClassLoader> failedMongoAdapterLoaders =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    public static boolean canLoadRequestAdapters(Class<?> instrumentedType) {
        return !failedAdapterLoaders.contains(instrumentedType.getClassLoader());
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        // Check for 'AIKIDO_DISABLE' :
        if (new BooleanEnv("AIKIDO_DISABLE", /*default value*/ false).getValue()) {
            return; // AIKIDO_DISABLE is true, so we will not be wrapping anything.
        }
        int javaVersion = Runtime.version().feature();
        if (javaVersion < 17) {
            logger.error(
                    "Zen by Aikido requires Java 17 or newer. Current version: %d. The agent will not be loaded.",
                    javaVersion);
            return;
        }
        if (javaVersion > 27) {
            logger.error(
                    "Zen by Aikido does not support Java %d (max supported version: 27). The agent will not be loaded.",
                    javaVersion);
            return;
        }
        logger.info("Zen by Aikido v%s starting.", Config.pkgVersion);
        setAikidoSysProperties();

        // Load the zen-internals WASM module.
        initialize();

        List<Wrapper> wrappers = new ArrayList<>(WRAPPERS);
        if (ForkJoinContextBridgeInstaller.install(inst)) {
            wrappers.addAll(FORK_JOIN_WRAPPERS);
        }
        if (ForkJoinContextBridgeInstaller.installExecutorBridge(inst)) {
            wrappers.addAll(EXECUTOR_BRIDGE_WRAPPERS);
        }
        ElementMatcher.Junction wrapperTypeDescriptors = ElementMatchers.none();
        for (Wrapper wrapper : wrappers) {
            wrapperTypeDescriptors = wrapperTypeDescriptors.or(wrapper.getTypeMatcher());
        }

        // Bytecode instrumentation :
        createAgentBuilder()
                .with(new AgentBuilder.Listener.Adapter() {
                    @Override
                    public void onTransformation(
                            TypeDescription type,
                            ClassLoader loader,
                            JavaModule module,
                            boolean loaded,
                            DynamicType dynamicType) {
                        if (MongoReadWrapper.isReadExecutor(type.getName())
                                && !type.getDeclaredMethods()
                                        .filter(new MongoReadWrapper().getMatcher())
                                        .isEmpty()) {
                            NoSQLCollector.markMongoReadInstrumentationActive();
                        }
                    }

                    @Override
                    public void onError(
                            String typeName, ClassLoader loader, JavaModule module, boolean loaded, Throwable failure) {
                        if (typeName.startsWith("org.springframework.") || typeName.startsWith("kotlinx.coroutines.")) {
                            logger.debug("Could not instrument %s: %s", typeName, failure);
                        }
                        if (MongoReadWrapper.isReadExecutor(typeName)) {
                            logger.warn("Could not install MongoDB read protection for %s: %s", typeName, failure);
                        }
                    }
                })
                .type(wrapperTypeDescriptors)
                .transform(AikidoTransformer.get(wrappers))
                .installOn(inst);

        logger.info("Instrumentation installed.");

        // We want to load in the blocking value here, it's important that this happens regardless of the token.
        ServiceConfigStore.updateBlocking(new BlockingEnv().getValue());

        startDaemon(agentArgs, inst);
    }

    private static class AikidoTransformer {
        public static AgentBuilder.Transformer get(List<Wrapper> wrappers) {
            var adviceAgentBuilder = new AgentBuilder.Transformer.ForAdvice().include(Agent.class.getClassLoader());
            var auxiliaryWrappers = wrappers.stream()
                    .filter(wrapper -> !wrapper.getAuxiliaryTypes().isEmpty())
                    .toList();
            for (Wrapper wrapper : wrappers) {
                // Add wrapper as advice :
                adviceAgentBuilder = adviceAgentBuilder.advice(wrapper.getMatcher(), wrapper.getName());
            }
            var advice = adviceAgentBuilder;
            return (builder, type, loader, module, domain) -> {
                CoroutineContextWrapper.warnIfUnsupported(type);
                var auxiliaryTypes = new LinkedHashSet<String>();
                for (Wrapper wrapper : auxiliaryWrappers) {
                    if (wrapper.getTypeMatcher().matches(type)
                            && !type.getDeclaredMethods()
                                    .filter(wrapper.getMatcher())
                                    .isEmpty()) {
                        auxiliaryTypes.addAll(wrapper.getAuxiliaryTypes());
                    }
                }
                if (!auxiliaryTypes.isEmpty() && loader != null && loader != Agent.class.getClassLoader()) {
                    injectRequestAdapters(type, loader, domain, auxiliaryTypes);
                }
                return advice.transform(builder, type, loader, module, domain);
            };
        }

        private static void injectRequestAdapters(
                TypeDescription type, ClassLoader loader, ProtectionDomain domain, Set<String> auxiliaryTypes) {
            boolean mongo = MongoReadWrapper.isReadExecutor(type.getName());
            var failedLoaders = mongo ? failedMongoAdapterLoaders : failedAdapterLoaders;
            if (failedLoaders.contains(loader)) {
                return;
            }
            try {
                // Optional adapters link against application libraries and share agent state.
                // A loader that cannot see those agent classes cannot use these adapters.
                var dependencies = mongo
                        ? List.of(Agent.class, NoSQLCollector.class)
                        : List.of(Agent.class, Sidequest.class, ServletForm.class, DecoyWriteResult.class);
                for (Class<?> dependency : dependencies) {
                    if (Class.forName(dependency.getName(), false, loader) != dependency) {
                        throw new IllegalStateException("Different class definition for " + dependency.getName());
                    }
                }
                if (!ClassInjector.UsingReflection.isAvailable()) {
                    throw new IllegalStateException("Byte Buddy reflection injection is unavailable");
                }
                new ClassInjector.UsingReflection(loader, domain)
                        .injectRaw(auxiliaryTypes, ClassFileLocator.ForClassLoader.of(Agent.class.getClassLoader()));
            } catch (ClassNotFoundException | RuntimeException | LinkageError e) {
                if (failedLoaders.add(loader)) {
                    logger.warn("Could not load Zen adapters for %s: %s", type.getName(), e.toString());
                }
            }
        }
    }

    private static void setAikidoSysProperties() {
        String pathToAgentJar =
                Agent.class.getProtectionDomain().getCodeSource().getLocation().getPath();
        String pathToAikidoDirectory = new File(pathToAgentJar).getParent();
        String jarPath = "file:" + pathToAikidoDirectory + "/agent_api.jar";
        System.setProperty("AIK_agent_api_jar", jarPath);
    }
}
