#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Must stay wire-compatible with `crates/protocol/src/lib.rs`.
#define LSPN_FRAME_MAGIC       0x4C53504Eu
#define LSPN_PROTOCOL_VERSION  1u
#define LSPN_MAX_PAYLOAD       (96u * 1024u * 1024u)
#define LSPN_MAX_FDS           64u
#define LSPN_DEFAULT_SOCKET    "/data/adb/lspd/run/lspd.sock"

enum LspnOpCode : uint16_t {
    LSPN_OP_ZYGISK_CHECK_APP       = 0x0001,
    LSPN_OP_ZYGISK_CHECK_APP_REPLY = 0x0002,
    LSPN_OP_DEX2OAT_QUERY          = 0x0003,
    LSPN_OP_DEX2OAT_REPLY          = 0x0004,
    LSPN_OP_MODULE_LOG             = 0x0005,
    LSPN_OP_REMOTE_PREFS_GET       = 0x0006,
    LSPN_OP_REMOTE_FILE_LIST       = 0x0007,
    LSPN_OP_REMOTE_FILE_OPEN       = 0x0008,
    LSPN_OP_HOOK_DEBUG_RECORD      = 0x0009,
    LSPN_OP_REMOTE_PREFS_SET       = 0x000A,
    LSPN_OP_REMOTE_PREFS_DELETE    = 0x000B,
    LSPN_OP_REMOTE_FILE_OPEN_RW    = 0x000C,
    LSPN_OP_REMOTE_FILE_DELETE     = 0x000D,
    LSPN_OP_LOGS_OPEN_FD           = 0x000E,
    LSPN_OP_MANAGER_OP             = 0x000F,
    LSPN_OP_CTL_REQUEST            = 0x0100,
    LSPN_OP_CTL_RESPONSE           = 0x0101,
    LSPN_OP_ERROR                  = 0xFFFF,
};

enum LspnApiFlags : uint8_t {
    LSPN_FLAG_NEED_API_82          = 1u << 0,
    LSPN_FLAG_NEED_API_102         = 1u << 1,
    LSPN_FLAG_HOOK_DEBUG           = 1u << 2,
    LSPN_FLAG_VERBOSE_LOG          = 1u << 3,
    LSPN_FLAG_ENABLE_RES_HOOK      = 1u << 4,
    LSPN_FLAG_NEED_API_100         = 1u << 5,
    LSPN_FLAG_IS_SELF_MODULE       = 1u << 6,
    LSPN_FLAG_IS_PARASITIC_HOST    = 1u << 7,
};

enum LspnTargetAbi : uint8_t {
    LSPN_ABI_ARM64_V8A   = 0,
    LSPN_ABI_ARMEABI_V7A = 1,
    LSPN_ABI_X86_64      = 2,
    LSPN_ABI_RISCV64     = 3,
};

static inline uint8_t lspn_current_abi(void) {
#if defined(__aarch64__)
    return LSPN_ABI_ARM64_V8A;
#elif defined(__arm__)
    return LSPN_ABI_ARMEABI_V7A;
#elif defined(__x86_64__)
    return LSPN_ABI_X86_64;
#elif defined(__riscv) && (__riscv_xlen == 64)
    return LSPN_ABI_RISCV64;
#else
    return LSPN_ABI_ARM64_V8A;
#endif
}

#pragma pack(push, 1)

typedef struct LspnFrameHeader {
    uint32_t magic;
    uint16_t version;
    uint16_t opcode;
    uint32_t payload_len;
    uint32_t fd_count;
} LspnFrameHeader;

typedef struct LspnZygiskCheckReqHeader {
    uint32_t uid;
    uint32_t pid;
    uint8_t  abi;
    uint8_t  is_system_server;
    uint16_t pkg_len;
    uint16_t proc_len;
    uint16_t reserved;
} LspnZygiskCheckReqHeader;

typedef struct LspnZygiskCheckReplyHeader {
    uint8_t  inject;
    uint8_t  api_flags;
    uint16_t module_count;
    uint32_t bridge_tx_code;
    uint32_t bridge_token_seed;
    uint32_t core_dex_len;
    uint32_t api82_dex_len;
    uint32_t api100_dex_len;
    uint32_t api102_dex_len;
} LspnZygiskCheckReplyHeader;

typedef struct LspnModuleDescHeader {
    uint16_t api_version;
    uint16_t flags;
    uint16_t dex_count;
    uint16_t pref_count;
    uint16_t pkg_len;
    uint16_t apk_path_len;
    uint16_t init_classes_len;
    uint16_t native_libs_len;
} LspnModuleDescHeader;

#pragma pack(pop)

// Entrypoint exported by `liblspd_bridge.so` (loaded from anonymous memfd).
typedef struct LspnBridgeInitArgs {
    uint8_t        api_flags;
    uint8_t        is_system_server;
    uint32_t       uid;
    const char    *package_name;
    const char    *process_name;
    const uint8_t *reply_payload;
    uint32_t       reply_payload_len;
    const int     *fds;
    uint32_t       fd_count;
} LspnBridgeInitArgs;

typedef int (*LspnBridgeBootstrapFn)(void *jni_env, const LspnBridgeInitArgs *args);

#ifdef __cplusplus
}
#endif
