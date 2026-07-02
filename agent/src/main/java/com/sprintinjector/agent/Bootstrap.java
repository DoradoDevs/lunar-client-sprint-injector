package com.sprintinjector.agent;

import com.sprintinjector.common.IpcPaths;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * JNI entry point called by bootstrap.dll once it has:
 *   - acquired the running JavaVM via {@code JNI_GetCreatedJavaVMs}
 *   - obtained a JVMTI environment and enabled retransform capabilities
 *   - added the agent jar to the system class loader search path
 *
 * The native side resolves us via {@code FindClass(com/sprintinjector/agent/Bootstrap)}
 * and {@code GetStaticMethodID("boot", "(Ljava/lang/String;Ljava/lang/String;J)V")},
 * then calls us. Stage 2: we wire up a minimal {@link BetterInstrumentation},
 * invoke {@link Agent#agentmain(BetterInstrumentation, String, String, long)},
 * write a status.json the GUI can poll, and return.
 *
 * Anything thrown here will surface via {@code ExceptionDescribe} in
 * bootstrap.dll's worker thread (visible in Lunar's stdout/log).
 */
public final class Bootstrap {

    private Bootstrap() {}

    /**
     * Native entry point. Signature {@code (Ljava/lang/String;Ljava/lang/String;J)V}.
     *
     * @param agentJarPath  absolute path to sprint-injector-agent.jar (already on
     *                      the system class loader search by the time we're called)
     * @param jreVersion    value of the {@code java.version} system property,
     *                      read from JVMTI by bootstrap.dll
     * @param lunarPid      PID of the Lunar JVM we're running inside
     */
    public static void boot(String agentJarPath, String jreVersion, long lunarPid) {
        System.out.println("[SprintInjector] Bootstrap.boot entered: agentJar="
            + agentJarPath + ", jre=" + jreVersion + ", lunarPid=" + lunarPid);

        try {
            // Seed the system property with the default value BEFORE any
            // movement tick can fire. Patched bytecode reads this every
            // diagonal-sprint tick; if it's null/absent the patched code
            // would use its hardcoded fallback ("1.15") which is fine but
            // less surprising if it always has a real value.
            System.setProperty("sprintinjector.diagonalBoost",
                Float.toString(com.sprintinjector.common.Config.diagonalBoost));

            // Start the config file watcher BEFORE agentmain so that any
            // existing config.json values are applied before the first
            // retransform runs.
            ConfigWatcher.start();

            // Use the shared singleton so bootstrap.dll's ClassFileLoadHook
            // bridge sees the same transformer list Agent registers into.
            Agent.agentmain(BetterInstrumentation.INSTANCE, agentJarPath, jreVersion, lunarPid);

            writeStatus(lunarPid, jreVersion, "loaded");
            writePresence(lunarPid);

            System.out.println("[SprintInjector] Bootstrap.boot completed successfully");
        } catch (Throwable t) {
            System.err.println("[SprintInjector] Bootstrap.boot failed:");
            t.printStackTrace();
            try {
                writeStatus(lunarPid, jreVersion, "error: " + t.getClass().getSimpleName());
            } catch (IOException io) {
                // swallow — already in a failure path
            }
        }
    }

    private static void writeStatus(long lunarPid, String jreVersion, String event)
        throws IOException
    {
        Path dir = IpcPaths.baseDir();
        Files.createDirectories(dir);
        // Hand-rolled JSON — no dependency required for this shape.
        String json = String.format(
            "{%n"
            + "  \"attached\": true,%n"
            + "  \"lunarPid\": %d,%n"
            + "  \"jreVersion\": \"%s\",%n"
            + "  \"lastEvent\": \"%s\",%n"
            + "  \"lastEventEpochMillis\": %d%n"
            + "}%n",
            lunarPid,
            escape(jreVersion),
            escape(event),
            Instant.now().toEpochMilli()
        );
        Files.writeString(IpcPaths.statusFile(), json,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static void writePresence(long lunarPid) throws IOException {
        Files.writeString(IpcPaths.presenceFile(), Long.toString(lunarPid),
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
