package dev.aikido.agent.bootstrap;

import java.io.IOException;

/** Links an optional helper against the framework's classes, including in Boot nested jars. */
public final class ApplicationHelperLoader extends ClassLoader {
    private final String helperName;

    public ApplicationHelperLoader(ClassLoader applicationLoader, String helperName) {
        super(applicationLoader);
        this.helperName = helperName;
    }

    @Override
    protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (!name.equals(helperName) && !name.startsWith(helperName + "$")) {
            return super.loadClass(name, resolve);
        }
        Class<?> helper = findLoadedClass(name);
        if (helper == null) {
            String resource = "/" + name.replace('.', '/') + ".class";
            try (var stream = ApplicationHelperLoader.class.getResourceAsStream(resource)) {
                if (stream == null) {
                    throw new ClassNotFoundException(name);
                }
                byte[] bytes = stream.readAllBytes();
                helper = defineClass(name, bytes, 0, bytes.length);
            } catch (IOException failure) {
                throw new ClassNotFoundException(name, failure);
            }
        }
        if (resolve) {
            resolveClass(helper);
        }
        return helper;
    }
}
