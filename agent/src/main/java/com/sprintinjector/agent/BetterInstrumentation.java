package com.sprintinjector.agent;

import java.lang.instrument.ClassFileTransformer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Transformer registry + JVMTI bridge. Native methods are implemented in
 * bootstrap.dll and wired up by {@code RegisterNatives} during the boot
 * sequence (before {@link Bootstrap#boot} returns control to Java).
 *
 * One global instance per JVM, kept in {@link #INSTANCE} so the C-side
 * {@link BetterTransformerBridge#applyTransformers} can reach it.
 */
public final class BetterInstrumentation {

    public static final BetterInstrumentation INSTANCE = new BetterInstrumentation();

    private final List<ClassFileTransformer> transformers = new CopyOnWriteArrayList<>();

    public void addTransformer(ClassFileTransformer t) {
        transformers.add(t);
    }

    public boolean removeTransformer(ClassFileTransformer t) {
        return transformers.remove(t);
    }

    public List<ClassFileTransformer> getTransformers() {
        return List.copyOf(transformers);
    }

    /**
     * Trigger JVMTI {@code RetransformClasses} on the given classes. The
     * ClassFileLoadHook (registered in bootstrap.dll) will fire for each,
     * delegating to {@link BetterTransformerBridge#applyTransformers}.
     */
    public void retransform(Class<?>... classes) {
        if (classes == null || classes.length == 0) return;
        nativeRetransform(classes);
    }

    /** All classes currently known to JVMTI. */
    public Class<?>[] getAllLoadedClasses() {
        Class<?>[] all = nativeGetAllLoadedClasses();
        return all != null ? all : new Class<?>[0];
    }

    public boolean isModifiableClass(Class<?> c) {
        return c != null && nativeIsModifiableClass(c);
    }

    /**
     * Convenience: snapshot of loaded classes, filtered to ones the JVMTI
     * thinks we can retransform AND whose name isn't from a system /
     * library package we know we don't want to touch.
     */
    public List<Class<?>> getRetransformCandidates() {
        Class<?>[] all = getAllLoadedClasses();
        List<Class<?>> out = new ArrayList<>(Math.max(16, all.length / 8));
        for (Class<?> c : all) {
            if (c == null) continue;
            String name = c.getName();
            if (name.startsWith("java.")) continue;
            if (name.startsWith("javax.")) continue;
            if (name.startsWith("sun.")) continue;
            if (name.startsWith("com.sun.")) continue;
            if (name.startsWith("jdk.")) continue;
            if (name.startsWith("org.objectweb.asm.")) continue;
            if (name.startsWith("kotlin.")) continue;
            if (name.startsWith("com.sprintinjector.")) continue;
            if (!isModifiableClass(c)) continue;
            out.add(c);
        }
        return out;
    }

    // --- Native methods (implemented in bootstrap.dll, wired by RegisterNatives) ---
    private static native void nativeRetransform(Class<?>[] classes);
    private static native Class<?>[] nativeGetAllLoadedClasses();
    private static native boolean nativeIsModifiableClass(Class<?> c);
}
