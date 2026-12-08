// Slim C++ dex2oat wrapper (-fno-exceptions -fno-rtti, zero STL).
// Ensures AOT compilation does not aggressively inline hookable methods on Android 9~17.

#include "../common/ipc_protocol.h"
#include "../common/uds_client.h"

#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static bool should_disable_inline() {
    int fd = lspn_uds_connect(LSPN_DEFAULT_SOCKET);
    if (fd < 0) return true; // default safe when lspd is booting
    if (lspn_send_frame(fd, LSPN_OP_DEX2OAT_QUERY, nullptr, 0, nullptr, 0) != 0) {
        close(fd);
        return true;
    }
    LspnFrameHeader hdr;
    uint8_t *payload = nullptr;
    bool enabled = true;
    if (lspn_recv_frame(fd, &hdr, &payload, nullptr, 0, nullptr) == 0) {
        if (hdr.opcode == LSPN_OP_DEX2OAT_REPLY && payload && hdr.payload_len >= 1) {
            enabled = (payload[0] != 0);
        }
        free(payload);
    }
    close(fd);
    return enabled;
}

static const char *find_real_dex2oat() {
#if defined(__LP64__)
    const char *candidates[] = {
        "/apex/com.android.art/bin/dex2oat64",
        "/apex/com.android.runtime/bin/dex2oat64",
        "/system/bin/dex2oat64",
        "/apex/com.android.art/bin/dex2oat",
        "/system/bin/dex2oat",
    };
#else
    const char *candidates[] = {
        "/apex/com.android.art/bin/dex2oat32",
        "/apex/com.android.runtime/bin/dex2oat32",
        "/system/bin/dex2oat32",
        "/apex/com.android.art/bin/dex2oat",
        "/system/bin/dex2oat",
    };
#endif
    for (size_t i = 0; i < sizeof(candidates) / sizeof(candidates[0]); ++i) {
        if (access(candidates[i], X_OK) == 0) {
            return candidates[i];
        }
    }
    return "/apex/com.android.art/bin/dex2oat";
}

int main(int argc, char **argv, char **envp) {
    const char *real_bin = find_real_dex2oat();
    bool disable_inline = should_disable_inline();

    char **new_argv = static_cast<char **>(malloc(sizeof(char *) * (static_cast<size_t>(argc) + 4)));
    if (!new_argv) {
        execve(real_bin, argv, envp);
        return 127;
    }

    int out_idx = 0;
    new_argv[out_idx++] = const_cast<char *>(real_bin);
    bool has_inline_flag = false;

    for (int i = 1; i < argc; ++i) {
        if (disable_inline && strncmp(argv[i], "--inline-max-code-units=", 24) == 0) {
            new_argv[out_idx++] = const_cast<char *>("--inline-max-code-units=0");
            has_inline_flag = true;
            continue;
        }
        new_argv[out_idx++] = argv[i];
    }

    if (disable_inline && !has_inline_flag) {
        new_argv[out_idx++] = const_cast<char *>("--inline-max-code-units=0");
    }
    new_argv[out_idx] = nullptr;

    execve(real_bin, new_argv, envp);
    free(new_argv);
    return 127;
}
