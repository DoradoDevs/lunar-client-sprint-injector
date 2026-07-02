package com.sprintinjector.injector;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.CodeSource;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.swing.SwingUtilities;

import com.sprintinjector.common.IpcPaths;

/**
 * Entry point for the SprintInjector executable.
 *
 * Flow:
 *   1. Locate native-loader.exe and bootstrap.dll on disk (sibling to the
 *      injector jar, or build/native/ when running from the repo).
 *   2. Discover Lunar Client's javaw.exe PID via ProcessHandle.
 *   3. Spawn native-loader.exe with (PID, bootstrap.dll path). It does
 *      Win32 OpenProcess + VirtualAllocEx + WriteProcessMemory +
 *      CreateRemoteThread(LoadLibraryW) to load bootstrap.dll inside Lunar.
 *   4. Open the Swing control panel.
 *
 * Once bootstrap.dll is loaded it acquires JVMTI, adds the agent jar to the
 * system class loader search, and invokes the Java agent, which registers an
 * ASM {@code ClassFileTransformer} and retransforms the target Minecraft
 * movement classes. Diagnostic markers are written under
 * {@code %APPDATA%\SprintInjector\} at each step for troubleshooting.
 */
public final class Injector {

    /** Fat-jar name produced by the agent module's shadowJar task. */
    private static final String AGENT_JAR = "sprint-injector-agent.jar";

    private Injector() {}

    public static void main(String[] args) {
        System.out.println("SprintInjector injector v0.1.0 starting...");

        Path loaderExe;
        Path bootstrapDll;
        Path agentJar;
        try {
            loaderExe = locateNativeArtifact("native-loader.exe");
            bootstrapDll = locateNativeArtifact("bootstrap.dll");
            agentJar = locateAgentJar();
        } catch (IOException e) {
            System.err.println("SprintInjector: " + e.getMessage());
            SwingUtilities.invokeLater(InjectorGui::show);
            return;
        }
        System.out.println("  loader    = " + loaderExe);
        System.out.println("  bootstrap = " + bootstrapDll);
        System.out.println("  agentJar  = " + agentJar);

        Optional<ProcessHandle> lunar = findLunarProcess();
        if (lunar.isEmpty()) {
            System.err.println(
                "SprintInjector: no Lunar Client JVM found. Start Lunar (1.8.9 profile), "
                + "then re-run SprintInjector.");
            SwingUtilities.invokeLater(InjectorGui::show);
            return;
        }
        long pid = lunar.get().pid();
        System.out.println("  Lunar PID = " + pid);

        try {
            writeInjectProperties(agentJar, pid);
        } catch (IOException e) {
            System.err.println("SprintInjector: failed to write inject.properties: " + e);
            SwingUtilities.invokeLater(InjectorGui::show);
            return;
        }

        // Stage bootstrap.dll into a per-launch path so Windows file locks
        // (Lunar holds an exclusive lock on the DLL it loaded last time and
        // won't release it until Lunar exits) don't prevent rebuild + reinject.
        Path stagedDll;
        try {
            stagedDll = stageBootstrapDll(bootstrapDll);
            System.out.println("  staged    = " + stagedDll);
        } catch (IOException e) {
            System.err.println("SprintInjector: failed to stage bootstrap.dll: " + e);
            SwingUtilities.invokeLater(InjectorGui::show);
            return;
        }

        int rc = spawnNativeLoader(loaderExe, pid, stagedDll);
        if (rc != 0) {
            System.err.println("SprintInjector: native-loader exited " + rc + " (injection failed).");
        } else {
            System.out.println("SprintInjector: native injection completed (rc=0).");
        }

        SwingUtilities.invokeLater(InjectorGui::show);
    }

    /**
     * Write the inject.properties handoff file before launching the loader.
     * bootstrap.dll reads this from its worker thread (after DllMain returns,
     * to stay out of the loader lock) to learn the agent.jar path and the
     * Lunar PID it's running inside of.
     */
    private static void writeInjectProperties(Path agentJar, long lunarPid) throws IOException {
        Path dir = IpcPaths.baseDir();
        Files.createDirectories(dir);
        Path props = dir.resolve("inject.properties");
        // Java .properties format escapes backslashes as \\. The Rust-side
        // parser reverses that.
        String content = "agentJarPath=" + agentJar.toAbsolutePath().toString().replace("\\", "\\\\") + "\n"
            + "lunarPid=" + lunarPid + "\n"
            + "schemaVersion=1\n";
        Files.writeString(props, content, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        System.out.println("  inject.properties -> " + props);
    }

    /**
     * Copy bootstrap.dll into {@code %APPDATA%\SprintInjector\runtime\} with a
     * timestamped name. Always uses a fresh path because Windows refuses to
     * fire {@code DllMain} again for a module already loaded from the same
     * path — and Lunar holds every prior DLL until it exits. Old staged
     * DLLs accumulate (~135 KB each); pruned on first launch of each day.
     */
    private static Path stageBootstrapDll(Path source) throws IOException {
        Path stagingDir = IpcPaths.baseDir().resolve("runtime");
        Files.createDirectories(stagingDir);
        pruneOldStagedDlls(stagingDir);
        String stamp = Long.toString(System.currentTimeMillis());
        Path target = stagingDir.resolve("bootstrap-" + stamp + ".dll");
        Files.copy(source, target);
        return target.toAbsolutePath().normalize();
    }

    private static void pruneOldStagedDlls(Path stagingDir) {
        long cutoff = System.currentTimeMillis() - 24L * 3600_000L;
        try (var entries = Files.list(stagingDir)) {
            entries
                .filter(p -> p.getFileName().toString().startsWith("bootstrap-"))
                .filter(p -> p.getFileName().toString().endsWith(".dll"))
                .filter(p -> {
                    try { return Files.getLastModifiedTime(p).toMillis() < cutoff; }
                    catch (IOException e) { return false; }
                })
                .forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
        } catch (IOException ignored) {
            // staging dir likely doesn't exist on first launch; harmless
        }
    }

    private static Path locateAgentJar() throws IOException {
        // Same search strategy as native artifacts, but looking for the agent jar.
        List<Path> candidates = new java.util.ArrayList<>();
        try {
            CodeSource cs = Injector.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                Path jar = Path.of(cs.getLocation().toURI());
                Path jarDir = jar.getParent();
                if (jarDir != null) {
                    // Same directory as the injector jar (production layout).
                    candidates.add(jarDir.resolve(AGENT_JAR));
                    // Sibling module (dev layout): ../../../agent/build/libs/...
                    candidates.add(jarDir.resolve("../../../agent/build/libs/" + AGENT_JAR).normalize());
                }
            }
        } catch (URISyntaxException ignored) {}
        // CWD-relative fallbacks (running via `java -jar` from the repo root).
        candidates.add(Path.of("agent/build/libs", AGENT_JAR));
        candidates.add(Path.of(AGENT_JAR));
        for (Path c : candidates) {
            if (Files.isRegularFile(c)) {
                return c.toAbsolutePath().normalize();
            }
        }
        throw new IOException(
            "missing sprint-injector-agent.jar. Run `gradle build` first. Searched: " + candidates);
    }

    /**
     * Locate native-loader.exe or bootstrap.dll on disk. Search order:
     *   1. Same directory as the running jar (production layout).
     *   2. &lt;repoRoot&gt;/build/native/  (dev layout when running fat jar from
     *      injector/build/libs/).
     *   3. ./build/native/  (running from repo root via `java -jar`).
     */
    private static Path locateNativeArtifact(String name) throws IOException {
        for (Path candidate : candidateLocations(name)) {
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IOException(
            "missing " + name + ". Run `gradle buildNative` first, or place it next to "
            + "the injector jar. Searched: " + candidateLocations(name));
    }

    private static List<Path> candidateLocations(String name) {
        List<Path> out = new java.util.ArrayList<>();
        try {
            CodeSource cs = Injector.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                Path jar = Path.of(cs.getLocation().toURI());
                Path jarDir = jar.getParent();
                if (jarDir != null) {
                    // Same dir as jar
                    out.add(jarDir.resolve(name));
                    // ../../../build/native/  (from injector/build/libs/)
                    Path repoNative = jarDir.resolve("../../../build/native").normalize().resolve(name);
                    out.add(repoNative);
                }
            }
        } catch (URISyntaxException ignored) {}
        // CWD-relative fallback
        out.add(Path.of("build/native").resolve(name));
        out.add(Path.of(name));
        return out;
    }

    /**
     * Find the Lunar Client JVM process.
     *
     * Match on the executable PATH primarily — Lunar runs from its bundled
     * JRE under {@code %USERPROFILE%\.lunarclient\jre\...\bin\javaw.exe},
     * so the path itself contains "lunarclient". On Windows {@code
     * ProcessHandle.info().commandLine()} is unreliable and often returns
     * empty even for own-user processes, so we don't rely on it.
     *
     * Dumps all java(w).exe candidates to stdout when no match is found so
     * we can see what the JVM-level view of the process table looks like
     * vs. what tools like jps or WMI show.
     */
    private static Optional<ProcessHandle> findLunarProcess() {
        List<ProcessHandle> javaProcs;
        try (Stream<ProcessHandle> all = ProcessHandle.allProcesses()) {
            javaProcs = all
                .filter(p -> {
                    String cmd = p.info().command().orElse("").toLowerCase(Locale.ROOT);
                    return cmd.endsWith("javaw.exe") || cmd.endsWith("java.exe");
                })
                .collect(Collectors.toList());
        }

        Optional<ProcessHandle> match = javaProcs.stream()
            .filter(p -> {
                String cmd = p.info().command().orElse("").toLowerCase(Locale.ROOT);
                String line = p.info().commandLine().orElse("").toLowerCase(Locale.ROOT);
                return cmd.contains("lunarclient")
                    || cmd.contains("\\.lunar")
                    || line.contains("lunarclient")
                    || line.contains("com.moonsworth");
            })
            .findFirst();

        if (match.isEmpty()) {
            System.err.println("SprintInjector: scanned " + javaProcs.size()
                + " java(w).exe processes, no Lunar match. Candidates:");
            for (ProcessHandle p : javaProcs) {
                System.err.println("  PID=" + p.pid()
                    + " cmd=" + p.info().command().orElse("<unknown>")
                    + " line=" + p.info().commandLine().orElse("<unknown>"));
            }
        }
        return match;
    }

    private static int spawnNativeLoader(Path loaderExe, long pid, Path bootstrapDll) {
        ProcessBuilder pb = new ProcessBuilder(
            loaderExe.toString(),
            Long.toString(pid),
            bootstrapDll.toString()
        );
        pb.inheritIO();
        try {
            Process p = pb.start();
            return p.waitFor();
        } catch (IOException | InterruptedException e) {
            System.err.println("SprintInjector: failed to run native-loader: " + e);
            return -1;
        }
    }
}
