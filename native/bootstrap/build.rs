// Compiles src/jvmti_bridge.c so we can call JVMTI functions the normal C way
// (the JVMTI function table has ~150 entries; hand-rolling vtable indices in
// Rust is error-prone). Needs JAVA_HOME pointing at a JDK whose include/
// directory contains jvmti.h and jni.h — any modern OpenJDK works.

use std::path::PathBuf;

fn main() {
    println!("cargo:rerun-if-changed=src/jvmti_bridge.c");
    println!("cargo:rerun-if-env-changed=JAVA_HOME");

    let java_home = std::env::var("JAVA_HOME").unwrap_or_else(|_| {
        panic!(
            "JAVA_HOME must be set so bootstrap.dll can find jvmti.h / jni.h. \
             Point it at any JDK install (the JVMTI 1.2 ABI is stable across \
             JDK versions, so the headers don't need to match Lunar's bundled JRE)."
        );
    });

    let include = PathBuf::from(&java_home).join("include");
    let include_win32 = include.join("win32");

    if !include.join("jvmti.h").exists() {
        panic!(
            "JVMTI header not found at {:?}. JAVA_HOME={} appears to point at a JRE, \
             not a JDK. Use a JDK install.",
            include.join("jvmti.h"),
            java_home
        );
    }

    cc::Build::new()
        .file("src/jvmti_bridge.c")
        .include(&include)
        .include(&include_win32)
        .warnings(true)
        .compile("jvmti_bridge");
}
