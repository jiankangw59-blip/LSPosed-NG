#pragma once

#include "ipc_protocol.h"
#include <stddef.h>
#include <stdint.h>

// Pure POSIX UDS + SCM_RIGHTS client (zero STL, -fno-exceptions -fno-rtti).
int lspn_uds_connect(const char *socket_path);

int lspn_send_frame(int sock_fd,
                    uint16_t opcode,
                    const void *payload,
                    uint32_t payload_len,
                    const int *fds,
                    uint32_t fd_count);

// Allocates `*out_payload` with malloc() if payload_len > 0 (caller frees).
// Writes received FDs into `out_fds` up to `max_fds`.
int lspn_recv_frame(int sock_fd,
                    LspnFrameHeader *out_hdr,
                    uint8_t **out_payload,
                    int *out_fds,
                    uint32_t max_fds,
                    uint32_t *out_fd_count);

void lspn_close_fds(int *fds, uint32_t count);
