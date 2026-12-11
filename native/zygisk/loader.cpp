// Ultra-slim Zygisk v5 injection loader (C++20, -fno-exceptions -fno-rtti, zero STL).
// Non-scoped apps immediately set DLCLOSE_MODULE_LIBRARY with zero memory residue.

#include <sys/types.h>
#include "zygisk.hpp"
#include "../common/ipc_protocol.h"
#include "../common/mini_log.h"
#include "../common/uds_client.h"

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

extern "C" int lspd_bridge_bootstrap(void *jni_env_raw, const LspnBridgeInitArgs *args);

namespace {

// Process UID / GID constants matching Android android_filesystem_config.h
constexpr uint32_t PER_USER_RANGE = 100000;
constexpr uint32_t SHELL_UID = 2000;
constexpr uint32_t SHARED_RELRO_UID = 1037;
constexpr uint32_t FIRST_APP_ZYGOTE_ISOLATED_UID = 90000;
constexpr uint32_t LAST_APP_ZYGOTE_ISOLATED_UID = 98999;
constexpr uint32_t FIRST_ISOLATED_UID = 99000;
constexpr uint32_t LAST_ISOLATED_UID = 99999;
constexpr jint GID_INET = 3003;

constexpr const char *PARASITIC_HOST_PKG = "com.android.shell";
constexpr const char *PARASITIC_MANAGER_PROC = "org.lsposed.manager";

// Extract package name from `/data/user/0/<pkg>` or `/data/data/<pkg>`,
// falling back to process name prefix before ':'.
void extract_package_name(const char *app_data_dir,
                          const char *nice_name,
                          char *out,
                          size_t out_cap) {
    if (!out || out_cap == 0) return;
    out[0] = '\0';

    if (app_data_dir && app_data_dir[0] != '\0') {
        const char *last_slash = strrchr(app_data_dir, '/');
        if (last_slash && last_slash[1] != '\0') {
            strncpy(out, last_slash + 1, out_cap - 1);
            out[out_cap - 1] = '\0';
            return;
        }
    }

    if (nice_name && nice_name[0] != '\0') {
        const char *colon = strchr(nice_name, ':');
        size_t len = colon ? static_cast<size_t>(colon - nice_name) : strlen(nice_name);
        if (len >= out_cap) len = out_cap - 1;
        memcpy(out, nice_name, len);
        out[len] = '\0';
    }
}

class LspNgZygiskModule final : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        should_inject_ = false;
        is_parasitic_manager_ = false;
        is_system_server_ = false;
        uid_ = static_cast<uint32_t>(args->uid);

        jstring orig_nice_name = args->nice_name;
        jstring orig_data_dir = args->app_data_dir;
        const char *nice_name = nullptr;
        const char *data_dir = nullptr;
        if (orig_nice_name) {
            nice_name = env_->GetStringUTFChars(orig_nice_name, nullptr);
        }
        if (orig_data_dir) {
            data_dir = env_->GetStringUTFChars(orig_data_dir, nullptr);
        }

        extract_package_name(data_dir, nice_name, pkg_name_, sizeof(pkg_name_));
        if (nice_name) {
            strncpy(proc_name_, nice_name, sizeof(proc_name_) - 1);
            proc_name_[sizeof(proc_name_) - 1] = '\0';
        } else {
            strncpy(proc_name_, pkg_name_, sizeof(proc_name_) - 1);
            proc_name_[sizeof(proc_name_) - 1] = '\0';
        }

        // Official LSPosed parity: dedicated parasitic manager process (`org.lsposed.manager`
        // running under UID 2000 / `com.android.shell`).
        //   1. Ensure GID_INET (3003) is present in both `new_gids` (native setgroups) and
        //      original `args->gids` (Zygote#forkAndSpecialize NetworkUtils check).
        //   2. Temporarily map `args->nice_name` to `com.android.shell` during Zygote
        //      specialization so SELinux/AppOps specialize cleanly, then restore
        //      `org.lsposed.manager` in `postAppSpecialize`.
        const uint32_t app_id = uid_ % PER_USER_RANGE;
        if (app_id == SHELL_UID && nice_name && strcmp(nice_name, PARASITIC_MANAGER_PROC) == 0) {
            is_parasitic_manager_ = true;
            LOGI("Parasitic manager process detected (%s, uid=%u)", nice_name, uid_);

            jintArray orig_gids = args->gids;
            if (orig_gids) {
                jsize orig_len = env_->GetArrayLength(orig_gids);
                bool has_inet = false;
                jint *orig_elems = env_->GetIntArrayElements(orig_gids, nullptr);
                if (orig_elems) {
                    for (jsize i = 0; i < orig_len; ++i) {
                        if (orig_elems[i] == GID_INET) {
                            has_inet = true;
                            break;
                        }
                    }
                    if (!has_inet) {
                        jintArray new_gids = env_->NewIntArray(orig_len + 1);
                        if (new_gids && !env_->ExceptionCheck()) {
                            env_->SetIntArrayRegion(new_gids, 0, orig_len, orig_elems);
                            jint inet_gid = GID_INET;
                            env_->SetIntArrayRegion(new_gids, orig_len, 1, &inet_gid);
                            if (orig_len > 0) {
                                // Ensure Zygote#forkAndSpecialize's containsInetGid(gids) sees INET
                                env_->SetIntArrayRegion(orig_gids, 0, 1, &inet_gid);
                            }
                            args->gids = new_gids;
                        } else if (env_->ExceptionCheck()) {
                            env_->ExceptionClear();
                        }
                    }
                    env_->ReleaseIntArrayElements(orig_gids, orig_elems, JNI_ABORT);
                }
            }
            args->nice_name = env_->NewStringUTF(PARASITIC_HOST_PKG);
        }

        if (nice_name) env_->ReleaseStringUTFChars(orig_nice_name, nice_name);
        if (data_dir) env_->ReleaseStringUTFChars(orig_data_dir, data_dir);

        // Skip non-target processes before touching companion socket:
        //   - No app_data_dir
        //   - Child zygotes (webview_zygote, app_zygote)
        //   - Isolated processes (WebView renderers 90000..99999) and SHARED_RELRO_UID (1037)
        if (!args->app_data_dir ||
            (args->is_child_zygote && *args->is_child_zygote) ||
            (app_id >= FIRST_ISOLATED_UID && app_id <= LAST_ISOLATED_UID) ||
            (app_id >= FIRST_APP_ZYGOTE_ISOLATED_UID && app_id <= LAST_APP_ZYGOTE_ISOLATED_UID) ||
            app_id == SHARED_RELRO_UID) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        query_daemon_via_companion();
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *args) override {
        if (is_parasitic_manager_ && args) {
            args->nice_name = env_->NewStringUTF(PARASITIC_MANAGER_PROC);
        }
        if (should_inject_) {
            bootstrap_in_memory();
        }
        cleanup();
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
        uid_ = 1000;
        is_system_server_ = true;
        strncpy(pkg_name_, "android", sizeof(pkg_name_) - 1);
        strncpy(proc_name_, "system", sizeof(proc_name_) - 1);
        query_daemon_via_companion();
    }

    void postServerSpecialize(const zygisk::ServerSpecializeArgs *) override {
        if (should_inject_) {
            bootstrap_in_memory();
        }
        cleanup();
    }

private:
    void query_daemon_via_companion() {
        int cfd = api_->connectCompanion();
        if (cfd < 0) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        size_t pkg_len = strlen(pkg_name_);
        size_t proc_len = strlen(proc_name_);
        size_t total_len = sizeof(LspnZygiskCheckReqHeader) + pkg_len + proc_len;
        uint8_t *req_buf = static_cast<uint8_t *>(malloc(total_len));
        if (!req_buf) {
            close(cfd);
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        LspnZygiskCheckReqHeader hdr;
        hdr.uid = uid_;
        hdr.pid = static_cast<uint32_t>(getpid());
        hdr.abi = lspn_current_abi();
        hdr.is_system_server = is_system_server_ ? 1 : 0;
        hdr.pkg_len = static_cast<uint16_t>(pkg_len);
        hdr.proc_len = static_cast<uint16_t>(proc_len);
        hdr.reserved = 0;

        memcpy(req_buf, &hdr, sizeof(hdr));
        memcpy(req_buf + sizeof(hdr), pkg_name_, pkg_len);
        memcpy(req_buf + sizeof(hdr) + pkg_len, proc_name_, proc_len);

        int send_rc = lspn_send_frame(
            cfd,
            LSPN_OP_ZYGISK_CHECK_APP,
            req_buf,
            static_cast<uint32_t>(total_len),
            nullptr,
            0);
        free(req_buf);

        if (send_rc != 0) {
            close(cfd);
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        LspnFrameHeader rep_hdr;
        uint8_t *rep_payload = nullptr;
        uint32_t rep_fd_count = 0;
        int recv_rc = lspn_recv_frame(
            cfd,
            &rep_hdr,
            &rep_payload,
            received_fds_,
            LSPN_MAX_FDS,
            &rep_fd_count);
        close(cfd);

        if (recv_rc != 0 ||
            rep_hdr.opcode != LSPN_OP_ZYGISK_CHECK_APP_REPLY ||
            !rep_payload ||
            rep_hdr.payload_len < sizeof(LspnZygiskCheckReplyHeader)) {
            LOGE("query_daemon_via_companion(%s): recv_rc=%d op=0x%x len=%u fds=%u",
                 pkg_name_, recv_rc, rep_hdr.opcode, rep_hdr.payload_len, rep_fd_count);
            if (rep_payload) free(rep_payload);
            lspn_close_fds(received_fds_, rep_fd_count);
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        const auto *reply = reinterpret_cast<const LspnZygiskCheckReplyHeader *>(rep_payload);
        if (reply->inject == 0 || reply->core_dex_len == 0) {
            // Strictly NOT in scope: unload immediately via DLCLOSE_MODULE_LIBRARY, zero memory trace!
            free(rep_payload);
            lspn_close_fds(received_fds_, rep_fd_count);
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        LOGI("scoped %s (uid=%u): inject=1 mods=%u core=%uB api82=%uB api100=%uB api102=%uB flags=0x%02x",
             pkg_name_, uid_, reply->module_count, reply->core_dex_len,
             reply->api82_dex_len, reply->api100_dex_len, reply->api102_dex_len, reply->api_flags);
        should_inject_ = true;
        api_flags_ = reply->api_flags;
        reply_payload_ = rep_payload;
        reply_payload_len_ = rep_hdr.payload_len;
        received_fd_count_ = rep_fd_count;
    }

    void bootstrap_in_memory() {
        LspnBridgeInitArgs init_args;
        init_args.api_flags = api_flags_;
        init_args.is_system_server = is_system_server_ ? 1 : 0;
        init_args.uid = uid_;
        init_args.package_name = pkg_name_;
        init_args.process_name = proc_name_;
        init_args.reply_payload = reply_payload_;
        init_args.reply_payload_len = reply_payload_len_;
        init_args.fds = received_fds_;
        init_args.fd_count = received_fd_count_;

        int rc = lspd_bridge_bootstrap(env_, &init_args);
        if (rc != 0) {
            LOGE("lspd_bridge_bootstrap returned %d for %s", rc, pkg_name_);
        } else {
            LOGI("lspd_bridge_bootstrap succeeded for %s", pkg_name_);
        }
    }

    void cleanup() {
        if (reply_payload_) {
            free(reply_payload_);
            reply_payload_ = nullptr;
            reply_payload_len_ = 0;
        }
        lspn_close_fds(received_fds_, received_fd_count_);
        received_fd_count_ = 0;
        should_inject_ = false;
    }

    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    bool should_inject_ = false;
    bool is_parasitic_manager_ = false;
    bool is_system_server_ = false;
    uint8_t api_flags_ = 0;
    uint32_t uid_ = 0;
    char pkg_name_[256] = {};
    char proc_name_[256] = {};
    uint8_t *reply_payload_ = nullptr;
    uint32_t reply_payload_len_ = 0;
    int received_fds_[LSPN_MAX_FDS] = {};
    uint32_t received_fd_count_ = 0;
};

// Root companion handler: proxies binary request + SCM_RIGHTS memfds between
// Zygote child processes and the pure-native Rust `lspd` daemon.
void companion_handler(int client_fd) {
    LspnFrameHeader req_hdr;
    uint8_t *req_payload = nullptr;
    int req_fds[LSPN_MAX_FDS];
    uint32_t req_fd_count = 0;

    if (lspn_recv_frame(client_fd, &req_hdr, &req_payload, req_fds, LSPN_MAX_FDS, &req_fd_count) != 0) {
        return;
    }

    int daemon_fd = lspn_uds_connect(LSPN_DEFAULT_SOCKET);
    if (daemon_fd < 0) {
        free(req_payload);
        lspn_close_fds(req_fds, req_fd_count);
        LspnZygiskCheckReplyHeader skip = {};
        lspn_send_frame(client_fd, LSPN_OP_ZYGISK_CHECK_APP_REPLY, &skip, sizeof(skip), nullptr, 0);
        return;
    }

    bool is_sys_server_req = false;
    if (req_hdr.opcode == LSPN_OP_ZYGISK_CHECK_APP &&
        req_payload &&
        req_hdr.payload_len >= sizeof(LspnZygiskCheckReqHeader)) {
        const auto *chk = reinterpret_cast<const LspnZygiskCheckReqHeader *>(req_payload);
        is_sys_server_req = (chk->is_system_server != 0);
    }

    int send_rc = lspn_send_frame(
        daemon_fd, req_hdr.opcode, req_payload, req_hdr.payload_len, req_fds, req_fd_count);
    free(req_payload);
    lspn_close_fds(req_fds, req_fd_count);

    if (send_rc != 0) {
        close(daemon_fd);
        return;
    }

    LspnFrameHeader rep_hdr;
    uint8_t *rep_payload = nullptr;
    int rep_fds[LSPN_MAX_FDS];
    uint32_t rep_fd_count = 0;

    int rrc = lspn_recv_frame(daemon_fd, &rep_hdr, &rep_payload, rep_fds, LSPN_MAX_FDS, &rep_fd_count);
    if (rrc == 0) {
        // For system_server, attach a fresh persistent root-authenticated UDS FD to Rust `lspd`
        // so `system_server` (UID 1000) can perform bidirectional RPC & FD passing with ZERO
        // `/data/adb` traversal or SELinux denials!
        int sys_persist_fd = -1;
        if (is_sys_server_req && rep_fd_count < LSPN_MAX_FDS) {
            sys_persist_fd = lspn_uds_connect(LSPN_DEFAULT_SOCKET);
            if (sys_persist_fd >= 0) {
                rep_fds[rep_fd_count++] = sys_persist_fd;
            }
        }
        int src = lspn_send_frame(
            client_fd, rep_hdr.opcode, rep_payload, rep_hdr.payload_len, rep_fds, rep_fd_count);
        if (src != 0) {
            LOGE("companion: send_frame to zygote failed (fds=%u, len=%u)", rep_fd_count, rep_hdr.payload_len);
        }
        free(rep_payload);
        lspn_close_fds(rep_fds, rep_fd_count);
    } else {
        LOGE("companion: recv_frame from lspd failed (rc=%d)", rrc);
    }

    close(daemon_fd);
}

}  // namespace

REGISTER_ZYGISK_MODULE(LspNgZygiskModule)
REGISTER_ZYGISK_COMPANION(companion_handler)
