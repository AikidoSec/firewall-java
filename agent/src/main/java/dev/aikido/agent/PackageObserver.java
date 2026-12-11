package dev.aikido.agent;

import dev.aikido.agent_api.helpers.packages.RuntimePackageCollector;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;

final class PackageObserver implements ClassFileTransformer {
    private static boolean installed;

    static synchronized void install(Instrumentation instrumentation) {
        if (installed) {
            return;
        }
        RuntimePackageCollector.start(getAgentJarLocations());
        instrumentation.addTransformer(new PackageObserver(), false);
        installed = true;
        for (Class<?> loadedClass : instrumentation.getAllLoadedClasses()) {
            observe(loadedClass);
        }
    }

    private static List<String> getAgentJarLocations() {
        List<String> locations = new ArrayList<>();
        try {
            locations.add(PackageObserver.class
                    .getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toString());
        } catch (Throwable ignored) {
            // Without a code source we can't tell which jar is ours.
        }
        String agentApiJar = System.getProperty("AIK_agent_api_jar");
        if (agentApiJar != null) {
            locations.add(agentApiJar);
        }
        return locations;
    }

    private static void observe(Class<?> loadedClass) {
        try {
            RuntimePackageCollector.observeClass(loadedClass.getName(), loadedClass.getProtectionDomain());
        } catch (Throwable ignored) {
            // Package reporting must never interfere with agent startup.
        }
    }

    @Override
    public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        RuntimePackageCollector.observeClass(className, protectionDomain);
        return null;
    }
}
