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

int rootd_recv_fd(int sock) {
    char dummy = 0;
    struct iovec iov = { .iov_base = &dummy, .iov_len = 1 };
    char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof(cbuf));
    struct msghdr msg = {0};
    msg.msg_iov = &iov; msg.msg_iovlen = 1;
    msg.msg_control = cbuf; msg.msg_controllen = sizeof(cbuf);
    if (recvmsg(sock, &msg, 0) <= 0) return -1;
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    if (!cm || cm->cmsg_type != SCM_RIGHTS) return -1;
    int fd = -1;
    memcpy(&fd, CMSG_DATA(cm), sizeof(int));
    return fd;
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

int rootd_read_line_fd(int fd, char *buf, size_t cap) {
    size_t off = 0;
    while (off + 1 < cap) {
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int prc = poll(&pfd, 1, 2000);
        if (prc <= 0) { if (prc < 0 && errno == EINTR) continue; return -1; }
        char c = 0;
        ssize_t n = read(fd, &c, 1);
        if (n < 0) { if (errno == EINTR) continue; return -1; }
        if (n == 0) break;
        if (c == '\n') {
            buf[off] = '\0';
            if (off > 0 && buf[off - 1] == '\r') buf[off - 1] = '\0';
            return (int)off;
        }
        buf[off++] = c;
    }
    buf[off] = '\0';
    return (off > 0) ? (int)off : -1;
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
