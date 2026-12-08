#include "uds_client.h"

#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

static int write_all(int fd, const uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = send(fd, buf + off, len - off, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        off += static_cast<size_t>(n);
    }
    return 0;
}

static int read_all(int fd, uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = read(fd, buf + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        off += static_cast<size_t>(n);
    }
    return 0;
}

int lspn_uds_connect(const char *socket_path) {
    if (!socket_path) return -1;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t plen = strlen(socket_path);
    if (plen >= sizeof(addr.sun_path)) {
        close(fd);
        return -1;
    }
    memcpy(addr.sun_path, socket_path, plen);

    if (connect(fd, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

int lspn_send_frame(int sock_fd,
                    uint16_t opcode,
                    const void *payload,
                    uint32_t payload_len,
                    const int *fds,
                    uint32_t fd_count) {
    if (fd_count > LSPN_MAX_FDS || payload_len > LSPN_MAX_PAYLOAD) {
        return -1;
    }
    LspnFrameHeader hdr;
    hdr.magic = LSPN_FRAME_MAGIC;
    hdr.version = LSPN_PROTOCOL_VERSION;
    hdr.opcode = opcode;
    hdr.payload_len = payload_len;
    hdr.fd_count = fd_count;

    struct iovec iov;
    iov.iov_base = &hdr;
    iov.iov_len = sizeof(hdr);

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    alignas(struct cmsghdr) uint8_t cmsg_buf[CMSG_SPACE(sizeof(int) * LSPN_MAX_FDS)];
    if (fd_count > 0 && fds != nullptr) {
        size_t fds_bytes = sizeof(int) * fd_count;
        memset(cmsg_buf, 0, CMSG_SPACE(fds_bytes));
        msg.msg_control = cmsg_buf;
        msg.msg_controllen = CMSG_SPACE(fds_bytes);

        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(fds_bytes);
        memcpy(CMSG_DATA(cmsg), fds, fds_bytes);
    }

    for (;;) {
        ssize_t n = sendmsg(sock_fd, &msg, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (static_cast<size_t>(n) != sizeof(hdr)) return -1;
        break;
    }

    if (payload_len > 0 && payload != nullptr) {
        return write_all(sock_fd, static_cast<const uint8_t *>(payload), payload_len);
    }
    return 0;
}

int lspn_recv_frame(int sock_fd,
                    LspnFrameHeader *out_hdr,
                    uint8_t **out_payload,
                    int *out_fds,
                    uint32_t max_fds,
                    uint32_t *out_fd_count) {
    if (!out_hdr || !out_payload) return -1;
    *out_payload = nullptr;
    if (out_fd_count) *out_fd_count = 0;

    struct iovec iov;
    iov.iov_base = out_hdr;
    iov.iov_len = sizeof(*out_hdr);

    alignas(struct cmsghdr) uint8_t cmsg_buf[CMSG_SPACE(sizeof(int) * LSPN_MAX_FDS)];
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_buf;
    msg.msg_controllen = sizeof(cmsg_buf);

    ssize_t n = -1;
    for (;;) {
        n = recvmsg(sock_fd, &msg, MSG_CMSG_CLOEXEC);
        if (n < 0 && errno == EINTR) continue;
        break;
    }
    if (n <= 0) return -1;

    // Extract any attached SCM_RIGHTS FDs from the first message
    uint32_t received_fds = 0;
    for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg); cmsg != nullptr;
         cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
            size_t data_len = cmsg->cmsg_len - CMSG_LEN(0);
            uint32_t count = static_cast<uint32_t>(data_len / sizeof(int));
            int *fd_ptr = reinterpret_cast<int *>(CMSG_DATA(cmsg));
            for (uint32_t i = 0; i < count; ++i) {
                if (out_fds && received_fds < max_fds) {
                    out_fds[received_fds++] = fd_ptr[i];
                } else {
                    close(fd_ptr[i]);
                }
            }
        }
    }
    if (out_fd_count) *out_fd_count = received_fds;

    // Complete reading header if partial
    if (static_cast<size_t>(n) < sizeof(*out_hdr)) {
        if (read_all(sock_fd,
                     reinterpret_cast<uint8_t *>(out_hdr) + n,
                     sizeof(*out_hdr) - static_cast<size_t>(n)) != 0) {
            lspn_close_fds(out_fds, received_fds);
            if (out_fd_count) *out_fd_count = 0;
            return -1;
        }
    }

    if (out_hdr->magic != LSPN_FRAME_MAGIC ||
        out_hdr->version != LSPN_PROTOCOL_VERSION ||
        out_hdr->payload_len > LSPN_MAX_PAYLOAD) {
        lspn_close_fds(out_fds, received_fds);
        if (out_fd_count) *out_fd_count = 0;
        return -1;
    }

    if (out_hdr->payload_len > 0) {
        uint8_t *buf = static_cast<uint8_t *>(malloc(out_hdr->payload_len));
        if (!buf) {
            lspn_close_fds(out_fds, received_fds);
            if (out_fd_count) *out_fd_count = 0;
            return -1;
        }
        if (read_all(sock_fd, buf, out_hdr->payload_len) != 0) {
            free(buf);
            lspn_close_fds(out_fds, received_fds);
            if (out_fd_count) *out_fd_count = 0;
            return -1;
        }
        *out_payload = buf;
    }
    return 0;
}

void lspn_close_fds(int *fds, uint32_t count) {
    if (!fds) return;
    for (uint32_t i = 0; i < count; ++i) {
        if (fds[i] >= 0) {
            close(fds[i]);
            fds[i] = -1;
        }
    }
}
