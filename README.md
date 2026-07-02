# lunar-client-sprint-injector

A runtime JVM-injection movement mod for **Lunar Client** (Minecraft 1.8.9).
It DLL-injects into Lunar's running JVM and uses ASM bytecode retransformation
to add an **omni-directional (diagonal) sprint** with a live-tunable diagonal
speed boost, controlled from a small Swing panel.

This is a technical demonstration of DLL injection, JVMTI, JNI, the Java
Instrumentation API, and ASM class transformation working end to end against a
proprietary Java application that disables the standard JVM attach mechanism.

> ### Read this before using it
>
> This tool modifies a third-party game client at runtime to gain a movement
> advantage. Using it:
>
> - **violates the Lunar Client (Moonsworth) EULA** and the terms of service of
>   most Minecraft servers (Hypixel and any server running NoCheatPlus / AAC /
>   Vulcan / Watchdog **will** detect and ban it — there is no anti-cheat
>   evasion here, and that is by design);
> - is intended for **single-player / LAN / private-server experimentation with
>   your own client only**.
>
> It is published as an educational reference for JVM internals and bytecode
> instrumentation. You are responsible for how you use it. The authors accept
> no liability (see [LICENSE](LICENSE)).

## Platform

**Windows only.** The injection path relies on the Win32 API
(`OpenProcess` / `VirtualAllocEx` / `WriteProcessMemory` / `CreateRemoteThread`)
and `JNI_GetCreatedJavaVMs` + JVMTI inside the target process.

## How it works

Lunar launches its JVM with `-XX:+DisableAttachMechanism`, which blocks the
normal `VirtualMachine.attach(...)` route but **not** in-process JVMTI agent
loading. So the flow is:

1. **`injector/`** (Java, runnable jar) — the executable you launch after Lunar
   is open. It locates `native-loader.exe` and `bootstrap.dll`, finds Lunar's
   `javaw.exe` PID via `ProcessHandle`, writes a small `inject.properties`
   handoff file, spawns the loader, then opens the control panel.
2. **`native/loader/`** (Rust → `native-loader.exe`) — performs the classic
   Win32 remote-thread DLL injection to load `bootstrap.dll` into Lunar's
   process.
3. **`native/bootstrap/`** (Rust cdylib + C bridge → `bootstrap.dll`) — from a
   worker thread it grabs the running `JavaVM` via `JNI_GetCreatedJavaVMs`,
   obtains a JVMTI environment, adds the agent jar to the system class loader
   search, registers a `ClassFileLoadHook`, and calls the Java agent's entry
   point.
4. **`agent/`** (Java + ASM) — registers a `ClassFileTransformer` and
   retransforms a curated short list of Minecraft movement classes. The
   diagonal-sprint gate and the diagonal speed multiplier are patched directly
   into the bytecode.
5. **`common/`** — shared config model, status model, IPC paths, mappings
   loader.

The GUI and agent communicate through JSON files under
`%APPDATA%\SprintInjector\` (`config.json`, `status.json`, `agent.pid`,
`inject.properties`). Moving the boost slider rewrites `config.json`; a
`WatchService` in the agent picks up the change and the patched bytecode reads
the new multiplier from a JVM system property on its next movement tick — no
re-injection required.

## Configuration

This tool has **no network access, no API keys, and no environment variables**.
There is nothing to put in a `.env` file. All runtime state lives locally under
`%APPDATA%\SprintInjector\`. The only tunable is the diagonal boost multiplier
(1.00x-2.00x), set live from the control panel.

## Prerequisites

- **JDK 17+** on `JAVA_HOME` (Temurin 21 tested). A JDK — not a JRE — is
  required because the native build compiles against `jni.h` / `jvmti.h` from
  `$JAVA_HOME/include`.
- **Rust** (stable) + `cargo` on `PATH`, MSVC target (`rustc`/`cargo` 1.93
  tested).
- **Gradle 8.4+** once, only to generate the wrapper (or use the checked-in
  wrapper directly).

## Build

Generate the Gradle wrapper the first time (if you are not using the committed
one):

```powershell
gradle wrapper --gradle-version 8.10
```

Then build everything (Java modules + the native artifacts via `cargo`):

```powershell
.\gradlew build
```

Outputs:

| Artifact | Path |
| --- | --- |
| Injector fat jar | `injector/build/libs/sprint-injector.jar` |
| Agent fat jar (with `Agent-Class` + `Can-Retransform-Classes` manifest) | `agent/build/libs/sprint-injector-agent.jar` |
| Native loader | `build/native/native-loader.exe` |
| Bootstrap DLL | `build/native/bootstrap.dll` |

You can also build only the native side with `.\gradlew buildNative`.

### Mappings

The 1.8.9 transformer targets MCP-deobfuscated class/method names, which Lunar
exposes directly, so no external mapping files are required to run. If you want
to vendor the Forge MCP mapping bundle for other versions, see
[`agent/src/main/resources/mappings/1.8.9/README.md`](agent/src/main/resources/mappings/1.8.9/README.md)
and confirm the mapping license permits redistribution before committing it.

## Run

1. Launch Lunar Client (1.8.9 profile) and get into a world.
2. From the repo root:

   ```powershell
   java -jar injector\build\libs\sprint-injector.jar
   ```

3. The injector finds Lunar's PID, injects the bootstrap DLL, loads the agent,
   and opens the control panel. A confirmation line prints to Lunar's stdout
   (visible in Lunar's `latest.log`), and diagnostic markers are written under
   `%APPDATA%\SprintInjector\`.

## Scope notes

- No anti-cheat evasion, no jar obfuscation, no process hiding.
- Detected and banned by any competent server-side anti-cheat — accepted, not a
  bug.
- Only the 1.8.9 movement classes are targeted today.

## Project layout

```
common/    shared config/status/IPC/mappings model
agent/     Java agent + ASM transformers (runs inside Lunar's JVM)
injector/  Swing launcher + Win32 orchestration (runs in its own JVM)
native/
  loader/     native-loader.exe  (Win32 remote-thread DLL injection)
  bootstrap/  bootstrap.dll       (JNI/JVMTI bridge + C hook glue)
```

## License

[MIT](LICENSE)
