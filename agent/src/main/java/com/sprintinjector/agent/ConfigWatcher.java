package com.sprintinjector.agent;

import com.sprintinjector.common.Config;
import com.sprintinjector.common.IpcPaths;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Background thread that watches {@code %APPDATA%\SprintInjector\config.json}
 * and updates {@link Config} static fields whenever the file changes. The
 * GUI (running in the injector process) writes the file on slider release;
 * we read it on every modify event and the patched bytecode picks up the
 * new value on its next call (volatile field reads in
 * {@link DiagonalBoostTransformer}'s GETSTATIC).
 *
 * Daemon thread — does not block JVM shutdown. Started from
 * {@link Bootstrap#boot} during agent init.
 */
public final class ConfigWatcher implements Runnable {

    private static final Pattern BOOST_RE =
        Pattern.compile("\"diagonalBoost\"\\s*:\\s*([0-9.]+)");
    private static final Pattern OMNI_RE =
        Pattern.compile("\"omniSprintEnabled\"\\s*:\\s*(true|false)");
    private static final Pattern DIAG_EN_RE =
        Pattern.compile("\"diagonalBoostEnabled\"\\s*:\\s*(true|false)");
    private static final Pattern UNLOAD_RE =
        Pattern.compile("\"unloadRequested\"\\s*:\\s*(true|false)");

    private static volatile boolean started = false;

    public static synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(new ConfigWatcher(), "SprintInjector-ConfigWatcher");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void run() {
        Path dir = IpcPaths.baseDir();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            System.err.println("[SprintInjector] ConfigWatcher: cannot create " + dir + ": " + e);
            return;
        }

        // Initial read — apply whatever's in config.json right now (if any).
        readConfig();

        try (WatchService ws = FileSystems.getDefault().newWatchService()) {
            dir.register(ws,
                StandardWatchEventKinds.ENTRY_MODIFY,
                StandardWatchEventKinds.ENTRY_CREATE);

            System.out.println("[SprintInjector] ConfigWatcher: watching " + dir);

            while (!Thread.currentThread().isInterrupted()) {
                WatchKey key;
                try {
                    key = ws.take();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                boolean configTouched = false;
                for (WatchEvent<?> evt : key.pollEvents()) {
                    Object ctx = evt.context();
                    if (ctx instanceof Path && "config.json".equals(((Path) ctx).toString())) {
                        configTouched = true;
                    }
                }
                if (configTouched) readConfig();
                if (!key.reset()) break;
            }
        } catch (IOException e) {
            System.err.println("[SprintInjector] ConfigWatcher: watch failed: " + e);
        }
    }

    private static void readConfig() {
        Path config = IpcPaths.configFile();
        if (!Files.exists(config)) return;
        try {
            String json = Files.readString(config);

            Matcher m = BOOST_RE.matcher(json);
            if (m.find()) {
                float v = Float.parseFloat(m.group(1));
                if (v != Config.diagonalBoost) {
                    Config.diagonalBoost = v;
                    // Patched bytecode reads from System.getProperty (bootstrap
                    // classloader, visible from Lunar's Genesis loader). Keep
                    // both in sync.
                    System.setProperty("sprintinjector.diagonalBoost", Float.toString(v));
                    System.out.println("[SprintInjector] config: diagonalBoost = " + v);
                }
            }

            m = OMNI_RE.matcher(json);
            if (m.find()) Config.omniSprintEnabled = Boolean.parseBoolean(m.group(1));

            m = DIAG_EN_RE.matcher(json);
            if (m.find()) Config.diagonalBoostEnabled = Boolean.parseBoolean(m.group(1));

            m = UNLOAD_RE.matcher(json);
            if (m.find()) Config.unloadRequested = Boolean.parseBoolean(m.group(1));
        } catch (IOException | NumberFormatException e) {
            System.err.println("[SprintInjector] ConfigWatcher: failed to parse " + config + ": " + e);
        }
    }
}
