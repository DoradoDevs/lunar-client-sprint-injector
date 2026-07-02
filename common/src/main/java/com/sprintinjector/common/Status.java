package com.sprintinjector.common;

/**
 * Snapshot of the agent's runtime state, written to status.json after every
 * transition (loaded, patched, unload-acked) so the GUI can render current
 * state without polling the JVM directly.
 *
 * Stub for deliverable #2; real (de)serialization lands in deliverable #3.
 */
public final class Status {

    public long lunarPid;
    public String lunarJreVersion;
    public boolean attached;
    public boolean omniSprintPatched;
    public boolean diagonalBoostPatched;
    public String lastEvent;
    public long lastEventEpochMillis;

    public Status() {}
}
