// C++ ART Hook Engine, Native Module Loader & JNI Bridge (`liblspd_bridge.so`).
// Reuses upstream LSPlant + Dobby (static) with -fno-exceptions -fno-rtti.

#include "elf_resolver.h"
#include "../common/ipc_protocol.h"
#include "../common/mini_log.h"
#include "../common/uds_client.h"

#include <dobby.h>
#include <lsplant.hpp>

#include <android/dlext.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

namespace {

lspn::ElfResolver g_art_resolver;
bool g_lsplant_ready = false;

// Persistent root-authenticated UDS FD handed to system_server by Zygisk companion.
int g_daemon_fd = -1;
pthread_mutex_t g_daemon_mutex = PTHREAD_MUTEX_INITIALIZER;

struct SavedBootstrapPayload {
    uint8_t *buf = nullptr;
    uint32_t len = 0;
    uint8_t api_flags = 0;
    bool is_system_server = false;
    char *package_name = nullptr;
    char *process_name = nullptr;
};

SavedBootstrapPayload g_saved_payload;
pthread_mutex_t g_saved_mutex = PTHREAD_MUTEX_INITIALIZER;

// ---------- libxposed Native API (`META-INF/xposed/native_init.list`) ----------

using HookFunType = int (*)(void *func, void *replace, void **backup);
using UnhookFunType = int (*)(void *func);
using NativeOnModuleLoaded = void (*)(const char *name, void *handle);

struct NativeAPIEntries {
    uint32_t version;
    HookFunType hook_func;
    UnhookFunType unhook_func;
};

using NativeInitFn = NativeOnModuleLoaded (*)(const NativeAPIEntries *entries);

constexpr size_t MAX_NATIVE_CALLBACKS = 64;
NativeOnModuleLoaded g_native_callbacks[MAX_NATIVE_CALLBACKS] = {};
size_t g_native_callback_count = 0;
pthread_mutex_t g_native_cb_mutex = PTHREAD_MUTEX_INITIALIZER;
bool g_dlopen_hooked = false;

void *(*g_orig_do_dlopen)(const char *name, int flags, const android_dlextinfo *extinfo, const void *caller_addr) = nullptr;

// Thread-local capture state so `Runtime.loadLibrary0(modCl, ...)` loads `native_init.list`
// inside the module's OWN PathClassLoader linker namespace (`clns-N`), sharing the EXACT
// single `.so` instance & BSS with Java `System.loadLibrary()` (1:1 official LSPosed parity!).
thread_local const char *tl_capture_target = nullptr;
thread_local void *tl_captured_handle = nullptr;

void notify_native_module_loaded(const char *name, void *handle) {
    if (!name || !handle) return;
    NativeOnModuleLoaded snapshot[MAX_NATIVE_CALLBACKS];
    size_t count = 0;
    pthread_mutex_lock(&g_native_cb_mutex);
    count = g_native_callback_count;
    for (size_t i = 0; i < count; ++i) {
        snapshot[i] = g_native_callbacks[i];
    }
    pthread_mutex_unlock(&g_native_cb_mutex);

    for (size_t i = 0; i < count; ++i) {
        if (snapshot[i]) {
            snapshot[i](name, handle);
        }
    }
}

// Hook Bionic linker's internal `do_dlopen` (preserving explicit `caller_addr`!)
// NEVER hook public `dlopen`/`android_dlopen_ext`, because Bionic uses `__builtin_return_address(0)`
// in those wrappers to resolve linker namespaces (e.g. Qualcomm `sphal` gralloc/mapper)!
void *hooked_do_dlopen(const char *name, int flags, const android_dlextinfo *extinfo, const void *caller_addr) {
    void *handle = g_orig_do_dlopen ? g_orig_do_dlopen(name, flags, extinfo, caller_addr) : nullptr;
    if (handle && name) {
        if (tl_capture_target != nullptr) {
            if (strstr(name, tl_capture_target) != nullptr) {
                tl_captured_handle = handle;
            }
            return handle;
        }
        notify_native_module_loaded(name, handle);
    }
    return handle;
}

void ensure_dlopen_hooked() {
    if (g_dlopen_hooked) return;
    g_dlopen_hooked = true;
    lspn::ElfResolver linker_resolver;
    if (!linker_resolver.init("/linker64") && !linker_resolver.init("/linker")) {
        LOGW("native_init: failed to init ELF resolver for linker");
        return;
    }
    void *sym = linker_resolver.find_symbol("__dl__Z9do_dlopenPKciPK17android_dlextinfoPKv");
    if (!sym) {
        sym = linker_resolver.find_symbol_prefix("__dl__Z9do_dlopen");
    }
    if (sym) {
        DobbyHook(sym, reinterpret_cast<void *>(hooked_do_dlopen),
                  reinterpret_cast<void **>(&g_orig_do_dlopen));
        LOGI("native_init: hooked linker do_dlopen=%p", sym);
    } else {
        LOGW("native_init: do_dlopen symbol not found in linker");
    }
}

int native_api_hook_func(void *func, void *replace, void **backup) {
    if (!func || !replace) return -1;
    return DobbyHook(func, replace, backup);
}

int native_api_unhook_func(void *func) {
    if (!func) return -1;
    return DobbyDestroy(func);
}

void invoke_native_init_on_handle(void *handle, const char *lib_name) {
    if (!handle) return;
    auto init_fn = reinterpret_cast<NativeInitFn>(dlsym(handle, "native_init"));
    if (!init_fn) {
        LOGW("native_init: symbol native_init not found in %s", lib_name ? lib_name : "unknown");
        return;
    }

    static const NativeAPIEntries entries = {
        .version = 2,
        .hook_func = native_api_hook_func,
        .unhook_func = native_api_unhook_func,
    };
    NativeOnModuleLoaded cb = init_fn(&entries);
    if (cb) {
        pthread_mutex_lock(&g_native_cb_mutex);
        ensure_dlopen_hooked();
        if (g_native_callback_count < MAX_NATIVE_CALLBACKS) {
            g_native_callbacks[g_native_callback_count++] = cb;
        }
        pthread_mutex_unlock(&g_native_cb_mutex);
    }
    LOGI("native_init: initialized %s (handle=%p cb=%p)",
         lib_name ? lib_name : "unknown", handle, reinterpret_cast<void *>(cb));
}

void load_single_native_module(const char *apk_path, const char *lib_name) {
    if (!lib_name || lib_name[0] == '\0') return;
    char candidate[1024];
    void *handle = nullptr;

    // 1. Try extracted `<apkDir>/lib/arm64/<lib_name>`
    if (apk_path && apk_path[0] != '\0') {
        const char *slash = strrchr(apk_path, '/');
        if (slash && slash > apk_path) {
            size_t dir_len = static_cast<size_t>(slash - apk_path);
            if (dir_len + strlen(lib_name) + 32 < sizeof(candidate)) {
                memcpy(candidate, apk_path, dir_len);
                snprintf(candidate + dir_len, sizeof(candidate) - dir_len, "/lib/arm64/%s", lib_name);
                handle = dlopen(candidate, RTLD_NOW | RTLD_LOCAL);
                if (!handle) {
                    snprintf(candidate + dir_len, sizeof(candidate) - dir_len, "/lib/arm64-v8a/%s", lib_name);
                    handle = dlopen(candidate, RTLD_NOW | RTLD_LOCAL);
                }
            }
        }
        // 2. Try uncompressed in-APK `<apkPath>!/lib/arm64-v8a/<lib_name>`
        if (!handle && strlen(apk_path) + strlen(lib_name) + 32 < sizeof(candidate)) {
            snprintf(candidate, sizeof(candidate), "%s!/lib/arm64-v8a/%s", apk_path, lib_name);
            handle = dlopen(candidate, RTLD_NOW | RTLD_LOCAL);
        }
    }
    // 3. Fallback: bare library name
    if (!handle) {
        handle = dlopen(lib_name, RTLD_NOW | RTLD_LOCAL);
    }
    if (!handle) {
        LOGW("native_init: failed to dlopen %s (%s)", lib_name, dlerror() ? dlerror() : "unknown");
        return;
    }

    invoke_native_init_on_handle(handle, lib_name);
}

// Convert arbitrary standard UTF-8 bytes (including 4-byte emoji / surrogate pairs)
// into a Java String via UTF-16 `NewString`, avoiding ART CheckJNI `NewStringUTF` aborts.
jstring utf8_to_jstring(JNIEnv *env, const uint8_t *data, uint32_t len) {
    if (!data || len == 0) return env->NewString(nullptr, 0);
    jchar *u16 = static_cast<jchar *>(malloc(sizeof(jchar) * (static_cast<size_t>(len) + 1)));
    if (!u16) return env->NewString(nullptr, 0);
    jsize out = 0;
    uint32_t i = 0;
    while (i < len) {
        uint8_t b = data[i];
        if (b < 0x80) {
            u16[out++] = static_cast<jchar>(b);
            i += 1;
        } else if ((b & 0xE0) == 0xC0 && i + 1 < len) {
            uint32_t cp = ((b & 0x1F) << 6) | (data[i + 1] & 0x3F);
            u16[out++] = static_cast<jchar>(cp);
            i += 2;
        } else if ((b & 0xF0) == 0xE0 && i + 2 < len) {
            uint32_t cp = ((b & 0x0F) << 12) | ((data[i + 1] & 0x3F) << 6) | (data[i + 2] & 0x3F);
            u16[out++] = static_cast<jchar>(cp);
            i += 3;
        } else if ((b & 0xF8) == 0xF0 && i + 3 < len) {
            uint32_t cp = ((b & 0x07) << 18) | ((data[i + 1] & 0x3F) << 12) |
                          ((data[i + 2] & 0x3F) << 6) | (data[i + 3] & 0x3F);
            if (cp >= 0x10000 && cp <= 0x10FFFF) {
                cp -= 0x10000;
                u16[out++] = static_cast<jchar>(0xD800 | (cp >> 10));
                u16[out++] = static_cast<jchar>(0xDC00 | (cp & 0x3FF));
            } else {
                u16[out++] = 0xFFFD;
            }
            i += 4;
        } else {
            u16[out++] = 0xFFFD;
            i += 1;
        }
    }
    jstring s = env->NewString(u16, out);
    free(u16);
    return s;
}

jobject bytes_to_direct_byte_buffer(JNIEnv *env, const uint8_t *data, uint32_t len) {
    if (!data || len == 0) return nullptr;
    void *mem = mmap(nullptr, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) return nullptr;
    memcpy(mem, data, len);
    mprotect(mem, len, PROT_READ);
    return env->NewDirectByteBuffer(mem, static_cast<jlong>(len));
}

void make_classloader_trusted(JNIEnv *env, jobject class_loader) {
    if (!class_loader || !g_lsplant_ready) return;
    jclass base_dex_cl = env->FindClass("dalvik/system/BaseDexClassLoader");
    if (!base_dex_cl) {
        env->ExceptionClear();
        return;
    }
    jfieldID path_list_fid = env->GetFieldID(base_dex_cl, "pathList", "Ldalvik/system/DexPathList;");
    if (!path_list_fid) {
        env->ExceptionClear();
        return;
    }
    jobject path_list = env->GetObjectField(class_loader, path_list_fid);
    if (!path_list) return;

    jclass path_list_cls = env->GetObjectClass(path_list);
    jfieldID dex_elements_fid = env->GetFieldID(path_list_cls, "dexElements", "[Ldalvik/system/DexPathList$Element;");
    if (!dex_elements_fid) {
        env->ExceptionClear();
        return;
    }
    auto elements = static_cast<jobjectArray>(env->GetObjectField(path_list, dex_elements_fid));
    if (!elements) return;

    jclass elem_cls = env->FindClass("dalvik/system/DexPathList$Element");
    jfieldID dex_file_fid = elem_cls ? env->GetFieldID(elem_cls, "dexFile", "Ldalvik/system/DexFile;") : nullptr;
    jclass dex_file_cls = env->FindClass("dalvik/system/DexFile");
    jfieldID cookie_fid = dex_file_cls ? env->GetFieldID(dex_file_cls, "mCookie", "Ljava/lang/Object;") : nullptr;
    if (!dex_file_fid || !cookie_fid) {
        env->ExceptionClear();
        return;
    }

    jsize len = env->GetArrayLength(elements);
    for (jsize i = 0; i < len; ++i) {
        jobject elem = env->GetObjectArrayElement(elements, i);
        if (!elem) continue;
        jobject dex_file = env->GetObjectField(elem, dex_file_fid);
        if (dex_file) {
            jobject cookie = env->GetObjectField(dex_file, cookie_fid);
            if (cookie) {
                (void)lsplant::MakeDexFileTrusted(env, cookie);
                env->DeleteLocalRef(cookie);
            }
            env->DeleteLocalRef(dex_file);
        }
        env->DeleteLocalRef(elem);
    }
    env->ExceptionClear();
}

// ---------- Full JNI unboxing / boxing helpers for CallNonvirtual*MethodA ----------

bool unbox_arg(JNIEnv *env, char type_code, jobject boxed, jvalue *out) {
    memset(out, 0, sizeof(*out));
    if (type_code == 'L' || type_code == '[') {
        out->l = boxed;
        return true;
    }
    if (!boxed) return true;
    switch (type_code) {
        case 'Z': {
            jclass c = env->FindClass("java/lang/Boolean");
            jmethodID m = env->GetMethodID(c, "booleanValue", "()Z");
            out->z = env->CallBooleanMethod(boxed, m);
            return !env->ExceptionCheck();
        }
        case 'B': {
            jclass c = env->FindClass("java/lang/Number");
            jmethodID m = env->GetMethodID(c, "byteValue", "()B");
            out->b = env->CallByteMethod(boxed, m);
            return !env->ExceptionCheck();
        }
        case 'C': {
            jclass c = env->FindClass("java/lang/Character");
            jmethodID m = env->GetMethodID(c, "charValue", "()C");
            out->c = env->CallCharMethod(boxed, m);
            return !env->ExceptionCheck();
        }
        case 'S': {
            jclass c = env->FindClass("java/lang/Number");
            jmethodID m = env->GetMethodID(c, "shortValue", "()S");
            out->s = env->CallShortMethod(boxed, m);
            return !env->ExceptionCheck();
        }
        case 'I': {
            jclass c = env->FindClass("java/lang/Number");
            jmethodID m = env->GetMethodID(c, "intValue", "()I");
            out->i = env->CallIntMethod(boxed, m);
            return !env->ExceptionCheck();
        }
        case 'J': {
            jclass c = env->FindClass("java/lang/Number");
            jmethodID m = env->GetMethodID(c, "longValue", "()J");
            out->j = env->CallLongMethod(boxed, m);
            return !env->ExceptionCheck();
        }
        case 'F': {
            jclass c = env->FindClass("java/lang/Number");
            jmethodID m = env->GetMethodID(c, "floatValue", "()F");
            out->f = env->CallFloatMethod(boxed, m);
            return !env->ExceptionCheck();
        }
        case 'D': {
            jclass c = env->FindClass("java/lang/Number");
            jmethodID m = env->GetMethodID(c, "doubleValue", "()D");
            out->d = env->CallDoubleMethod(boxed, m);
            return !env->ExceptionCheck();
        }
        default:
            out->l = boxed;
            return true;
    }
}

// ---------- JNI Native Methods for `org.lsposed.ng.core.HookBridge` ----------

jobject JNICALL native_hook_method(JNIEnv *env,
                                   jclass,
                                   jobject target_executable,
                                   jobject hooker_object,
                                   jobject callback_method) {
    if (!g_lsplant_ready || !target_executable || !hooker_object || !callback_method) {
        return nullptr;
    }
    return lsplant::Hook(env, target_executable, hooker_object, callback_method);
}

jboolean JNICALL native_unhook_method(JNIEnv *env, jclass, jobject target_executable) {
    if (!g_lsplant_ready || !target_executable) return JNI_FALSE;
    return lsplant::UnHook(env, target_executable) ? JNI_TRUE : JNI_FALSE;
}

jboolean JNICALL native_is_hooked(JNIEnv *env, jclass, jobject target_executable) {
    if (!g_lsplant_ready || !target_executable) return JNI_FALSE;
    return lsplant::IsHooked(env, target_executable) ? JNI_TRUE : JNI_FALSE;
}

jboolean JNICALL native_deoptimize_method(JNIEnv *env, jclass, jobject target_executable) {
    if (!g_lsplant_ready || !target_executable) return JNI_FALSE;
    return lsplant::Deoptimize(env, target_executable) ? JNI_TRUE : JNI_FALSE;
}

jobject JNICALL native_allocate_object(JNIEnv *env, jclass, jclass clazz) {
    if (!clazz) return nullptr;
    return env->AllocObject(clazz);
}

jboolean JNICALL native_instance_of(JNIEnv *env, jclass, jobject obj, jclass clazz) {
    if (!obj || !clazz) return JNI_FALSE;
    return env->IsInstanceOf(obj, clazz);
}

jboolean JNICALL native_set_trusted(JNIEnv *env, jclass, jobject cookie) {
    if (!g_lsplant_ready || !cookie) return JNI_FALSE;
    return lsplant::MakeDexFileTrusted(env, cookie) ? JNI_TRUE : JNI_FALSE;
}

void JNICALL native_trust_classloader(JNIEnv *env, jclass, jobject cl) {
    make_classloader_trusted(env, cl);
}

jboolean JNICALL native_make_inheritable(JNIEnv *env, jclass, jclass clazz) {
    if (!g_lsplant_ready || !clazz) return JNI_FALSE;
    return lsplant::MakeClassInheritable(env, clazz) ? JNI_TRUE : JNI_FALSE;
}

jint JNICALL native_gettid(JNIEnv *, jclass) {
    return static_cast<jint>(syscall(SYS_gettid));
}

jobject JNICALL native_find_class_initializer(JNIEnv *env, jclass, jclass clazz) {
    if (!clazz) return nullptr;
    jmethodID clinit = env->GetStaticMethodID(clazz, "<clinit>", "()V");
    if (!clinit) {
        env->ExceptionClear();
        return nullptr;
    }
    return env->ToReflectedMethod(clazz, clinit, JNI_TRUE);
}

// Full non-virtual invocation for BOTH Method (`invokeSpecial`) and Constructor (`<init>`).
// `shorty`: return type char ('V','Z','B','C','S','I','J','F','D','L') followed by one char per param.
jobject JNICALL native_invoke_nonvirtual(JNIEnv *env,
                                         jclass,
                                         jobject executable_obj,
                                         jclass declaring_class,
                                         jobject receiver,
                                         jstring jshorty,
                                         jobjectArray args) {
    if (!executable_obj || !declaring_class || !receiver || !jshorty) return nullptr;
    jmethodID mid = env->FromReflectedMethod(executable_obj);
    if (!mid) return nullptr;

    const char *shorty = env->GetStringUTFChars(jshorty, nullptr);
    if (!shorty || shorty[0] == '\0') {
        if (shorty) env->ReleaseStringUTFChars(jshorty, shorty);
        return nullptr;
    }
    char ret_code = shorty[0];
    size_t param_count = strlen(shorty) - 1;
    jvalue *jargs = param_count > 0 ? static_cast<jvalue *>(calloc(param_count, sizeof(jvalue))) : nullptr;
    jsize provided = args ? env->GetArrayLength(args) : 0;

    bool ok = true;
    for (size_t i = 0; i < param_count; ++i) {
        jobject elem = (static_cast<jsize>(i) < provided) ? env->GetObjectArrayElement(args, static_cast<jsize>(i)) : nullptr;
        ok = unbox_arg(env, shorty[i + 1], elem, &jargs[i]);
        if (shorty[i + 1] != 'L' && shorty[i + 1] != '[' && elem) {
            env->DeleteLocalRef(elem);
        }
        if (!ok) break;
    }
    env->ReleaseStringUTFChars(jshorty, shorty);

    if (!ok) {
        free(jargs);
        return nullptr;
    }

    jobject result = nullptr;
    switch (ret_code) {
        case 'V':
            env->CallNonvirtualVoidMethodA(receiver, declaring_class, mid, jargs);
            break;
        case 'Z': {
            jboolean v = env->CallNonvirtualBooleanMethodA(receiver, declaring_class, mid, jargs);
            if (!env->ExceptionCheck()) {
                jclass c = env->FindClass("java/lang/Boolean");
                result = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(Z)Ljava/lang/Boolean;"), v);
            }
            break;
        }
        case 'B': {
            jbyte v = env->CallNonvirtualByteMethodA(receiver, declaring_class, mid, jargs);
            if (!env->ExceptionCheck()) {
                jclass c = env->FindClass("java/lang/Byte");
                result = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(B)Ljava/lang/Byte;"), v);
            }
            break;
        }
        case 'C': {
            jchar v = env->CallNonvirtualCharMethodA(receiver, declaring_class, mid, jargs);
            if (!env->ExceptionCheck()) {
                jclass c = env->FindClass("java/lang/Character");
                result = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(C)Ljava/lang/Character;"), v);
            }
            break;
        }
        case 'S': {
            jshort v = env->CallNonvirtualShortMethodA(receiver, declaring_class, mid, jargs);
            if (!env->ExceptionCheck()) {
                jclass c = env->FindClass("java/lang/Short");
                result = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(S)Ljava/lang/Short;"), v);
            }
            break;
        }
        case 'I': {
            jint v = env->CallNonvirtualIntMethodA(receiver, declaring_class, mid, jargs);
            if (!env->ExceptionCheck()) {
                jclass c = env->FindClass("java/lang/Integer");
                result = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(I)Ljava/lang/Integer;"), v);
            }
            break;
        }
        case 'J': {
            jlong v = env->CallNonvirtualLongMethodA(receiver, declaring_class, mid, jargs);
            if (!env->ExceptionCheck()) {
                jclass c = env->FindClass("java/lang/Long");
                result = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(J)Ljava/lang/Long;"), v);
            }
            break;
        }
        case 'F': {
            jfloat v = env->CallNonvirtualFloatMethodA(receiver, declaring_class, mid, jargs);
            if (!env->ExceptionCheck()) {
                jclass c = env->FindClass("java/lang/Float");
                result = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(F)Ljava/lang/Float;"), v);
            }
            break;
        }
        case 'D': {
            jdouble v = env->CallNonvirtualDoubleMethodA(receiver, declaring_class, mid, jargs);
            if (!env->ExceptionCheck()) {
                jclass c = env->FindClass("java/lang/Double");
                result = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(D)Ljava/lang/Double;"), v);
            }
            break;
        }
        default:
            result = env->CallNonvirtualObjectMethodA(receiver, declaring_class, mid, jargs);
            break;
    }

    free(jargs);
    return result;
}

// Begin capturing the `void *handle` loaded via `Runtime.loadLibrary0(modCl, shortName)`
// so `native_init` runs on the EXACT same `soinfo` instance in `modCl`'s linker namespace.
void JNICALL native_begin_capture_native_init(JNIEnv *env, jclass, jstring jlib_name) {
    pthread_mutex_lock(&g_native_cb_mutex);
    ensure_dlopen_hooked();
    pthread_mutex_unlock(&g_native_cb_mutex);

    tl_captured_handle = nullptr;
    static thread_local char tl_name_buf[256];
    tl_name_buf[0] = '\0';
    if (jlib_name) {
        const char *s = env->GetStringUTFChars(jlib_name, nullptr);
        if (s) {
            strncpy(tl_name_buf, s, sizeof(tl_name_buf) - 1);
            tl_name_buf[sizeof(tl_name_buf) - 1] = '\0';
            env->ReleaseStringUTFChars(jlib_name, s);
        }
    }
    tl_capture_target = tl_name_buf[0] != '\0' ? tl_name_buf : ".so";
}

jboolean JNICALL native_finish_capture_native_init(JNIEnv *env, jclass, jstring jlib_name) {
    void *handle = tl_captured_handle;
    tl_capture_target = nullptr;
    tl_captured_handle = nullptr;
    if (!handle) {
        return JNI_FALSE;
    }
    const char *lib_name = jlib_name ? env->GetStringUTFChars(jlib_name, nullptr) : "unknown";
    invoke_native_init_on_handle(handle, lib_name);
    if (jlib_name) env->ReleaseStringUTFChars(jlib_name, lib_name);
    return JNI_TRUE;
}

void JNICALL native_load_native_init(JNIEnv *env, jclass, jstring japk_path, jstring jnative_libs) {
    if (!jnative_libs) return;
    const char *apk_path = japk_path ? env->GetStringUTFChars(japk_path, nullptr) : "";
    const char *libs_raw = env->GetStringUTFChars(jnative_libs, nullptr);
    if (libs_raw && libs_raw[0] != '\0') {
        char *copy = strdup(libs_raw);
        if (copy) {
            char *saveptr = nullptr;
            char *line = strtok_r(copy, "\r\n", &saveptr);
            while (line) {
                while (*line == ' ' || *line == '\t') ++line;
                if (*line != '\0' && *line != '#') {
                    load_single_native_module(apk_path, line);
                }
                line = strtok_r(nullptr, "\r\n", &saveptr);
            }
            free(copy);
        }
    }
    if (japk_path) env->ReleaseStringUTFChars(japk_path, apk_path);
    env->ReleaseStringUTFChars(jnative_libs, libs_raw);
}

// ---------- Persistent UDS RPC helpers (works seamlessly in system_server via handed-off FD!) ----------

int daemon_rpc_locked(uint16_t opcode,
                      const void *req_data,
                      uint32_t req_len,
                      bool expect_reply,
                      uint8_t **out_rep,
                      uint32_t *out_rep_len,
                      int *out_fd) {
    if (out_rep) *out_rep = nullptr;
    if (out_rep_len) *out_rep_len = 0;
    if (out_fd) *out_fd = -1;

    int fd = g_daemon_fd;
    bool owned = false;
    if (fd < 0) {
        fd = lspn_uds_connect(LSPN_DEFAULT_SOCKET);
        if (fd < 0) return -1;
        owned = true;
    }

    if (lspn_send_frame(fd, opcode, req_data, req_len, nullptr, 0) != 0) {
        if (!owned && fd == g_daemon_fd) {
            close(g_daemon_fd);
            g_daemon_fd = -1;
        } else if (owned) {
            close(fd);
        }
        return -2;
    }

    int rc = 0;
    if (expect_reply) {
        LspnFrameHeader hdr;
        uint8_t *rep = nullptr;
        int fds[4] = {-1, -1, -1, -1};
        uint32_t fd_count = 0;
        if (lspn_recv_frame(fd, &hdr, &rep, fds, 4, &fd_count) == 0) {
            if (out_fd && fd_count >= 1) {
                *out_fd = fds[0];
                for (uint32_t i = 1; i < fd_count; ++i) close(fds[i]);
            } else {
                lspn_close_fds(fds, fd_count);
            }
            if (out_rep && out_rep_len) {
                *out_rep = rep;
                *out_rep_len = hdr.payload_len;
            } else {
                free(rep);
            }
        } else {
            rc = -3;
            if (!owned && fd == g_daemon_fd) {
                close(g_daemon_fd);
                g_daemon_fd = -1;
            }
        }
    }

    if (owned) close(fd);
    return rc;
}

// ---------- JNI Native Methods for `org.lsposed.ng.core.IpcBridge` ----------

void JNICALL native_send_log(JNIEnv *env, jclass, jint level, jstring jtag, jstring jmsg) {
    // Only send over UDS when we actually have a daemon connection (system_server / root);
    // sandboxed apps log to logcat which Rust lspd's logcat collector captures persistently!
    pthread_mutex_lock(&g_daemon_mutex);
    bool has_fd = (g_daemon_fd >= 0);
    if (!has_fd) {
        pthread_mutex_unlock(&g_daemon_mutex);
        return;
    }

    const char *tag = jtag ? env->GetStringUTFChars(jtag, nullptr) : "Xposed";
    const char *msg = jmsg ? env->GetStringUTFChars(jmsg, nullptr) : "";
    size_t tag_len = strlen(tag);
    size_t msg_len = strlen(msg);
    if (tag_len > 255) tag_len = 255;

    uint32_t total = static_cast<uint32_t>(3 + tag_len + msg_len);
    uint8_t *buf = static_cast<uint8_t *>(malloc(total));
    if (buf) {
        buf[0] = static_cast<uint8_t>(level);
        buf[1] = static_cast<uint8_t>(tag_len & 0xFF);
        buf[2] = static_cast<uint8_t>((tag_len >> 8) & 0xFF);
        memcpy(buf + 3, tag, tag_len);
        memcpy(buf + 3 + tag_len, msg, msg_len);
        daemon_rpc_locked(LSPN_OP_MODULE_LOG, buf, total, false, nullptr, nullptr, nullptr);
        free(buf);
    }
    pthread_mutex_unlock(&g_daemon_mutex);

    if (jtag) env->ReleaseStringUTFChars(jtag, tag);
    if (jmsg) env->ReleaseStringUTFChars(jmsg, msg);
}

jstring JNICALL native_ipc_json_query(JNIEnv *env, jclass, jint opcode, jstring jpayload) {
    const char *payload = jpayload ? env->GetStringUTFChars(jpayload, nullptr) : "";
    uint32_t plen = static_cast<uint32_t>(strlen(payload));
    uint8_t *rep = nullptr;
    uint32_t rep_len = 0;

    pthread_mutex_lock(&g_daemon_mutex);
    int rc = daemon_rpc_locked(static_cast<uint16_t>(opcode), payload, plen, true, &rep, &rep_len, nullptr);
    pthread_mutex_unlock(&g_daemon_mutex);

    if (jpayload) env->ReleaseStringUTFChars(jpayload, payload);

    jstring result = nullptr;
    if (rc == 0 && rep) {
        result = utf8_to_jstring(env, rep, rep_len);
        free(rep);
    }
    return result;
}

jint JNICALL native_open_fd_rpc(JNIEnv *env, jclass, jint opcode, jstring jpayload) {
    const char *payload = jpayload ? env->GetStringUTFChars(jpayload, nullptr) : "";
    uint32_t plen = static_cast<uint32_t>(strlen(payload));
    int out_fd = -1;

    pthread_mutex_lock(&g_daemon_mutex);
    (void)daemon_rpc_locked(static_cast<uint16_t>(opcode), payload, plen, true, nullptr, nullptr, &out_fd);
    pthread_mutex_unlock(&g_daemon_mutex);

    if (jpayload) env->ReleaseStringUTFChars(jpayload, payload);
    return static_cast<jint>(out_fd);
}

jboolean JNICALL native_has_daemon_channel(JNIEnv *, jclass) {
    pthread_mutex_lock(&g_daemon_mutex);
    bool ok = (g_daemon_fd >= 0);
    pthread_mutex_unlock(&g_daemon_mutex);
    return ok ? JNI_TRUE : JNI_FALSE;
}

void generate_random_hooker_class_name(char *out, size_t cap) {
    static const char *kOnsets[] = {
        "B", "C", "D", "F", "G", "H", "J", "K", "M", "N", "P", "R", "S", "T", "V", "W",
        "Br", "Cr", "Dr", "Fr", "Gr", "Pr", "Tr", "St", "Sh", "Ch", "Th", "Pl", "Cl", "Fl", "Sl", "Gl"
    };
    static const char *kVowels[] = {
        "a", "e", "i", "o", "u", "ai", "ea", "ou", "ie", "oa", "au", "ei", "oo", "ee", "io", "ui"
    };
    static const char *kCodas[] = {
        "n", "r", "l", "d", "t", "s", "m", "k", "nd", "nt", "st", "ld", "rk", "rn", "lm", "rt"
    };
    uint8_t rnd[12] = {};
    FILE *ur = fopen("/dev/urandom", "rb");
    if (ur) {
        (void)fread(rnd, 1, sizeof(rnd), ur);
        fclose(ur);
    } else {
        uint64_t seed = static_cast<uint64_t>(getpid()) * 2654435761ULL ^
                        reinterpret_cast<uintptr_t>(out);
        for (size_t i = 0; i < sizeof(rnd); ++i) {
            seed = seed * 6364136223846793005ULL + 1442695040888963407ULL;
            rnd[i] = static_cast<uint8_t>(seed >> 56);
        }
    }
    snprintf(out, cap, "android.app.%s%s%s%s%s%s%s%s%s",
             kOnsets[rnd[0] % 32], kVowels[rnd[1] % 16], kCodas[rnd[2] % 16],
             kOnsets[rnd[3] % 32], kVowels[rnd[4] % 16], kCodas[rnd[5] % 16],
             kOnsets[rnd[6] % 32], kVowels[rnd[7] % 16], kCodas[rnd[8] % 16]);
}

bool init_lsplant(JNIEnv *env) {
    if (g_lsplant_ready) return true;
    if (!g_art_resolver.init("/libart.so")) {
        LOGE("failed to initialize ELF resolver for libart.so");
        return false;
    }

    static char g_generated_class_name[96] = {};
    if (g_generated_class_name[0] == '\0') {
        generate_random_hooker_class_name(g_generated_class_name, sizeof(g_generated_class_name));
    }

    lsplant::InitInfo info{
        .inline_hooker = [](void *target, void *hooker) -> void * {
            void *backup = nullptr;
            if (DobbyHook(target, hooker, &backup) == 0) {
                return backup;
            }
            return nullptr;
        },
        .inline_unhooker = [](void *func) -> bool {
            return DobbyDestroy(func) == 0;
        },
        .art_symbol_resolver = [](std::string_view symbol) -> void * {
            return g_art_resolver.find_symbol(symbol);
        },
        .art_symbol_prefix_resolver = [](std::string_view prefix) -> void * {
            return g_art_resolver.find_symbol_prefix(prefix);
        },
        .generated_class_name = g_generated_class_name,
        .generated_source_name = "",
        .generated_field_name = "a",
        .generated_method_name = "{target}",
        .executable_memory_allocator = nullptr,
        .executable_memory_recycler = nullptr,
    };

    g_lsplant_ready = lsplant::Init(env, info);
    if (!g_lsplant_ready) {
        LOGE("lsplant::Init failed!");
    }
    return g_lsplant_ready;
}

bool register_jni_natives(JNIEnv *env, jobject fw_classloader) {
    jclass cl_cls = env->FindClass("java/lang/ClassLoader");
    jmethodID load_class = env->GetMethodID(cl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    if (!load_class) return false;

    auto load_fw_class = [&](const char *name) -> jclass {
        jstring jname = env->NewStringUTF(name);
        auto cls = static_cast<jclass>(env->CallObjectMethod(fw_classloader, load_class, jname));
        env->DeleteLocalRef(jname);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return nullptr;
        }
        return cls;
    };

    jclass hook_bridge_cls = load_fw_class("org.lsposed.ng.core.HookBridge");
    if (!hook_bridge_cls) {
        LOGE("failed to load org.lsposed.ng.core.HookBridge");
        return false;
    }

    static const JNINativeMethod hook_methods[] = {
        {"nativeHookMethod", "(Ljava/lang/reflect/Executable;Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/reflect/Method;", reinterpret_cast<void *>(native_hook_method)},
        {"nativeUnhookMethod", "(Ljava/lang/reflect/Executable;)Z", reinterpret_cast<void *>(native_unhook_method)},
        {"nativeIsHooked", "(Ljava/lang/reflect/Executable;)Z", reinterpret_cast<void *>(native_is_hooked)},
        {"deoptimizeMethod", "(Ljava/lang/reflect/Executable;)Z", reinterpret_cast<void *>(native_deoptimize_method)},
        {"allocateObject", "(Ljava/lang/Class;)Ljava/lang/Object;", reinterpret_cast<void *>(native_allocate_object)},
        {"instanceOf", "(Ljava/lang/Object;Ljava/lang/Class;)Z", reinterpret_cast<void *>(native_instance_of)},
        {"setTrusted", "(Ljava/lang/Object;)Z", reinterpret_cast<void *>(native_set_trusted)},
        {"trustClassLoader", "(Ljava/lang/ClassLoader;)V", reinterpret_cast<void *>(native_trust_classloader)},
        {"makeInheritable", "(Ljava/lang/Class;)Z", reinterpret_cast<void *>(native_make_inheritable)},
        {"gettid", "()I", reinterpret_cast<void *>(native_gettid)},
        {"findClassInitializer", "(Ljava/lang/Class;)Ljava/lang/reflect/Method;", reinterpret_cast<void *>(native_find_class_initializer)},
        {"nativeInvokeNonVirtual", "(Ljava/lang/reflect/Executable;Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;", reinterpret_cast<void *>(native_invoke_nonvirtual)},
        {"nativeLoadNativeInit", "(Ljava/lang/String;Ljava/lang/String;)V", reinterpret_cast<void *>(native_load_native_init)},
        {"nativeBeginCaptureNativeInit", "(Ljava/lang/String;)V", reinterpret_cast<void *>(native_begin_capture_native_init)},
        {"nativeFinishCaptureNativeInit", "(Ljava/lang/String;)Z", reinterpret_cast<void *>(native_finish_capture_native_init)},
    };
    if (env->RegisterNatives(hook_bridge_cls, hook_methods, sizeof(hook_methods) / sizeof(hook_methods[0])) != 0) {
        env->ExceptionClear();
        LOGE("RegisterNatives(HookBridge) failed");
        return false;
    }

    jclass ipc_cls = load_fw_class("org.lsposed.ng.core.IpcBridge");
    if (ipc_cls) {
        static const JNINativeMethod ipc_methods[] = {
            {"nativeSendLog", "(ILjava/lang/String;Ljava/lang/String;)V", reinterpret_cast<void *>(native_send_log)},
            {"nativeJsonQuery", "(ILjava/lang/String;)Ljava/lang/String;", reinterpret_cast<void *>(native_ipc_json_query)},
            {"nativeOpenFdRpc", "(ILjava/lang/String;)I", reinterpret_cast<void *>(native_open_fd_rpc)},
            {"nativeHasDaemonChannel", "()Z", reinterpret_cast<void *>(native_has_daemon_channel)},
        };
        env->RegisterNatives(ipc_cls, ipc_methods, sizeof(ipc_methods) / sizeof(ipc_methods[0]));
        env->ExceptionClear();
    }

    return true;
}

void JNICALL native_consume_payload(JNIEnv *env, jclass boot_cls, jobject fw_cl) {
    SavedBootstrapPayload local{};
    pthread_mutex_lock(&g_saved_mutex);
    local = g_saved_payload;
    g_saved_payload = SavedBootstrapPayload{};
    pthread_mutex_unlock(&g_saved_mutex);

    if (!local.buf || local.len < sizeof(LspnZygiskCheckReplyHeader)) {
        free(local.buf);
        free(local.package_name);
        free(local.process_name);
        return;
    }

    LspnZygiskCheckReplyHeader reply;
    memcpy(&reply, local.buf, sizeof(reply));
    size_t pos = sizeof(LspnZygiskCheckReplyHeader);
    if (pos + reply.core_dex_len > local.len) {
        free(local.buf);
        free(local.package_name);
        free(local.process_name);
        return;
    }
    pos += reply.core_dex_len;

    auto take_dex_bb = [&](uint32_t len) -> jobject {
        if (len == 0) return nullptr;
        if (pos + len > local.len) return nullptr;
        jobject bb = bytes_to_direct_byte_buffer(env, local.buf + pos, len);
        pos += len;
        return bb;
    };

    jclass bb_cls = env->FindClass("java/nio/ByteBuffer");
    jobject api82_bb = take_dex_bb(reply.api82_dex_len);
    jobject api100_bb = take_dex_bb(reply.api100_dex_len);
    jobject api102_bb = take_dex_bb(reply.api102_dex_len);

    uint16_t mod_count = reply.module_count;
    jclass str_cls = env->FindClass("java/lang/String");
    jclass str_arr_cls = env->FindClass("[Ljava/lang/String;");
    jclass bb_arr_cls = env->FindClass("[Ljava/nio/ByteBuffer;");
    jobjectArray mod_pkgs = env->NewObjectArray(mod_count, str_cls, nullptr);
    jobjectArray mod_apks = env->NewObjectArray(mod_count, str_cls, nullptr);
    jobjectArray mod_inits = env->NewObjectArray(mod_count, str_cls, nullptr);
    jobjectArray mod_natives = env->NewObjectArray(mod_count, str_cls, nullptr);
    jintArray mod_apis = env->NewIntArray(mod_count);
    jobjectArray mod_dex_arrays = env->NewObjectArray(mod_count, bb_arr_cls, nullptr);
    jobjectArray mod_pref_groups = env->NewObjectArray(mod_count, str_arr_cls, nullptr);
    jobjectArray mod_pref_contents = env->NewObjectArray(mod_count, str_arr_cls, nullptr);

    jint *apis_buf = mod_count > 0 ? static_cast<jint *>(malloc(sizeof(jint) * mod_count)) : nullptr;

    auto make_jstr = [&](uint32_t len) -> jstring {
        if (pos + len > local.len) return env->NewString(nullptr, 0);
        jstring s = utf8_to_jstring(env, local.buf + pos, len);
        pos += len;
        return s;
    };

    for (uint16_t i = 0; i < mod_count; ++i) {
        if (pos + sizeof(LspnModuleDescHeader) > local.len) break;
        LspnModuleDescHeader mh;
        memcpy(&mh, local.buf + pos, sizeof(mh));
        pos += sizeof(mh);

        size_t need = static_cast<size_t>(mh.pkg_len) + mh.apk_path_len + mh.init_classes_len + mh.native_libs_len;
        if (pos + need > local.len) break;

        jstring jpkg = make_jstr(mh.pkg_len);
        jstring japk = make_jstr(mh.apk_path_len);
        jstring jinit = make_jstr(mh.init_classes_len);
        jstring jnative = make_jstr(mh.native_libs_len);

        env->SetObjectArrayElement(mod_pkgs, i, jpkg);
        env->SetObjectArrayElement(mod_apks, i, japk);
        env->SetObjectArrayElement(mod_inits, i, jinit);
        env->SetObjectArrayElement(mod_natives, i, jnative);
        env->DeleteLocalRef(jpkg);
        env->DeleteLocalRef(japk);
        env->DeleteLocalRef(jinit);
        env->DeleteLocalRef(jnative);

        if (apis_buf) {
            apis_buf[i] = static_cast<jint>((static_cast<uint32_t>(mh.flags) << 16) | mh.api_version);
        }

        jobjectArray dex_arr = env->NewObjectArray(mh.dex_count, bb_cls, nullptr);
        for (uint16_t d = 0; d < mh.dex_count; ++d) {
            if (pos + 4 > local.len) break;
            uint32_t dlen = 0;
            memcpy(&dlen, local.buf + pos, 4);
            pos += 4;
            jobject dbb = take_dex_bb(dlen);
            if (dbb) {
                env->SetObjectArrayElement(dex_arr, d, dbb);
                env->DeleteLocalRef(dbb);
            }
        }
        env->SetObjectArrayElement(mod_dex_arrays, i, dex_arr);
        env->DeleteLocalRef(dex_arr);

        jobjectArray pg_arr = env->NewObjectArray(mh.pref_count, str_cls, nullptr);
        jobjectArray pc_arr = env->NewObjectArray(mh.pref_count, str_cls, nullptr);
        for (uint16_t p = 0; p < mh.pref_count; ++p) {
            if (pos + 6 > local.len) break;
            uint16_t glen = 0;
            uint32_t clen = 0;
            memcpy(&glen, local.buf + pos, 2);
            memcpy(&clen, local.buf + pos + 2, 4);
            pos += 6;
            jstring jg = make_jstr(glen);
            jstring jc = make_jstr(clen);
            env->SetObjectArrayElement(pg_arr, p, jg);
            env->SetObjectArrayElement(pc_arr, p, jc);
            env->DeleteLocalRef(jg);
            env->DeleteLocalRef(jc);
        }
        env->SetObjectArrayElement(mod_pref_groups, i, pg_arr);
        env->SetObjectArrayElement(mod_pref_contents, i, pc_arr);
        env->DeleteLocalRef(pg_arr);
        env->DeleteLocalRef(pc_arr);
    }

    if (apis_buf) {
        env->SetIntArrayRegion(mod_apis, 0, mod_count, apis_buf);
        free(apis_buf);
    }

    jmethodID load_payload = env->GetStaticMethodID(
        boot_cls,
        "loadPayload",
        "(Ljava/lang/ClassLoader;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;"
        "IZLjava/lang/String;Ljava/lang/String;"
        "[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;[I[[Ljava/nio/ByteBuffer;"
        "[[Ljava/lang/String;[[Ljava/lang/String;)V");

    if (load_payload) {
        jstring jpkg_name = env->NewStringUTF(local.package_name ? local.package_name : "");
        jstring jproc_name = env->NewStringUTF(local.process_name ? local.process_name : "");
        env->CallStaticVoidMethod(
            boot_cls,
            load_payload,
            fw_cl,
            api82_bb,
            api100_bb,
            api102_bb,
            static_cast<jint>(local.api_flags),
            local.is_system_server ? JNI_TRUE : JNI_FALSE,
            jpkg_name,
            jproc_name,
            mod_pkgs,
            mod_apks,
            mod_inits,
            mod_natives,
            mod_apis,
            mod_dex_arrays,
            mod_pref_groups,
            mod_pref_contents);
        env->DeleteLocalRef(jpkg_name);
        env->DeleteLocalRef(jproc_name);
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    } else {
        env->ExceptionClear();
        LOGE("Bootstrap.loadPayload signature mismatch");
    }

    free(local.buf);
    free(local.package_name);
    free(local.process_name);
}

}  // namespace

extern "C" {

__attribute__((visibility("default")))
int lspd_bridge_bootstrap(void *jni_env_raw, const LspnBridgeInitArgs *args) {
    if (!jni_env_raw || !args || !args->reply_payload ||
        args->reply_payload_len < sizeof(LspnZygiskCheckReplyHeader)) {
        return -1;
    }
    auto *env = static_cast<JNIEnv *>(jni_env_raw);

    // Keep dup of the root-authenticated persistent UDS FD handed to system_server
    if (args->is_system_server && args->fds && args->fd_count >= 1 && args->fds[0] >= 0) {
        pthread_mutex_lock(&g_daemon_mutex);
        if (g_daemon_fd >= 0) close(g_daemon_fd);
        g_daemon_fd = dup(args->fds[0]);
        pthread_mutex_unlock(&g_daemon_mutex);
        LOGI("system_server persistent daemon UDS fd=%d", g_daemon_fd);
    }

    if (!init_lsplant(env)) {
        return -2;
    }

    LspnZygiskCheckReplyHeader reply;
    memcpy(&reply, args->reply_payload, sizeof(reply));
    size_t pos = sizeof(LspnZygiskCheckReplyHeader);

    auto take_dex_bb = [&](uint32_t len) -> jobject {
        if (len == 0) return nullptr;
        if (pos + len > args->reply_payload_len) return nullptr;
        jobject bb = bytes_to_direct_byte_buffer(env, args->reply_payload + pos, len);
        pos += len;
        return bb;
    };

    jclass bb_cls = env->FindClass("java/nio/ByteBuffer");
    jobject core_bb = take_dex_bb(reply.core_dex_len);
    if (!core_bb) {
        LOGE("missing framework-core.dex bytes (len=%u)", reply.core_dex_len);
        return -3;
    }

    jobjectArray core_dex_arr = env->NewObjectArray(1, bb_cls, core_bb);
    jclass cl_cls = env->FindClass("java/lang/ClassLoader");
    jmethodID get_sys_cl = env->GetStaticMethodID(cl_cls, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
    jobject parent_cl = env->CallStaticObjectMethod(cl_cls, get_sys_cl);

    jclass imdcl_cls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID imdcl_ctor = env->GetMethodID(imdcl_cls, "<init>", "([Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    jobject fw_cl = env->NewObject(imdcl_cls, imdcl_ctor, core_dex_arr, parent_cl);
    if (!fw_cl || env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGE("InMemoryDexClassLoader(core) creation failed");
        return -5;
    }

    make_classloader_trusted(env, fw_cl);

    if (!register_jni_natives(env, fw_cl)) {
        return -6;
    }

    pthread_mutex_lock(&g_saved_mutex);
    free(g_saved_payload.buf);
    free(g_saved_payload.package_name);
    free(g_saved_payload.process_name);
    g_saved_payload = SavedBootstrapPayload{};
    g_saved_payload.buf = static_cast<uint8_t *>(malloc(args->reply_payload_len));
    if (g_saved_payload.buf) {
        memcpy(g_saved_payload.buf, args->reply_payload, args->reply_payload_len);
        g_saved_payload.len = args->reply_payload_len;
    }
    g_saved_payload.api_flags = args->api_flags;
    g_saved_payload.is_system_server = args->is_system_server != 0;
    g_saved_payload.package_name = strdup(args->package_name ? args->package_name : "");
    g_saved_payload.process_name = strdup(args->process_name ? args->process_name : "");
    pthread_mutex_unlock(&g_saved_mutex);

    jmethodID load_class = env->GetMethodID(cl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring boot_name = env->NewStringUTF("org.lsposed.ng.core.Bootstrap");
    auto boot_cls = static_cast<jclass>(env->CallObjectMethod(fw_cl, load_class, boot_name));
    env->DeleteLocalRef(boot_name);
    if (!boot_cls || env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGE("failed to load org.lsposed.ng.core.Bootstrap");
        return -7;
    }

    static const JNINativeMethod boot_methods[] = {
        {"nativeConsumePayload", "(Ljava/lang/ClassLoader;)V", reinterpret_cast<void *>(native_consume_payload)},
    };
    if (env->RegisterNatives(boot_cls, boot_methods, 1) != 0) {
        env->ExceptionClear();
        LOGE("RegisterNatives(Bootstrap) failed");
        return -8;
    }

    jmethodID boot_arm = env->GetStaticMethodID(
        boot_cls,
        "arm",
        "(Ljava/lang/ClassLoader;IZLjava/lang/String;Ljava/lang/String;II)V");
    if (!boot_arm) {
        env->ExceptionClear();
        LOGE("Bootstrap.arm signature mismatch");
        return -8;
    }

    jstring jpkg_name = env->NewStringUTF(args->package_name ? args->package_name : "");
    jstring jproc_name = env->NewStringUTF(args->process_name ? args->process_name : "");
    env->CallStaticVoidMethod(
        boot_cls,
        boot_arm,
        fw_cl,
        static_cast<jint>(args->api_flags),
        args->is_system_server ? JNI_TRUE : JNI_FALSE,
        jpkg_name,
        jproc_name,
        static_cast<jint>(reply.bridge_tx_code),
        static_cast<jint>(reply.bridge_token_seed));
    env->DeleteLocalRef(jpkg_name);
    env->DeleteLocalRef(jproc_name);

    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return -9;
    }
    return 0;
}

}  // extern "C"
