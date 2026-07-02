package com.sprintinjector.common;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Resolves the directory used to exchange config / status JSON between the
 * GUI (in the injector process) and the agent (in Lunar's JVM).
 *
 * Windows MVP: %APPDATA%/SprintInjector/
 * Non-Windows: ~/.config/SprintInjector/  (out of scope for now)
 */
public final class IpcPaths {

    public static final String DIR_NAME = "SprintInjector";
    public static final String CONFIG_FILE = "config.json";
    public static final String STATUS_FILE = "status.json";
    public static final String PRESENCE_FILE = "agent.pid";

    private IpcPaths() {}

    public static Path baseDir() {
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isEmpty()) {
            return Paths.get(appData, DIR_NAME);
        }
        String home = System.getProperty("user.home", ".");
        return Paths.get(home, ".config", DIR_NAME);
    }

    public static Path configFile() {
        return baseDir().resolve(CONFIG_FILE);
    }

    public static Path statusFile() {
        return baseDir().resolve(STATUS_FILE);
    }

    /** Written by the agent on agentmain so the injector can detect "already loaded". */
    public static Path presenceFile() {
        return baseDir().resolve(PRESENCE_FILE);
    }
}
