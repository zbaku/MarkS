// Shared OS, Unix domain socket, SCM_RIGHTS, SO_PEERCRED, and audit utilities.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "rootd_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

int rootd_mkdir_p(const char *path, mode_t mode) {
    char tmp[PATH_MAX];
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(tmp)) return -1;
    memcpy(tmp, path, len + 1);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            if (mkdir(tmp, mode) < 0 && errno != EEXIST) return -1;
            *p = '/';
        }
    }
    if (mkdir(tmp, mode) < 0 && errno != EEXIST) return -1;
    return 0;
}

void rootd_write_str_file(const char *path, const char *val) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd >= 0) {
        marks_write_all(fd, val, strlen(val));
        close(fd);
    }
}

void rootd_apply_android_groups(void) {
    static const gid_t gids[] = {0, 1007, 1015, 1023, 1028, 3001, 3002, 3003, 3004, 9997};
    setgid(0);
    setgroups(sizeof(gids) / sizeof(gids[0]), gids);
    setuid(0);
}

void rootd_set_clean_env(void) {
    clearenv();
    setenv("HOME", "/root", 1);
    setenv("USER", "root", 1);
    setenv("LOGNAME", "root", 1);
    setenv("SHELL", "/bin/bash", 1);
    setenv("TERM", "xterm-256color", 1);
    setenv("COLORTERM", "truecolor", 1);
    setenv("COLORFGBG", "15;0", 1);
    setenv("LANG", "C.UTF-8", 1);
    setenv("LC_ALL", "C.UTF-8", 1);
    setenv("PATH", "/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", 1);
    setenv("TMPDIR", "/tmp", 1);
    setenv("XDG_RUNTIME_DIR", "/run/user/0", 1);
    setenv("TMUX_TMPDIR", "/run/tmux", 1);
    setenv("CARGO_TARGET_DIR", "/root/.cache/cargo-target", 1);
    setenv("MOZ_FAKE_NO_SANDBOX", "1", 1);
    setenv("ELECTRON_DISABLE_SANDBOX", "1", 1);
    setenv("NODE_PATH", "/usr/local/lib/node_modules", 1);
}

int rootd_send_fd(int sock, int fd_to_send) {
    char dummy = 'F';
    struct iovec iov = { .iov_base = &dummy, .iov_len = 1 };
    char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof(cbuf));
    struct msghdr msg = {0};
    msg.msg_iov = &iov; msg.msg_iovlen = 1;
    msg.msg_control = cbuf; msg.msg_controllen = sizeof(cbuf);
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    cm->cmsg_level = SOL_SOCKET; cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &fd_to_send, sizeof(int));
    return sendmsg(sock, &msg, 0) < 0 ? -1 : 0;
}

void rootd_set_socket_timeouts(int fd, int rcv_ms, int snd_ms) {
    if (fd < 0) return;
    if (rcv_ms >= 0) {
        struct timeval tv = {
            .tv_sec = rcv_ms / 1000,
            .tv_usec = (suseconds_t)(rcv_ms % 1000) * 1000,
        };
        (void)setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    }
    if (snd_ms >= 0) {
        struct timeval tv = {
            .tv_sec = snd_ms / 1000,
            .tv_usec = (suseconds_t)(snd_ms % 1000) * 1000,
        };
        (void)setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    }
}

int rootd_recv_fd(int sock) {
    if (sock < 0) return -1;
    for (;;) {
        struct pollfd pfd = { .fd = sock, .events = POLLIN, .revents = 0 };
        int prc = poll(&pfd, 1, 2000);
        if (prc < 0 && errno == EINTR) continue;
        if (prc <= 0) return -1;
        break;
    }

    char dummy = 0;
    struct iovec iov = { .iov_base = &dummy, .iov_len = 1 };
    char cbuf[CMSG_SPACE(sizeof(int) * 4)];
    memset(cbuf, 0, sizeof(cbuf));
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);

    ssize_t n;
    do {
        n = recvmsg(sock, &msg, MSG_CMSG_CLOEXEC);
    } while (n < 0 && errno == EINTR);
    if (n <= 0) return -1;

    int received[16];
    int rec_count = 0;
    bool bad_cmsg = (msg.msg_flags & MSG_CTRUNC) != 0;
    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm != NULL; cm = CMSG_NXTHDR(&msg, cm)) {
        if (cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS) {
            bad_cmsg = true;
            continue;
        }
        if ((size_t)cm->cmsg_len < CMSG_LEN(sizeof(int)) ||
            (((size_t)cm->cmsg_len - CMSG_LEN(0)) % sizeof(int)) != 0) {
            bad_cmsg = true;
            continue;
        }
        size_t count = ((size_t)cm->cmsg_len - CMSG_LEN(0)) / sizeof(int);
        const unsigned char *data = CMSG_DATA(cm);
        for (size_t i = 0; i < count; i++) {
            int fd = -1;
            memcpy(&fd, data + i * sizeof(int), sizeof(int));
            if (fd >= 0) {
                if (rec_count < (int)(sizeof(received) / sizeof(received[0]))) {
                    received[rec_count++] = fd;
                } else {
                    close(fd);
                    bad_cmsg = true;
                }
            }
        }
    }
    if (bad_cmsg || rec_count != 1) {
        for (int i = 0; i < rec_count; i++) close(received[i]);
        return -1;
    }
    return received[0];
}

int rootd_create_unix_listener(const char *path, uid_t owner_uid, gid_t owner_gid, mode_t mode) {
    unlink(path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(addr.sun_path)) { close(fd); errno = ENAMETOOLONG; return -1; }
    strcpy(addr.sun_path, path);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) { close(fd); return -1; }
    if (owner_uid != (uid_t)-1) (void)chown(path, owner_uid, owner_gid);
    chmod(path, mode);
    if (listen(fd, 32) < 0) { close(fd); return -1; }
    return fd;
}

int rootd_connect_unix(const char *path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(addr.sun_path)) { close(fd); return -1; }
    strcpy(addr.sun_path, path);

    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        if (errno != EINPROGRESS) { close(fd); return -1; }
        struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
        int prc = poll(&pfd, 1, 500);
        if (prc <= 0) { close(fd); return -1; }
        int err = 0;
        socklen_t elen = sizeof(err);
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &elen) < 0 || err != 0) {
            close(fd);
            return -1;
        }
    }
    if (fl >= 0) fcntl(fd, F_SETFL, fl);
    struct timeval tv = { .tv_sec = 1, .tv_usec = 500000 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    return fd;
}

bool rootd_verify_app_peer(int fd) {
    struct ucred cred;
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) < 0) return false;
    return cred.uid == 0 || (g_app_uid != (uid_t)-1 && cred.uid == g_app_uid);
}

bool rootd_verify_container_peer(int fd, pid_t *out_pid) {
    struct ucred cred;
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) < 0) return false;
    if (out_pid) *out_pid = cred.pid;
    if (cred.uid != 0 || cred.pid <= 1 || g_mnt_ns_fd < 0) return false;
    struct stat ns_container, ns_peer;
    char pns[64];
    snprintf(pns, sizeof(pns), "/proc/%d/ns/mnt", (int)cred.pid);
    if (fstat(g_mnt_ns_fd, &ns_container) != 0 || stat(pns, &ns_peer) != 0) return false;
    return ns_container.st_dev == ns_peer.st_dev && ns_container.st_ino == ns_peer.st_ino;
}

static long long util_mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000L);
}

int rootd_read_line_fd_timeout(int fd, char *buf, size_t cap, int total_timeout_ms) {
    if (!buf || cap < 2) return -1;
    size_t off = 0;
    long long deadline = (total_timeout_ms >= 0) ? (util_mono_ms() + total_timeout_ms) : -1;
    bool use_peek = true;

    while (off + 1 < cap) {
        int wait_ms = -1;
        if (deadline >= 0) {
            long long rem = deadline - util_mono_ms();
            if (rem <= 0) {
                buf[off] = '\0';
                return -1;
            }
            wait_ms = (rem > 60000LL) ? 60000 : (int)rem;
        }
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int prc = poll(&pfd, 1, wait_ms);
        if (prc < 0 && errno == EINTR) continue;
        if (prc <= 0) {
            buf[off] = '\0';
            return -1;
        }

        if (use_peek) {
            char peek[256];
            size_t avail = (cap - 1u) - off;
            size_t chunk = (avail < sizeof(peek)) ? avail : sizeof(peek);
            ssize_t pn = recv(fd, peek, chunk, MSG_PEEK);
            if (pn < 0) {
                if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
                if (errno == ENOTSOCK || errno == EOPNOTSUPP) {
                    use_peek = false;
                } else {
                    buf[off] = '\0';
                    return -1;
                }
            } else if (pn == 0) {
                break;
            } else {
                const void *nl = memchr(peek, '\n', (size_t)pn);
                size_t to_consume = nl ? (size_t)(((const char *)nl - peek) + 1) : (size_t)pn;
                ssize_t rn;
                do {
                    rn = read(fd, buf + off, to_consume);
                } while (rn < 0 && errno == EINTR);
                if (rn < 0) {
                    buf[off] = '\0';
                    return -1;
                }
                if (rn == 0) break;
                if (nl && (size_t)rn == to_consume) {
                    size_t line_end = off + (size_t)rn - 1u;
                    if (line_end > 0 && buf[line_end - 1u] == '\r') line_end--;
                    buf[line_end] = '\0';
                    return (int)line_end;
                }
                for (ssize_t i = 0; i < rn; i++) {
                    if (buf[off + (size_t)i] == '\n') {
                        size_t line_end = off + (size_t)i;
                        if (line_end > 0 && buf[line_end - 1u] == '\r') line_end--;
                        buf[line_end] = '\0';
                        return (int)line_end;
                    }
                }
                off += (size_t)rn;
                continue;
            }
        }

        char c = 0;
        ssize_t n = read(fd, &c, 1);
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
            buf[off] = '\0';
            return -1;
        }
        if (n == 0) break;
        if (c == '\n') {
            if (off > 0 && buf[off - 1] == '\r') off--;
            buf[off] = '\0';
            return (int)off;
        }
        buf[off++] = c;
    }

    if (off + 1 >= cap) {
        buf[off] = '\0';
        return -1;
    }
    buf[off] = '\0';
    return (off > 0) ? (int)off : -1;
}

int rootd_read_line_fd(int fd, char *buf, size_t cap) {
    return rootd_read_line_fd_timeout(fd, buf, cap, 2000);
}

void rootd_audit_write(const char *event, pid_t peer_pid, const char *detail) {
    if (!g_audit_log[0]) return;
    struct stat st;
    if (stat(g_audit_log, &st) == 0 && (size_t)st.st_size >= ROOTD_AUDIT_MAX_SIZE) {
        char oldp[PATH_MAX];
        snprintf(oldp, sizeof(oldp), "%s.1", g_audit_log);
        rename(g_audit_log, oldp);
    }
    int fd = open(g_audit_log, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) return;
    time_t now = time(NULL);
    struct tm tm_utc;
    gmtime_r(&now, &tm_utc);
    char ts[32];
    strftime(ts, sizeof(ts), "%Y-%m-%dT%H:%M:%SZ", &tm_utc);
    char line[512];
    int n = snprintf(line, sizeof(line), "%s %s pid=%d %s\n",
                     ts, event ? event : "EVT", (int)peer_pid, detail ? detail : "");
    if (n > 0) marks_write_all(fd, line, (size_t)(n < (int)sizeof(line) ? n : (int)sizeof(line) - 1));
    close(fd);
}
