// C++ ART Hook Engine & JNI Bridge (`liblspd_bridge.so`).
// Loaded purely from anonymous memfd ONLY inside scoped processes.
// Reuses upstream LSPlant + Dobby (static) with -fno-exceptions -fno-rtti.

#include "elf_resolver.h"
#include "../common/ipc_protocol.h"
#include "../common/mini_log.h"
#include "../common/uds_client.h"

#include <dobby.h>
#include <lsplant.hpp>

#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

namespace {

lspn::ElfResolver g_art_resolver;
bool g_lsplant_ready = false;

// Copy raw DEX bytes into an anonymous private mmap (safe for the lifetime of the InMemoryDexClassLoader).
jobject bytes_to_direct_byte_buffer(JNIEnv *env, const uint8_t *data, uint32_t len) {
    if (!data || len == 0) return nullptr;
    void *mem = mmap(nullptr, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) return nullptr;
    memcpy(mem, data, len);
    mprotect(mem, len, PROT_READ);
    return env->NewDirectByteBuffer(mem, static_cast<jlong>(len));
}

// Mark all DexFile cookies inside an InMemoryDexClassLoader as trusted via LSPlant
// so our framework classes can access hidden Android APIs on Android 9~17.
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

jobject JNICALL native_invoke_special(JNIEnv *env,
                                      jclass,
                                      jobject method_obj,
                                      jclass declaring_class,
                                      jobject receiver,
                                      jobjectArray args) {
    // Fallback reflective invocation via JNI CallNonvirtualObjectMethodA for invokeSpecial semantics.
    if (!method_obj || !declaring_class || !receiver) return nullptr;
    jmethodID mid = env->FromReflectedMethod(method_obj);
    if (!mid) return nullptr;
    // Non-primitive general path handled cleanly in Java Invoker; native hook handles zero-arg fast path.
    if (!args || env->GetArrayLength(args) == 0) {
        return env->CallNonvirtualObjectMethod(receiver, declaring_class, mid);
    }
    return nullptr;
}

// ---------- JNI Native Methods for `org.lsposed.ng.core.IpcBridge` ----------

void JNICALL native_send_log(JNIEnv *env, jclass, jint level, jstring jtag, jstring jmsg) {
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

        int fd = lspn_uds_connect(LSPN_DEFAULT_SOCKET);
        if (fd >= 0) {
            lspn_send_frame(fd, LSPN_OP_MODULE_LOG, buf, total, nullptr, 0);
            close(fd);
        }
        free(buf);
    }

    if (jtag) env->ReleaseStringUTFChars(jtag, tag);
    if (jmsg) env->ReleaseStringUTFChars(jmsg, msg);
}

jstring JNICALL native_ipc_json_query(JNIEnv *env, jclass, jint opcode, jstring jpayload) {
    const char *payload = jpayload ? env->GetStringUTFChars(jpayload, nullptr) : "";
    int fd = lspn_uds_connect(LSPN_DEFAULT_SOCKET);
    jstring result = nullptr;
    if (fd >= 0) {
        if (lspn_send_frame(fd,
                            static_cast<uint16_t>(opcode),
                            payload,
                            static_cast<uint32_t>(strlen(payload)),
                            nullptr,
                            0) == 0) {
            LspnFrameHeader hdr;
            uint8_t *rep = nullptr;
            if (lspn_recv_frame(fd, &hdr, &rep, nullptr, 0, nullptr) == 0 && rep) {
                char *cstr = static_cast<char *>(malloc(hdr.payload_len + 1));
                if (cstr) {
                    memcpy(cstr, rep, hdr.payload_len);
                    cstr[hdr.payload_len] = '\0';
                    result = env->NewStringUTF(cstr);
                    free(cstr);
                }
                free(rep);
            }
        }
        close(fd);
    }
    if (jpayload) env->ReleaseStringUTFChars(jpayload, payload);
    return result;
}

jint JNICALL native_open_remote_file_fd(JNIEnv *env, jclass, jstring jpayload) {
    const char *payload = jpayload ? env->GetStringUTFChars(jpayload, nullptr) : "";
    int fd = lspn_uds_connect(LSPN_DEFAULT_SOCKET);
    int out_fd = -1;
    if (fd >= 0) {
        if (lspn_send_frame(fd,
                            LSPN_OP_REMOTE_FILE_OPEN,
                            payload,
                            static_cast<uint32_t>(strlen(payload)),
                            nullptr,
                            0) == 0) {
            LspnFrameHeader hdr;
            uint8_t *rep = nullptr;
            int fds[4] = {-1, -1, -1, -1};
            uint32_t fd_count = 0;
            if (lspn_recv_frame(fd, &hdr, &rep, fds, 4, &fd_count) == 0) {
                if (fd_count >= 1) {
                    out_fd = fds[0];
                    for (uint32_t i = 1; i < fd_count; ++i) close(fds[i]);
                }
                free(rep);
            }
        }
        close(fd);
    }
    if (jpayload) env->ReleaseStringUTFChars(jpayload, payload);
    return static_cast<jint>(out_fd);
}

bool init_lsplant(JNIEnv *env) {
    if (g_lsplant_ready) return true;
    if (!g_art_resolver.init("/libart.so")) {
        LOGE("failed to initialize ELF resolver for libart.so");
        return false;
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
        .generated_class_name = "LSPHooker_",
        .generated_source_name = "",
        .generated_field_name = "h",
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
        {"nativeInvokeSpecial", "(Ljava/lang/reflect/Method;Ljava/lang/Class;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", reinterpret_cast<void *>(native_invoke_special)},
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
            {"nativeOpenRemoteFileFd", "(Ljava/lang/String;)I", reinterpret_cast<void *>(native_open_remote_file_fd)},
        };
        env->RegisterNatives(ipc_cls, ipc_methods, sizeof(ipc_methods) / sizeof(ipc_methods[0]));
        env->ExceptionClear();
    }

    return true;
}

}  // namespace

extern "C" {

// Single exported symbol in liblspd_bridge.so (all other symbols hidden).
__attribute__((visibility("default")))
int lspd_bridge_bootstrap(void *jni_env_raw, const LspnBridgeInitArgs *args) {
    if (!jni_env_raw || !args || !args->reply_payload ||
        args->reply_payload_len < sizeof(LspnZygiskCheckReplyHeader)) {
        return -1;
    }
    auto *env = static_cast<JNIEnv *>(jni_env_raw);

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
    jobject api82_bb = take_dex_bb(reply.api82_dex_len);
    jobject api100_bb = take_dex_bb(reply.api100_dex_len);
    jobject api102_bb = take_dex_bb(reply.api102_dex_len);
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

    // Parse module descriptors + inline multi-dex ByteBuffer[][] + preloaded prefs String[][][]
    uint16_t mod_count = reply.module_count;
    jclass str_cls = env->FindClass("java/lang/String");
    jclass str_arr_cls = env->FindClass("[Ljava/lang/String;");
    jclass bb_arr_cls = env->FindClass("[Ljava/nio/ByteBuffer;");
    jobjectArray mod_pkgs = env->NewObjectArray(mod_count, str_cls, nullptr);
    jobjectArray mod_apks = env->NewObjectArray(mod_count, str_cls, nullptr);
    jobjectArray mod_inits = env->NewObjectArray(mod_count, str_cls, nullptr);
    jintArray mod_apis = env->NewIntArray(mod_count);
    jobjectArray mod_dex_arrays = env->NewObjectArray(mod_count, bb_arr_cls, nullptr);
    jobjectArray mod_pref_groups = env->NewObjectArray(mod_count, str_arr_cls, nullptr);
    jobjectArray mod_pref_contents = env->NewObjectArray(mod_count, str_arr_cls, nullptr);

    jint *apis_buf = mod_count > 0 ? static_cast<jint *>(malloc(sizeof(jint) * mod_count)) : nullptr;

    for (uint16_t i = 0; i < mod_count; ++i) {
        if (pos + sizeof(LspnModuleDescHeader) > args->reply_payload_len) break;
        LspnModuleDescHeader mh;
        memcpy(&mh, args->reply_payload + pos, sizeof(mh));
        pos += sizeof(mh);

        size_t need = static_cast<size_t>(mh.pkg_len) + mh.apk_path_len + mh.init_classes_len;
        if (pos + need > args->reply_payload_len) break;

        auto make_jstr = [&](uint32_t len) -> jstring {
            if (pos + len > args->reply_payload_len) return env->NewStringUTF("");
            char *tmp = static_cast<char *>(malloc(len + 1));
            if (!tmp) {
                pos += len;
                return env->NewStringUTF("");
            }
            memcpy(tmp, args->reply_payload + pos, len);
            tmp[len] = '\0';
            pos += len;
            jstring s = env->NewStringUTF(tmp);
            free(tmp);
            return s;
        };

        jstring jpkg = make_jstr(mh.pkg_len);
        jstring japk = make_jstr(mh.apk_path_len);
        jstring jinit = make_jstr(mh.init_classes_len);

        env->SetObjectArrayElement(mod_pkgs, i, jpkg);
        env->SetObjectArrayElement(mod_apks, i, japk);
        env->SetObjectArrayElement(mod_inits, i, jinit);
        env->DeleteLocalRef(jpkg);
        env->DeleteLocalRef(japk);
        env->DeleteLocalRef(jinit);

        if (apis_buf) apis_buf[i] = static_cast<jint>(mh.api_version);

        jobjectArray dex_arr = env->NewObjectArray(mh.dex_count, bb_cls, nullptr);
        for (uint16_t d = 0; d < mh.dex_count; ++d) {
            if (pos + 4 > args->reply_payload_len) break;
            uint32_t dlen = 0;
            memcpy(&dlen, args->reply_payload + pos, 4);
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
            if (pos + 6 > args->reply_payload_len) break;
            uint16_t glen = 0;
            uint32_t clen = 0;
            memcpy(&glen, args->reply_payload + pos, 2);
            memcpy(&clen, args->reply_payload + pos + 2, 4);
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

    // Invoke `org.lsposed.ng.core.Bootstrap.init(...)`
    jmethodID load_class = env->GetMethodID(cl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring boot_name = env->NewStringUTF("org.lsposed.ng.core.Bootstrap");
    auto boot_cls = static_cast<jclass>(env->CallObjectMethod(fw_cl, load_class, boot_name));
    env->DeleteLocalRef(boot_name);
    if (!boot_cls || env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGE("failed to load org.lsposed.ng.core.Bootstrap");
        return -7;
    }

    jmethodID boot_init = env->GetStaticMethodID(
        boot_cls,
        "init",
        "(Ljava/lang/ClassLoader;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;"
        "IZLjava/lang/String;Ljava/lang/String;"
        "[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;[I[[Ljava/nio/ByteBuffer;"
        "[[Ljava/lang/String;[[Ljava/lang/String;)V");
    if (!boot_init) {
        env->ExceptionClear();
        LOGE("Bootstrap.init signature mismatch");
        return -8;
    }

    jstring jpkg_name = env->NewStringUTF(args->package_name ? args->package_name : "");
    jstring jproc_name = env->NewStringUTF(args->process_name ? args->process_name : "");
    env->CallStaticVoidMethod(
        boot_cls,
        boot_init,
        fw_cl,
        api82_bb,
        api100_bb,
        api102_bb,
        static_cast<jint>(args->api_flags),
        args->is_system_server ? JNI_TRUE : JNI_FALSE,
        jpkg_name,
        jproc_name,
        mod_pkgs,
        mod_apks,
        mod_inits,
        mod_apis,
        mod_dex_arrays,
        mod_pref_groups,
        mod_pref_contents);

    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return -9;
    }
    return 0;
}

}  // extern "C"
