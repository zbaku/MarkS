#ifndef MARKS_PROTO_H
#define MARKS_PROTO_H

#include <arpa/inet.h>
#include <errno.h>
#include <poll.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

#define MARKS_HOST_EXEC_SOCK_CONTAINER "/run/marks/host-exec.sock"
#define MARKS_CLIP_SOCK_CONTAINER      "/run/marks/rootd.sock"
#define MARKS_MAX_FRAME_PAYLOAD        (4 * 1024 * 1024)

enum {
    MARKS_FRAME_EXEC_PIPE = 1, // [u32 argc][cstr argv0]...
    MARKS_FRAME_EXEC_PTY  = 2, // [u16 cols][u16 rows][u32 argc][cstr argv0]...
    MARKS_FRAME_STDIN     = 3, // raw bytes (len==0 => EOF)
    MARKS_FRAME_WINCH     = 4, // [u16 cols][u16 rows]
    MARKS_FRAME_STDOUT    = 5, // raw bytes
    MARKS_FRAME_STDERR    = 6, // raw bytes
    MARKS_FRAME_EXIT      = 7  // [i32 exit_code]
};

static inline int marks_write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
                int prc = poll(&pfd, 1, 1000);
                if (prc > 0 && !(pfd.revents & (POLLERR | POLLHUP | POLLNVAL))) continue;
                if (prc < 0 && errno == EINTR) continue;
            }
            return -1;
        }
        off += (size_t)n;
    }
    return 0;
}

static inline int marks_read_all(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = read(fd, p + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return 1; // EOF
        off += (size_t)n;
    }
    return 0;
}

static inline int marks_send_frame(int fd, uint8_t type, const void *payload, uint32_t len) {
    uint8_t hdr[5];
    hdr[0] = type;
    uint32_t net_len = htonl(len);
    memcpy(hdr + 1, &net_len, 4);
    if (marks_write_all(fd, hdr, sizeof(hdr)) < 0) return -1;
    if (len > 0 && payload != NULL) {
        if (marks_write_all(fd, payload, len) < 0) return -1;
    }
    return 0;
}

static inline int marks_recv_frame_hdr(int fd, uint8_t *type_out, uint32_t *len_out) {
    uint8_t hdr[5];
    int rc = marks_read_all(fd, hdr, sizeof(hdr));
    if (rc != 0) return rc; // 1 = EOF, -1 = error
    *type_out = hdr[0];
    uint32_t net_len = 0;
    memcpy(&net_len, hdr + 1, 4);
    *len_out = ntohl(net_len);
    return 0;
}

#endif // MARKS_PROTO_H
