#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <android/log.h>

#define LOG_TAG "MihomoJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef int (*protect_fn)(int fd);
typedef void (*register_protect_fn)(protect_fn fn);
typedef char* (*start_core_fn)(const char* homeDir, const char* configYaml, int tunFd);
typedef char* (*reload_config_fn)(const char* configYaml);
typedef void (*stop_core_fn)(void);
typedef void (*notify_network_changed_fn)(void);
typedef char* (*get_traffic_stats_fn)(void);
typedef char* (*get_core_version_fn)(void);
typedef char* (*get_proxy_groups_fn)(void);
typedef char* (*select_proxy_group_fn)(const char* groupName, const char* proxyName);
typedef char* (*test_proxy_delay_fn)(const char* proxyName, const char* testUrl, int timeoutMs);
typedef char* (*test_group_delays_fn)(const char* groupName, const char* testUrl, int timeoutMs);
typedef void (*set_debug_log_enabled_fn)(int enabled);
typedef void (*free_cstring_fn)(char* ptr);

static pthread_mutex_t g_lib_mutex = PTHREAD_MUTEX_INITIALIZER;
static void* g_lib_handle = NULL;
static register_protect_fn g_register_protect = NULL;
static start_core_fn g_start_core = NULL;
static reload_config_fn g_reload_config = NULL;
static stop_core_fn g_stop_core = NULL;
static notify_network_changed_fn g_notify_network_changed = NULL;
static get_traffic_stats_fn g_get_traffic_stats = NULL;
static get_core_version_fn g_get_core_version = NULL;
static get_proxy_groups_fn g_get_proxy_groups = NULL;
static select_proxy_group_fn g_select_proxy_group = NULL;
static test_proxy_delay_fn g_test_proxy_delay = NULL;
static test_group_delays_fn g_test_group_delays = NULL;
static set_debug_log_enabled_fn g_set_debug_log_enabled = NULL;
static free_cstring_fn g_free_cstring = NULL;

static JavaVM* g_jvm = NULL;
static jclass g_native_class = NULL;
static jmethodID g_on_protect_method = NULL;

static int ensure_library_loaded_locked(void) {
    if (g_lib_handle != NULL) {
        return 1;
    }
    g_lib_handle = dlopen("libmihomo.so", RTLD_NOW | RTLD_LOCAL);
    if (g_lib_handle == NULL) {
        LOGW("dlopen(libmihomo.so) failed: %s", dlerror());
        return 0;
    }
    g_register_protect = (register_protect_fn) dlsym(g_lib_handle, "RegisterProtectCallback");
    g_start_core = (start_core_fn) dlsym(g_lib_handle, "StartCore");
    g_reload_config = (reload_config_fn) dlsym(g_lib_handle, "ReloadConfig");
    g_stop_core = (stop_core_fn) dlsym(g_lib_handle, "StopCore");
    g_notify_network_changed = (notify_network_changed_fn) dlsym(g_lib_handle, "NotifyNetworkChanged");
    g_get_traffic_stats = (get_traffic_stats_fn) dlsym(g_lib_handle, "GetTrafficStats");
    g_get_core_version = (get_core_version_fn) dlsym(g_lib_handle, "GetCoreVersion");
    g_get_proxy_groups = (get_proxy_groups_fn) dlsym(g_lib_handle, "GetProxyGroups");
    g_select_proxy_group = (select_proxy_group_fn) dlsym(g_lib_handle, "SelectProxyGroup");
    g_test_proxy_delay = (test_proxy_delay_fn) dlsym(g_lib_handle, "TestProxyDelay");
    g_test_group_delays = (test_group_delays_fn) dlsym(g_lib_handle, "TestGroupDelays");
    g_set_debug_log_enabled = (set_debug_log_enabled_fn) dlsym(g_lib_handle, "SetDebugLogEnabled");
    g_free_cstring = (free_cstring_fn) dlsym(g_lib_handle, "FreeCString");

    if (g_start_core == NULL || g_stop_core == NULL) {
        LOGE("libmihomo.so is missing required exported symbols");
        dlclose(g_lib_handle);
        g_lib_handle = NULL;
        return 0;
    }
    LOGI("libmihomo.so loaded successfully");
    return 1;
}

static void release_go_string(char* str) {
    if (str == NULL) return;
    if (g_free_cstring != NULL) {
        g_free_cstring(str);
    } else {
        free(str);
    }
}

/* Convert a standard UTF-8 jbyteArray into a null-terminated C string (caller frees). */
static char* jbytes_to_cstr(JNIEnv* env, jbyteArray arr) {
    if (arr == NULL) {
        char* empty = (char*) malloc(1);
        if (empty != NULL) empty[0] = '\0';
        return empty;
    }
    jsize len = (*env)->GetArrayLength(env, arr);
    char* buf = (char*) malloc((size_t) len + 1);
    if (buf == NULL) return NULL;
    if (len > 0) {
        (*env)->GetByteArrayRegion(env, arr, 0, len, (jbyte*) buf);
    }
    buf[len] = '\0';
    return buf;
}

/* Convert a null-terminated standard UTF-8 C string into a jbyteArray. */
static jbyteArray cstr_to_jbytes(JNIEnv* env, const char* str) {
    if (str == NULL) return NULL;
    jsize len = (jsize) strlen(str);
    jbyteArray out = (*env)->NewByteArray(env, len);
    if (out != NULL && len > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, len, (const jbyte*) str);
    }
    return out;
}

static int protect_trampoline(int fd) {
    if (g_jvm == NULL || g_native_class == NULL || g_on_protect_method == NULL) {
        return 0;
    }
    JNIEnv* env = NULL;
    int attached = 0;
    jint get_res = (*g_jvm)->GetEnv(g_jvm, (void**) &env, JNI_VERSION_1_6);
    if (get_res == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK) {
            return 0;
        }
        attached = 1;
    } else if (get_res != JNI_OK) {
        return 0;
    }

    jint result = (*env)->CallStaticIntMethod(env, g_native_class, g_on_protect_method, (jint) fd);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        result = 0;
    }

    if (attached) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
    return (int) result;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void) reserved;
    g_jvm = vm;
    JNIEnv* env = NULL;
    if ((*vm)->GetEnv(vm, (void**) &env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    jclass local_cls = (*env)->FindClass(env, "ai/sillygirl/proxy/MihomoNative");
    if (local_cls != NULL) {
        g_native_class = (jclass) (*env)->NewGlobalRef(env, local_cls);
        g_on_protect_method = (*env)->GetStaticMethodID(env, g_native_class, "onProtectSocket", "(I)I");
        (*env)->DeleteLocalRef(env, local_cls);
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT jboolean JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeIsCoreAvailable(JNIEnv* env, jobject thiz) {
    (void) env;
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    int ok = ensure_library_loaded_locked();
    pthread_mutex_unlock(&g_lib_mutex);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeGetCoreVersion(JNIEnv* env, jobject thiz) {
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    int ok = ensure_library_loaded_locked();
    get_core_version_fn fn = g_get_core_version;
    pthread_mutex_unlock(&g_lib_mutex);

    if (!ok || fn == NULL) {
        return (*env)->NewStringUTF(env, "");
    }
    char* ver = fn();
    if (ver == NULL) {
        return (*env)->NewStringUTF(env, "");
    }
    jstring result = (*env)->NewStringUTF(env, ver);
    release_go_string(ver);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeInitProtectCallback(JNIEnv* env, jobject thiz) {
    (void) env;
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    int ok = ensure_library_loaded_locked();
    register_protect_fn fn = g_register_protect;
    pthread_mutex_unlock(&g_lib_mutex);

    if (!ok || fn == NULL) {
        return JNI_FALSE;
    }
    fn(protect_trampoline);
    return JNI_TRUE;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeStartCore(
    JNIEnv* env,
    jobject thiz,
    jbyteArray homeDirUtf8,
    jbyteArray configYamlUtf8,
    jint tunFd
) {
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    int ok = ensure_library_loaded_locked();
    start_core_fn start_fn = g_start_core;
    register_protect_fn protect_reg = g_register_protect;
    pthread_mutex_unlock(&g_lib_mutex);

    if (!ok || start_fn == NULL) {
        return cstr_to_jbytes(
            env,
            "mihomo 内核库 libmihomo.so 未内置，请运行 android/mihomo-bridge/build.sh 编译并打包"
        );
    }

    if (protect_reg != NULL) {
        protect_reg(protect_trampoline);
    }

    char* c_home = jbytes_to_cstr(env, homeDirUtf8);
    char* c_yaml = jbytes_to_cstr(env, configYamlUtf8);

    char* err = start_fn(c_home ? c_home : "", c_yaml ? c_yaml : "", (int) tunFd);

    free(c_home);
    free(c_yaml);

    if (err == NULL) {
        return NULL;
    }
    jbyteArray result = cstr_to_jbytes(env, err);
    release_go_string(err);
    return result;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeReloadConfig(
    JNIEnv* env,
    jobject thiz,
    jbyteArray configYamlUtf8
) {
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    int ok = ensure_library_loaded_locked();
    reload_config_fn reload_fn = g_reload_config;
    pthread_mutex_unlock(&g_lib_mutex);

    if (!ok || reload_fn == NULL) {
        return cstr_to_jbytes(env, "mihomo 内核未加载，无法热重载配置");
    }

    char* c_yaml = jbytes_to_cstr(env, configYamlUtf8);
    char* err = reload_fn(c_yaml ? c_yaml : "");
    free(c_yaml);

    if (err == NULL) {
        return NULL;
    }
    jbyteArray result = cstr_to_jbytes(env, err);
    release_go_string(err);
    return result;
}

JNIEXPORT void JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeStopCore(JNIEnv* env, jobject thiz) {
    (void) env;
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    stop_core_fn stop_fn = g_stop_core;
    pthread_mutex_unlock(&g_lib_mutex);

    if (stop_fn != NULL) {
        stop_fn();
    }
}

JNIEXPORT void JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeNotifyNetworkChanged(JNIEnv* env, jobject thiz) {
    (void) env;
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    notify_network_changed_fn notify_fn = g_notify_network_changed;
    pthread_mutex_unlock(&g_lib_mutex);

    if (notify_fn != NULL) {
        notify_fn();
    }
}

JNIEXPORT jstring JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeGetTrafficStats(JNIEnv* env, jobject thiz) {
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    get_traffic_stats_fn stats_fn = g_get_traffic_stats;
    pthread_mutex_unlock(&g_lib_mutex);

    if (stats_fn == NULL) {
        return NULL;
    }
    char* raw = stats_fn();
    if (raw == NULL) {
        return NULL;
    }
    jstring result = (*env)->NewStringUTF(env, raw);
    release_go_string(raw);
    return result;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeGetProxyGroups(JNIEnv* env, jobject thiz) {
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    get_proxy_groups_fn fn = g_get_proxy_groups;
    pthread_mutex_unlock(&g_lib_mutex);

    if (fn == NULL) {
        return cstr_to_jbytes(env, "[]");
    }
    char* raw = fn();
    if (raw == NULL) {
        return cstr_to_jbytes(env, "[]");
    }
    jbyteArray result = cstr_to_jbytes(env, raw);
    release_go_string(raw);
    return result;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeSelectProxyGroup(
    JNIEnv* env,
    jobject thiz,
    jbyteArray groupNameUtf8,
    jbyteArray proxyNameUtf8
) {
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    select_proxy_group_fn fn = g_select_proxy_group;
    pthread_mutex_unlock(&g_lib_mutex);

    if (fn == NULL) {
        return cstr_to_jbytes(env, "内核不支持策略组切换");
    }
    char* c_group = jbytes_to_cstr(env, groupNameUtf8);
    char* c_proxy = jbytes_to_cstr(env, proxyNameUtf8);

    char* err = fn(c_group ? c_group : "", c_proxy ? c_proxy : "");

    free(c_group);
    free(c_proxy);

    if (err == NULL) {
        return NULL;
    }
    jbyteArray result = cstr_to_jbytes(env, err);
    release_go_string(err);
    return result;
}

JNIEXPORT void JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeSetDebugLogEnabled(
    JNIEnv* env,
    jobject thiz,
    jboolean enabled
) {
    (void) env;
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    int ok = ensure_library_loaded_locked();
    set_debug_log_enabled_fn fn = g_set_debug_log_enabled;
    pthread_mutex_unlock(&g_lib_mutex);

    if (ok && fn != NULL) {
        fn(enabled == JNI_TRUE ? 1 : 0);
    }
}

JNIEXPORT jbyteArray JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeTestProxyDelay(
    JNIEnv* env,
    jobject thiz,
    jbyteArray proxyNameUtf8,
    jbyteArray testUrlUtf8,
    jint timeoutMs
) {
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    test_proxy_delay_fn fn = g_test_proxy_delay;
    pthread_mutex_unlock(&g_lib_mutex);

    if (fn == NULL) {
        return cstr_to_jbytes(env, "{\"delay\":-1,\"error\":\"not supported\"}");
    }
    char* c_proxy = jbytes_to_cstr(env, proxyNameUtf8);
    char* c_url = jbytes_to_cstr(env, testUrlUtf8);

    char* raw = fn(c_proxy ? c_proxy : "", c_url ? c_url : "", (int) timeoutMs);

    free(c_proxy);
    free(c_url);

    if (raw == NULL) {
        return cstr_to_jbytes(env, "{\"delay\":-1}");
    }
    jbyteArray result = cstr_to_jbytes(env, raw);
    release_go_string(raw);
    return result;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_sillygirl_proxy_MihomoNative_nativeTestGroupDelays(
    JNIEnv* env,
    jobject thiz,
    jbyteArray groupNameUtf8,
    jbyteArray testUrlUtf8,
    jint timeoutMs
) {
    (void) thiz;
    pthread_mutex_lock(&g_lib_mutex);
    test_group_delays_fn fn = g_test_group_delays;
    pthread_mutex_unlock(&g_lib_mutex);

    if (fn == NULL) {
        return cstr_to_jbytes(env, "{}");
    }
    char* c_group = jbytes_to_cstr(env, groupNameUtf8);
    char* c_url = jbytes_to_cstr(env, testUrlUtf8);

    char* raw = fn(c_group ? c_group : "", c_url ? c_url : "", (int) timeoutMs);

    free(c_group);
    free(c_url);

    if (raw == NULL) {
        return cstr_to_jbytes(env, "{}");
    }
    jbyteArray result = cstr_to_jbytes(env, raw);
    release_go_string(raw);
    return result;
}
