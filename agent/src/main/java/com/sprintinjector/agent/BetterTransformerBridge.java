package com.sprintinjector.agent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/**
 * Static delegate called from bootstrap.dll's JVMTI ClassFileLoadHook
 * callback. Walks the registered transformer chain and returns either the
 * transformed bytes or null (no change).
 *
 * Signature MUST match what bootstrap.dll resolves via {@code GetStaticMethodID}:
 * {@code applyTransformers(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;Ljava/security/ProtectionDomain;[B)[B}.
 */
public final class BetterTransformerBridge {

    private BetterTransformerBridge() {}

    public static byte[] applyTransformers(
        ClassLoader loader,
        String className,
        Class<?> classBeingRedefined,
        ProtectionDomain protectionDomain,
        byte[] classfileBuffer
    ) {
        if (classfileBuffer == null || classfileBuffer.length == 0) return null;

        byte[] current = classfileBuffer;
        boolean anyChange = false;

        for (ClassFileTransformer t : BetterInstrumentation.INSTANCE.getTransformers()) {
            try {
                byte[] out = t.transform(loader, className, classBeingRedefined, protectionDomain, current);
                if (out != null && out != current) {
                    current = out;
                    anyChange = true;
                }
            } catch (Throwable e) {
                // A failing transformer must NEVER break class loading. Log and continue.
                System.err.println("[SprintInjector] transformer " + t.getClass().getName()
                    + " threw on " + className + ":");
                e.printStackTrace();
            }
        }

        return anyChange ? current : null;
    }
}
