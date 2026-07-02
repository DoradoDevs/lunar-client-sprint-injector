package com.sprintinjector.common;

/**
 * Runtime-tunable config shared across modules. The GUI writes this to
 * %APPDATA%/SprintInjector/config.json. The agent watches the file and re-reads
 * on change so slider edits land without restarting Lunar.
 *
 * Volatile fields so the agent's transformer threads see updates immediately.
 */
public final class Config {

    public static volatile float diagonalBoost = 1.15f;

    public static volatile boolean omniSprintEnabled = true;

    public static volatile boolean diagonalBoostEnabled = true;

    /**
     * GUI sets this to true via config.json to request the agent revert all
     * bytecode patches. Agent clears it after the revert completes and writes
     * a status.json ACK.
     */
    public static volatile boolean unloadRequested = false;

    private Config() {}
}
