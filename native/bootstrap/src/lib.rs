//! SprintInjector bootstrap DLL.
//!
//! Injected into Lunar's process by native-loader.exe. Beyond calling
//! Bootstrap.boot on the Java side, it:
//!   - caches the jvmtiEnv pointer in a static so native methods called
//!     from Java can use it
//!   - registers a JVMTI ClassFileLoadHook (in the C bridge) so every class
//!     load/retransform is delegated to BetterTransformerBridge.applyTransformers
//!     on the Java side
//!   - registers three native methods on BetterInstrumentation via
//!     RegisterNatives: nativeRetransform([Class), nativeGetAllLoadedClasses(),
//!     nativeIsModifiableClass(Class) — the Java code uses these to drive
//!     JVMTI's RetransformClasses / GetLoadedClasses / IsModifiableClass.

use std::ffi::{c_char, c_void, CString};
use std::fs;
use std::os::windows::ffi::OsStrExt;
use std::path::PathBuf;
use std::ptr;
use std::sync::atomic::{AtomicPtr, Ordering};

use jni_sys::{
    jboolean, jclass, jint, jmethodID, jobjectArray, jsize, jstring, JNIEnv,
    JNINativeMethod, JNI_OK, JavaVM,
};
use windows_sys::Win32::Foundation::HANDLE;
use windows_sys::Win32::System::LibraryLoader::{GetModuleHandleW, GetProcAddress};
use windows_sys::Win32::System::SystemServices::DLL_PROCESS_ATTACH;

const JVMTI_VERSION_1_2: jint = 0x30010200;

// windows-sys 0.52 doesn't export CreateThread under Win32::System::Threading.
type LpThreadStartRoutine = Option<unsafe extern "system" fn(*mut c_void) -> u32>;

#[link(name = "kernel32")]
extern "system" {
    fn CreateThread(
        lpThreadAttributes: *const c_void,
        dwStackSize: usize,
        lpStartAddress: LpThreadStartRoutine,
        lpParameter: *mut c_void,
        dwCreationFlags: u32,
        lpThreadId: *mut u32,
    ) -> HANDLE;
    fn GetCurrentProcessId() -> u32;
}

#[link(name = "jvmti_bridge", kind = "static")]
extern "C" {
    fn bs_jvmti_enable_retransform(env: *mut c_void) -> i32;
    fn bs_jvmti_add_to_classloader_search(env: *mut c_void, jar_path: *const u8) -> i32;
    fn bs_jvmti_get_system_property(env: *mut c_void, name: *const u8, out_value: *mut *mut u8) -> i32;
    fn bs_jvmti_dealloc(env: *mut c_void, mem: *mut u8) -> i32;
    fn bs_jvmti_get_version(env: *mut c_void, out_version: *mut i32) -> i32;
    fn bs_jvmti_register_class_file_load_hook(
        env: *mut c_void,
        jni: *mut JNIEnv,
        bridge_cls: jclass,
        apply_mid: jmethodID,
        jvm: *mut JavaVM,
    ) -> i32;
    fn bs_jvmti_get_hook_failures() -> i32;
    fn bs_jvmti_retransform_classes(env: *mut c_void, count: jint, classes: *mut jclass) -> i32;
    fn bs_jvmti_get_loaded_classes(env: *mut c_void, out_count: *mut jint, out_classes: *mut *mut jclass) -> i32;
    fn bs_jvmti_is_modifiable_class(env: *mut c_void, klass: jclass, out_modifiable: *mut i32) -> i32;
}

type JniGetCreatedJavaVMsFn =
    unsafe extern "system" fn(*mut *mut JavaVM, jint, *mut jint) -> jint;

// Cached after first successful boot(). Native methods called from Java use
// these. Re-injecting (under a new DLL path) re-resolves and overwrites both.
static JVMTI_ENV: AtomicPtr<c_void> = AtomicPtr::new(ptr::null_mut());
static JAVA_VM:   AtomicPtr<JavaVM> = AtomicPtr::new(ptr::null_mut());

#[no_mangle]
#[allow(non_snake_case, clippy::missing_safety_doc)]
pub extern "system" fn DllMain(
    _hinst: *mut c_void,
    reason: u32,
    _reserved: *mut c_void,
) -> i32 {
    if reason == DLL_PROCESS_ATTACH {
        write_evidence(
            "bootstrap-loaded.marker",
            &format!(
                "bootstrap.dll DllMain ran inside PID {}\n",
                unsafe { GetCurrentProcessId() }
            ),
        );
        // Loader-lock rules forbid heavy work in DllMain. Spawn a thread.
        unsafe {
            CreateThread(
                ptr::null(),
                0,
                Some(worker_main),
                ptr::null_mut(),
                0,
                ptr::null_mut(),
            );
        }
    }
    1
}

unsafe extern "system" fn worker_main(_param: *mut c_void) -> u32 {
    match boot() {
        Ok(()) => 0,
        Err(e) => {
            write_evidence("bootstrap-error.txt", &format!("boot() failed: {}\n", e));
            1
        }
    }
}

fn boot() -> Result<(), String> {
    // -- Step 1: read inject.properties -----------------------------------
    let props_path = appdata_dir().join("inject.properties");
    let props = fs::read_to_string(&props_path).map_err(|e| {
        format!("could not read {:?}: {}", props_path, e)
    })?;
    let agent_jar = parse_prop(&props, "agentJarPath")
        .ok_or_else(|| "agentJarPath missing from inject.properties".to_string())?;
    let lunar_pid_str = parse_prop(&props, "lunarPid")
        .ok_or_else(|| "lunarPid missing from inject.properties".to_string())?;
    let lunar_pid: u64 = lunar_pid_str.parse()
        .map_err(|e| format!("invalid lunarPid {:?}: {}", lunar_pid_str, e))?;
    write_evidence("inject-properties-read.txt",
        &format!("agentJarPath={}\nlunarPid={}\n", agent_jar, lunar_pid));

    // -- Step 2: resolve JNI_GetCreatedJavaVMs ----------------------------
    let jvm_dll_name: Vec<u16> = std::ffi::OsStr::new("jvm.dll")
        .encode_wide().chain(std::iter::once(0)).collect();
    let jvm_dll = unsafe { GetModuleHandleW(jvm_dll_name.as_ptr()) };
    if jvm_dll == 0 {
        return Err("jvm.dll is not loaded in this process".to_string());
    }
    let get_vms_addr = unsafe { GetProcAddress(jvm_dll, b"JNI_GetCreatedJavaVMs\0".as_ptr()) };
    let get_vms: JniGetCreatedJavaVMsFn = match get_vms_addr {
        Some(addr) => unsafe { std::mem::transmute(addr) },
        None => return Err("GetProcAddress(JNI_GetCreatedJavaVMs) failed".to_string()),
    };

    // -- Step 3: grab the JavaVM -----------------------------------------
    let mut vms: [*mut JavaVM; 4] = [ptr::null_mut(); 4];
    let mut n_vms: jint = 0;
    let res = unsafe { get_vms(vms.as_mut_ptr(), vms.len() as jint, &mut n_vms) };
    if res != JNI_OK || n_vms < 1 {
        return Err(format!("JNI_GetCreatedJavaVMs failed: res={}, n_vms={}", res, n_vms));
    }
    let jvm = vms[0];
    write_evidence("jvm-found.txt", &format!("n_vms={}, jvm={:p}\n", n_vms, jvm));

    // -- Step 4: AttachCurrentThread -------------------------------------
    let mut env: *mut JNIEnv = ptr::null_mut();
    let attach_res = unsafe {
        let attach_fn = (**jvm).AttachCurrentThread.ok_or("AttachCurrentThread null")?;
        attach_fn(jvm, &mut env as *mut *mut JNIEnv as *mut *mut c_void, ptr::null_mut())
    };
    if attach_res != JNI_OK || env.is_null() {
        return Err(format!("AttachCurrentThread failed: res={}, env={:p}", attach_res, env));
    }

    // -- Step 5: GetEnv(JVMTI) -------------------------------------------
    let mut jvmti: *mut c_void = ptr::null_mut();
    let get_env_res = unsafe {
        let get_env_fn = (**jvm).GetEnv.ok_or("GetEnv null")?;
        get_env_fn(jvm, &mut jvmti, JVMTI_VERSION_1_2)
    };
    if get_env_res != JNI_OK || jvmti.is_null() {
        return Err(format!("GetEnv(JVMTI) failed: res={}, jvmti={:p}", get_env_res, jvmti));
    }
    let mut version: i32 = 0;
    unsafe { let _ = bs_jvmti_get_version(jvmti, &mut version); }
    write_evidence("jvmti-acquired.txt", &format!("jvmti={:p}, version=0x{:08x}\n", jvmti, version));

    // Cache jvmti + jvm so native methods we expose to Java can call back into JVMTI.
    JVMTI_ENV.store(jvmti, Ordering::SeqCst);
    JAVA_VM.store(jvm, Ordering::SeqCst);

    // -- Step 6: AddCapabilities -----------------------------------------
    let caps_res = unsafe { bs_jvmti_enable_retransform(jvmti) };
    if caps_res != 0 {
        return Err(format!("AddCapabilities failed: jvmtiError={}", caps_res));
    }
    write_evidence("capabilities-added.txt",
        "can_retransform_classes + can_redefine_classes + can_retransform_any_class + can_generate_all_class_hook_events\n");

    // -- Step 7: AddToSystemClassLoaderSearch ----------------------------
    let jar_cstr = CString::new(agent_jar.as_str())
        .map_err(|e| format!("agent jar path contains NUL: {}", e))?;
    let add_res = unsafe { bs_jvmti_add_to_classloader_search(jvmti, jar_cstr.as_ptr() as *const u8) };
    if add_res != 0 {
        return Err(format!("AddToSystemClassLoaderSearch failed: jvmtiError={}", add_res));
    }
    write_evidence("classloader-search-added.txt", &format!("agentJar={}\n", agent_jar));

    // -- Step 8: JRE version (diagnostic) --------------------------------
    let jre_version = unsafe { read_system_property(jvmti, "java.version") }
        .unwrap_or_else(|e| { write_evidence("jre-version.txt", &format!("err: {}\n", e)); "<unknown>".to_string() });

    // -- Step 9: register native methods on BetterInstrumentation --------
    // Must happen before Bootstrap.boot so Agent.agentmain can call them.
    unsafe { register_native_methods(env)?; }
    write_evidence("native-methods-registered.txt",
        "nativeRetransform, nativeGetAllLoadedClasses, nativeIsModifiableClass on BetterInstrumentation\n");

    // -- Step 10: register ClassFileLoadHook so retransforms go through Java --
    unsafe { register_class_file_load_hook(env, jvmti, jvm)?; }
    write_evidence("class-file-load-hook-registered.txt",
        "BetterTransformerBridge.applyTransformers wired as JVMTI ClassFileLoadHook callback\n");

    // -- Step 11: invoke Bootstrap.boot ----------------------------------
    unsafe { invoke_bootstrap_boot(env, &agent_jar, &jre_version, lunar_pid)?; }
    write_evidence("bootstrap-called.txt",
        "Bootstrap.boot(String, String, J) invoked successfully\n");

    // -- Step 12: DetachCurrentThread ------------------------------------
    unsafe {
        if let Some(detach_fn) = (**jvm).DetachCurrentThread {
            let _ = detach_fn(jvm);
        }
    }
    Ok(())
}

unsafe fn read_system_property(jvmti: *mut c_void, name: &str) -> Result<String, String> {
    let name_c = CString::new(name).map_err(|e| format!("invalid property name: {}", e))?;
    let mut value_ptr: *mut u8 = ptr::null_mut();
    let err = bs_jvmti_get_system_property(jvmti, name_c.as_ptr() as *const u8, &mut value_ptr);
    if err != 0 || value_ptr.is_null() {
        return Err(format!("GetSystemProperty({}) failed: {}", name, err));
    }
    let s = std::ffi::CStr::from_ptr(value_ptr as *const c_char).to_string_lossy().into_owned();
    bs_jvmti_dealloc(jvmti, value_ptr);
    Ok(s)
}

unsafe fn invoke_bootstrap_boot(
    env: *mut JNIEnv,
    agent_jar: &str,
    jre_version: &str,
    lunar_pid: u64,
) -> Result<(), String> {
    let find_class = (**env).FindClass.ok_or("FindClass null")?;
    let get_static = (**env).GetStaticMethodID.ok_or("GetStaticMethodID null")?;
    let new_string = (**env).NewStringUTF.ok_or("NewStringUTF null")?;
    let call_void  = (**env).CallStaticVoidMethod.ok_or("CallStaticVoidMethod null")?;
    let exc_check  = (**env).ExceptionCheck.ok_or("ExceptionCheck null")?;
    let exc_descr  = (**env).ExceptionDescribe.ok_or("ExceptionDescribe null")?;
    let exc_clear  = (**env).ExceptionClear.ok_or("ExceptionClear null")?;

    let cls_name = CString::new("com/sprintinjector/agent/Bootstrap").unwrap();
    let cls: jclass = find_class(env, cls_name.as_ptr() as *const _);
    if cls.is_null() || exc_check(env) != 0 {
        exc_descr(env); exc_clear(env);
        return Err("FindClass(Bootstrap) failed".to_string());
    }

    let m_name = CString::new("boot").unwrap();
    let m_sig  = CString::new("(Ljava/lang/String;Ljava/lang/String;J)V").unwrap();
    let mid: jmethodID = get_static(env, cls, m_name.as_ptr() as *const _, m_sig.as_ptr() as *const _);
    if mid.is_null() || exc_check(env) != 0 {
        exc_descr(env); exc_clear(env);
        return Err("GetStaticMethodID(boot) failed".to_string());
    }

    let aj = CString::new(agent_jar).unwrap();
    let jv = CString::new(jre_version).unwrap();
    let aj_j: jstring = new_string(env, aj.as_ptr() as *const _);
    let jv_j: jstring = new_string(env, jv.as_ptr() as *const _);

    call_void(env, cls, mid, aj_j, jv_j, lunar_pid as jni_sys::jlong);
    if exc_check(env) != 0 {
        exc_descr(env); exc_clear(env);
        return Err("Bootstrap.boot threw".to_string());
    }
    Ok(())
}

unsafe fn register_class_file_load_hook(
    env: *mut JNIEnv,
    jvmti: *mut c_void,
    jvm: *mut JavaVM,
) -> Result<(), String> {
    let find_class = (**env).FindClass.ok_or("FindClass null")?;
    let get_static = (**env).GetStaticMethodID.ok_or("GetStaticMethodID null")?;
    let exc_check  = (**env).ExceptionCheck.ok_or("ExceptionCheck null")?;
    let exc_descr  = (**env).ExceptionDescribe.ok_or("ExceptionDescribe null")?;
    let exc_clear  = (**env).ExceptionClear.ok_or("ExceptionClear null")?;

    let cls_name = CString::new("com/sprintinjector/agent/BetterTransformerBridge").unwrap();
    let cls: jclass = find_class(env, cls_name.as_ptr() as *const _);
    if cls.is_null() || exc_check(env) != 0 {
        exc_descr(env); exc_clear(env);
        return Err("FindClass(BetterTransformerBridge) failed".to_string());
    }

    let m_name = CString::new("applyTransformers").unwrap();
    let m_sig  = CString::new(
        "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;Ljava/security/ProtectionDomain;[B)[B"
    ).unwrap();
    let mid: jmethodID = get_static(env, cls, m_name.as_ptr() as *const _, m_sig.as_ptr() as *const _);
    if mid.is_null() || exc_check(env) != 0 {
        exc_descr(env); exc_clear(env);
        return Err("GetStaticMethodID(applyTransformers) failed".to_string());
    }

    let err = bs_jvmti_register_class_file_load_hook(jvmti, env, cls, mid, jvm);
    if err != 0 {
        return Err(format!("ClassFileLoadHook registration failed: {}", err));
    }
    Ok(())
}

unsafe fn register_native_methods(env: *mut JNIEnv) -> Result<(), String> {
    let find_class = (**env).FindClass.ok_or("FindClass null")?;
    let register   = (**env).RegisterNatives.ok_or("RegisterNatives null")?;
    let exc_check  = (**env).ExceptionCheck.ok_or("ExceptionCheck null")?;
    let exc_descr  = (**env).ExceptionDescribe.ok_or("ExceptionDescribe null")?;
    let exc_clear  = (**env).ExceptionClear.ok_or("ExceptionClear null")?;

    let cls_name = CString::new("com/sprintinjector/agent/BetterInstrumentation").unwrap();
    let cls: jclass = find_class(env, cls_name.as_ptr() as *const _);
    if cls.is_null() || exc_check(env) != 0 {
        exc_descr(env); exc_clear(env);
        return Err("FindClass(BetterInstrumentation) failed".to_string());
    }

    // Names + signatures must match the static native methods declared in
    // BetterInstrumentation.java.
    let mut methods: [JNINativeMethod; 3] = [
        JNINativeMethod {
            name: b"nativeRetransform\0".as_ptr() as *mut c_char,
            signature: b"([Ljava/lang/Class;)V\0".as_ptr() as *mut c_char,
            fnPtr: native_retransform as *mut c_void,
        },
        JNINativeMethod {
            name: b"nativeGetAllLoadedClasses\0".as_ptr() as *mut c_char,
            signature: b"()[Ljava/lang/Class;\0".as_ptr() as *mut c_char,
            fnPtr: native_get_all_loaded_classes as *mut c_void,
        },
        JNINativeMethod {
            name: b"nativeIsModifiableClass\0".as_ptr() as *mut c_char,
            signature: b"(Ljava/lang/Class;)Z\0".as_ptr() as *mut c_char,
            fnPtr: native_is_modifiable_class as *mut c_void,
        },
    ];
    let rc = register(env, cls, methods.as_mut_ptr(), methods.len() as jint);
    if rc != 0 || exc_check(env) != 0 {
        exc_descr(env); exc_clear(env);
        return Err(format!("RegisterNatives failed: rc={}", rc));
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// Native methods exposed to Java via RegisterNatives. JVM invokes these with
// the standard JNI signature: (JNIEnv*, jclass, ...args). The `_class` arg
// is the receiving class object (BetterInstrumentation), not used.
// ---------------------------------------------------------------------------

#[no_mangle]
extern "system" fn native_retransform(
    env: *mut JNIEnv,
    _class: jclass,
    classes_arr: jobjectArray,
) {
    let jvmti = JVMTI_ENV.load(Ordering::SeqCst);
    if jvmti.is_null() {
        return;
    }
    unsafe {
        let array_len = (**env).GetArrayLength.unwrap();
        let get_elem  = (**env).GetObjectArrayElement.unwrap();
        let throw_new = (**env).ThrowNew.unwrap();
        let find_class = (**env).FindClass.unwrap();

        let count = array_len(env, classes_arr);
        if count <= 0 {
            return;
        }
        let mut buf: Vec<jclass> = Vec::with_capacity(count as usize);
        for i in 0..count {
            let c = get_elem(env, classes_arr, i);
            buf.push(c);
        }
        let err = bs_jvmti_retransform_classes(jvmti, count, buf.as_mut_ptr());
        if err != 0 {
            let exc_cls_name = CString::new("java/lang/RuntimeException").unwrap();
            let exc_cls = find_class(env, exc_cls_name.as_ptr() as *const _);
            let msg = CString::new(format!("RetransformClasses failed: jvmtiError={}", err)).unwrap();
            let _ = throw_new(env, exc_cls, msg.as_ptr() as *const _);
        }
    }
}

#[no_mangle]
extern "system" fn native_get_all_loaded_classes(
    env: *mut JNIEnv,
    _class: jclass,
) -> jobjectArray {
    let jvmti = JVMTI_ENV.load(Ordering::SeqCst);
    if jvmti.is_null() {
        return ptr::null_mut();
    }
    unsafe {
        let find_class = (**env).FindClass.unwrap();
        let new_object_array = (**env).NewObjectArray.unwrap();
        let set_elem = (**env).SetObjectArrayElement.unwrap();

        let mut count: jint = 0;
        let mut classes: *mut jclass = ptr::null_mut();
        let err = bs_jvmti_get_loaded_classes(jvmti, &mut count, &mut classes);
        if err != 0 || classes.is_null() {
            return ptr::null_mut();
        }
        let cls_name = CString::new("java/lang/Class").unwrap();
        let class_cls = find_class(env, cls_name.as_ptr() as *const _);
        let arr = new_object_array(env, count, class_cls, ptr::null_mut());
        for i in 0..count {
            let c = *classes.offset(i as isize);
            set_elem(env, arr, i, c);
        }
        bs_jvmti_dealloc(jvmti, classes as *mut u8);
        arr
    }
}

#[no_mangle]
extern "system" fn native_is_modifiable_class(
    env: *mut JNIEnv,
    _class: jclass,
    klass: jclass,
) -> jboolean {
    let jvmti = JVMTI_ENV.load(Ordering::SeqCst);
    if jvmti.is_null() {
        return 0;
    }
    let mut out: i32 = 0;
    let err = unsafe { bs_jvmti_is_modifiable_class(jvmti, klass, &mut out) };
    if err != 0 {
        let _ = env;  // suppress unused on this path
        return 0;
    }
    if out != 0 { 1 } else { 0 }
}

// ---------------------------------------------------------------------------
// Utility
// ---------------------------------------------------------------------------

fn appdata_dir() -> PathBuf {
    let base = std::env::var_os("APPDATA").map(PathBuf::from).unwrap_or_else(|| PathBuf::from("."));
    base.join("SprintInjector")
}

fn write_evidence(name: &str, content: &str) {
    let dir = appdata_dir();
    let _ = fs::create_dir_all(&dir);
    let _ = fs::write(dir.join(name), content);
}

fn parse_prop(text: &str, key: &str) -> Option<String> {
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        if let Some((k, v)) = line.split_once('=') {
            if k.trim() == key {
                return Some(v.trim().replace("\\\\", "\\"));
            }
        }
    }
    None
}

// Suppress unused-import warnings.
#[allow(dead_code)]
const _: Option<HANDLE> = None;
#[allow(dead_code)]
const _: Option<jsize> = None;
