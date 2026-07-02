// C bridge for JVMTI calls + ClassFileLoadHook callback.
//
// The hook is the meat: every time the JVM is about to load (or retransform)
// a class, JVMTI calls us with the raw classfile bytes. We forward to a Java
// static method (BetterTransformerBridge.applyTransformers) which walks our
// transformer chain and returns either the patched bytes or null. We then
// hand the result back to JVMTI via Allocate + copy.
//
// All bridge functions return 0 on success, the JVMTI error code on failure.

#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "jni.h"
#include "jvmti.h"

// ----- Cached IDs ---------------------------------------------------------
// Cleared each agentmain bootstrap, so re-injecting (under a new DLL path)
// re-resolves against whatever's currently in the JVM.
static jclass        g_bridge_cls = NULL;       // BetterTransformerBridge
static jmethodID     g_apply_mid  = NULL;       // applyTransformers
static JavaVM*       g_jvm        = NULL;
static int           g_hook_failures = 0;

// ----- Capability + classloader setup -------------------------------------

int32_t bs_jvmti_enable_retransform(jvmtiEnv* env) {
    jvmtiCapabilities caps;
    memset(&caps, 0, sizeof(caps));
    caps.can_redefine_classes = 1;
    caps.can_retransform_classes = 1;
    caps.can_retransform_any_class = 1;
    caps.can_generate_all_class_hook_events = 1;
    return (int32_t)(*env)->AddCapabilities(env, &caps);
}

int32_t bs_jvmti_add_to_classloader_search(jvmtiEnv* env, const char* jar_path) {
    return (int32_t)(*env)->AddToSystemClassLoaderSearch(env, jar_path);
}

int32_t bs_jvmti_get_system_property(jvmtiEnv* env, const char* name, char** out_value) {
    return (int32_t)(*env)->GetSystemProperty(env, name, out_value);
}

int32_t bs_jvmti_dealloc(jvmtiEnv* env, void* mem) {
    return (int32_t)(*env)->Deallocate(env, (unsigned char*)mem);
}

int32_t bs_jvmti_get_version(jvmtiEnv* env, int32_t* out_version) {
    jint v = 0;
    int32_t err = (int32_t)(*env)->GetVersionNumber(env, &v);
    *out_version = (int32_t)v;
    return err;
}

// ----- ClassFileLoadHook -------------------------------------------------

static void JNICALL class_file_load_hook(
    jvmtiEnv* jvmti_env,
    JNIEnv*   jni_env,
    jclass    class_being_redefined,
    jobject   loader,
    const char* name,
    jobject   protection_domain,
    jint      class_data_len,
    const unsigned char* class_data,
    jint*     new_class_data_len,
    unsigned char** new_class_data
) {
    if (jni_env == NULL || g_bridge_cls == NULL || g_apply_mid == NULL) {
        return;
    }
    // Skip classes with no name (anonymous LambdaForm holders etc).
    if (name == NULL) return;

    // Fast pre-filter: skip JDK / common library classes that obviously
    // aren't ours. Reduces the volume of round-trips into Java drastically.
    if (strncmp(name, "java/",        5) == 0) return;
    if (strncmp(name, "javax/",       6) == 0) return;
    if (strncmp(name, "sun/",         4) == 0) return;
    if (strncmp(name, "com/sun/",     8) == 0) return;
    if (strncmp(name, "jdk/",         4) == 0) return;
    if (strncmp(name, "org/w3c/",     8) == 0) return;
    if (strncmp(name, "org/xml/",     8) == 0) return;
    if (strncmp(name, "kotlin/",      7) == 0) return;
    if (strncmp(name, "scala/",       6) == 0) return;
    if (strncmp(name, "com/sprintinjector/", 22) == 0) return;

    // Allocate a Java byte[] for class_data, build a String for the name.
    jbyteArray jbytes = (*jni_env)->NewByteArray(jni_env, class_data_len);
    if (jbytes == NULL) {
        (*jni_env)->ExceptionClear(jni_env);
        return;
    }
    (*jni_env)->SetByteArrayRegion(jni_env, jbytes, 0, class_data_len,
                                   (const jbyte*)class_data);

    jstring jname = (*jni_env)->NewStringUTF(jni_env, name);
    if (jname == NULL) {
        (*jni_env)->ExceptionClear(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, jbytes);
        return;
    }

    // Call BetterTransformerBridge.applyTransformers(loader, name, classBeingRedefined, pd, bytes).
    // Signature: (Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;Ljava/security/ProtectionDomain;[B)[B
    jobject result = (*jni_env)->CallStaticObjectMethod(
        jni_env, g_bridge_cls, g_apply_mid,
        loader, jname, class_being_redefined, protection_domain, jbytes
    );

    if ((*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ExceptionDescribe(jni_env);
        (*jni_env)->ExceptionClear(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, jbytes);
        (*jni_env)->DeleteLocalRef(jni_env, jname);
        g_hook_failures++;
        return;
    }

    (*jni_env)->DeleteLocalRef(jni_env, jbytes);
    (*jni_env)->DeleteLocalRef(jni_env, jname);

    if (result == NULL) return;  // transformer chose not to modify

    // Copy result bytes into a JVMTI-owned buffer.
    jsize result_len = (*jni_env)->GetArrayLength(jni_env, (jbyteArray)result);
    unsigned char* out_buf = NULL;
    jvmtiError err = (*jvmti_env)->Allocate(jvmti_env, result_len, &out_buf);
    if (err != JVMTI_ERROR_NONE || out_buf == NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, result);
        return;
    }
    (*jni_env)->GetByteArrayRegion(jni_env, (jbyteArray)result, 0, result_len,
                                   (jbyte*)out_buf);
    *new_class_data = out_buf;
    *new_class_data_len = result_len;

    (*jni_env)->DeleteLocalRef(jni_env, result);
}

int32_t bs_jvmti_register_class_file_load_hook(
    jvmtiEnv* env,
    JNIEnv*   jni,
    jclass    bridge_cls,
    jmethodID apply_mid,
    JavaVM*   jvm
) {
    g_bridge_cls = (jclass)(*jni)->NewGlobalRef(jni, bridge_cls);
    g_apply_mid  = apply_mid;
    g_jvm        = jvm;
    g_hook_failures = 0;

    jvmtiEventCallbacks cb;
    memset(&cb, 0, sizeof(cb));
    cb.ClassFileLoadHook = &class_file_load_hook;
    jvmtiError err = (*env)->SetEventCallbacks(env, &cb, (jint)sizeof(cb));
    if (err != JVMTI_ERROR_NONE) return (int32_t)err;

    return (int32_t)(*env)->SetEventNotificationMode(
        env, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL);
}

int32_t bs_jvmti_get_hook_failures(void) {
    return g_hook_failures;
}

// ----- Retransform / loaded-classes / modifiability ---------------------

int32_t bs_jvmti_retransform_classes(jvmtiEnv* env, jint count, jclass* classes) {
    return (int32_t)(*env)->RetransformClasses(env, count, classes);
}

// Returns 0 on success. Caller passes out_count and out_classes; out_classes
// must be freed by the caller via bs_jvmti_dealloc.
int32_t bs_jvmti_get_loaded_classes(jvmtiEnv* env, jint* out_count, jclass** out_classes) {
    return (int32_t)(*env)->GetLoadedClasses(env, out_count, out_classes);
}

int32_t bs_jvmti_is_modifiable_class(jvmtiEnv* env, jclass klass, int32_t* out_modifiable) {
    jboolean b = JNI_FALSE;
    int32_t err = (int32_t)(*env)->IsModifiableClass(env, klass, &b);
    *out_modifiable = b ? 1 : 0;
    return err;
}
