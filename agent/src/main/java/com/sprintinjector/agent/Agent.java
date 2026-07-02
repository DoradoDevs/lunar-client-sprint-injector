package com.sprintinjector.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Agent payload. Called from {@link Bootstrap#boot} after bootstrap.dll has
 * (a) acquired JVMTI, (b) wired BetterInstrumentation's native methods,
 * (c) registered the JVMTI ClassFileLoadHook → BetterTransformerBridge,
 * (d) added our jar to the system class loader search.
 *
 * Strategy: Lunar uses MCP-deobfuscated names for Minecraft classes (visible
 * in stack traces as {@code Genesis/net.minecraft...} paths), so we don't
 * need structural pattern matching to find the sprint gate — we can look up
 * {@code net.minecraft.client.entity.EntityPlayerSP} directly. Retransforming
 * 12000+ classes brute-force overwhelmed the JVM in the previous iteration;
 * we now target only a curated short list.
 */
public final class Agent {

    private Agent() {}

    /**
     * Curated target classes. EntityPlayerSP is where the sprint gate lives
     * in vanilla 1.8.9. EntityLivingBase is the diagonal-boost target for
     * deliverable #5 (kept here so a single retransform pass covers both).
     */
    private static final List<String> TARGET_CLASS_NAMES = List.of(
        "net.minecraft.client.entity.EntityPlayerSP",
        "net.minecraft.client.entity.AbstractClientPlayer",
        "net.minecraft.entity.player.EntityPlayer",
        "net.minecraft.entity.EntityLivingBase"
    );

    public static void agentmain(
        BetterInstrumentation inst,
        String agentJarPath,
        String jreVersion,
        long lunarPid
    ) {
        System.out.println("[SprintInjector] HELLO from Agent.agentmain"
            + " — jre=" + jreVersion
            + " lunarPid=" + lunarPid);

        BetterInstrumentation reg = BetterInstrumentation.INSTANCE;
        DiagonalBoostTransformer diag = new DiagonalBoostTransformer();
        reg.addTransformer(diag);
        System.out.println("[SprintInjector] registered DiagonalBoostTransformer (target: "
            + "EntityLivingBase.moveEntityWithHeading, boost: 1.15x on diagonal sprint)");

        Class<?>[] all = reg.getAllLoadedClasses();
        System.out.println("[SprintInjector] JVMTI sees " + all.length + " loaded classes total");

        List<Class<?>> targets = new ArrayList<>();
        List<String> seenLoaded = new ArrayList<>();
        for (Class<?> c : all) {
            String n = c.getName();
            if (TARGET_CLASS_NAMES.contains(n)) {
                targets.add(c);
                seenLoaded.add(n);
            }
        }
        System.out.println("[SprintInjector] target classes currently loaded: " + seenLoaded);

        if (targets.isEmpty()) {
            System.out.println("[SprintInjector] no targets found. Will patch on future class loads.");
            return;
        }

        long start = System.currentTimeMillis();
        for (Class<?> t : targets) {
            try {
                System.out.println("[SprintInjector] retransforming " + t.getName());
                reg.retransform(t);
            } catch (Throwable e) {
                System.err.println("[SprintInjector] retransform of " + t.getName() + " failed: " + e);
            }
        }
        long elapsedMs = System.currentTimeMillis() - start;

        System.out.println("[SprintInjector] retransform of " + targets.size()
            + " targets done in " + elapsedMs + "ms");

        if (!diag.getPatched().isEmpty()) {
            System.out.println("[SprintInjector] DiagonalBoostTransformer patched:");
            for (String s : diag.getPatched()) System.out.println("    " + s);
        } else {
            System.err.println("[SprintInjector] WARNING: DiagonalBoostTransformer found no moveFlying call sites to patch. Speed boost will not apply.");
        }

        System.out.println("[SprintInjector] transformers remain registered for future class loads");
    }
}
