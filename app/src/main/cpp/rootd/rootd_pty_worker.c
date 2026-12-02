// Detached per-session PTY worker (marks-pty). Survives marks-rootd restarts.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "rootd_internal.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

typedef struct {
    int id;
    char uuid[40];
    char title[128];
    char sock_path[PATH_MAX];
    char meta_path[PATH_MAX];
    pid_t shell_pid;
    int pty_master;
    int client_fd;
    uint16_t cols;
    uint16_t rows;
    uint16_t wpx;
    uint16_t hpx;
    bool alive;
    int exit_code;
    int exit_sig;
    uint8_t *ring;
    size_t ring_start;
    size_t ring_len;
    uint64_t byte_seq;
    uint64_t client_sent_seq;
    bool m_alt, m_1000, m_1002, m_1003, m_1006, m_bpaste;
} pty_worker_t;

static volatile sig_atomic_t g_w_sigchld = 0;
static volatile sig_atomic_t g_w_stop = 0;

static void on_w_sigchld(int sig) { (void)sig; g_w_sigchld = 1; }
static void on_w_stop(int sig) { (void)sig; g_w_stop = 1; }

static void apply_dec_mode(pty_worker_t *w, unsigned mode, bool on) {
    if (mode == 1049 || mode == 1047 || mode == 47) w->m_alt = on;
    else if (mode == 1000) w->m_1000 = on;
    else if (mode == 1002) w->m_1002 = on;
    else if (mode == 1003) w->m_1003 = on;
    else if (mode == 1006) w->m_1006 = on;
    else if (mode == 2004) w->m_bpaste = on;
}

static void track_modes(pty_worker_t *w, const uint8_t *data, size_t len) {
    for (size_t i = 0; i + 1 < len; i++) {
        if (data[i] == 0x1b && data[i + 1] == 'c') {
            w->m_alt = w->m_1000 = w->m_1002 = w->m_1003 = w->m_1006 = w->m_bpaste = false;
            i += 1;
            continue;
        }
        if (i + 4 >= len || data[i] != 0x1b || data[i + 1] != '[' || data[i + 2] != '?') continue;
        size_t j = i + 3;
        unsigned modes[16];
        size_t count = 0;
        bool valid = true;
        while (j < len) {
            if (data[j] < '0' || data[j] > '9') { valid = false; break; }
            unsigned mode = 0;
            while (j < len && data[j] >= '0' && data[j] <= '9') {
                if (mode <= 100000u) mode = mode * 10u + (unsigned)(data[j] - '0');
                j++;
            }
            if (count < 16) modes[count++] = mode;
            if (j < len && data[j] == ';') { j++; continue; }
            break;
        }
        if (!valid || count == 0 || j >= len || (data[j] != 'h' && data[j] != 'l')) continue;
        bool on = (data[j] == 'h');
        for (size_t k = 0; k < count; k++) apply_dec_mode(w, modes[k], on);
        i = j;
    }
}

static void ring_append(pty_worker_t *w, const uint8_t *data, size_t len) {
    if (!w->ring || len == 0) return;
    track_modes(w, data, len);
    w->byte_seq += (uint64_t)len;
    if (len >= PTY_RING_BUF_SIZE) {
        memcpy(w->ring, data + (len - PTY_RING_BUF_SIZE), PTY_RING_BUF_SIZE);
        w->ring_start = 0; w->ring_len = PTY_RING_BUF_SIZE;
        return;
    }
    for (size_t off = 0; off < len; ) {
        size_t wp = (w->ring_start + w->ring_len) % PTY_RING_BUF_SIZE;
        size_t chunk = PTY_RING_BUF_SIZE - wp;
        if (chunk > len - off) chunk = len - off;
        memcpy(w->ring + wp, data + off, chunk);
        if (w->ring_len + chunk > PTY_RING_BUF_SIZE) {
            w->ring_start = (w->ring_start + w->ring_len + chunk - PTY_RING_BUF_SIZE) % PTY_RING_BUF_SIZE;
            w->ring_len = PTY_RING_BUF_SIZE;
        } else {
            w->ring_len += chunk;
        }
        off += chunk;
    }
}

static int send_modes_prefix(int fd, const pty_worker_t *w) {
    char m[128];
    int n = 0;
    if (w->m_alt)    n += snprintf(m + n, sizeof(m) - (size_t)n, "\x1b[?1049h");
    if (w->m_1000)   n += snprintf(m + n, sizeof(m) - (size_t)n, "\x1b[?1000h");
    if (w->m_1002)   n += snprintf(m + n, sizeof(m) - (size_t)n, "\x1b[?1002h");
    if (w->m_1003)   n += snprintf(m + n, sizeof(m) - (size_t)n, "\x1b[?1003h");
    if (w->m_1006)   n += snprintf(m + n, sizeof(m) - (size_t)n, "\x1b[?1006h");
    if (w->m_bpaste) n += snprintf(m + n, sizeof(m) - (size_t)n, "\x1b[?2004h");
    if (n > 0 && marks_write_all(fd, m, (size_t)n) < 0) return -1;
    return 0;
}

static void flush_client_out(pty_worker_t *w) {
    if (w->client_fd < 0 || w->client_sent_seq >= w->byte_seq) return;
    uint64_t oldest_seq = w->byte_seq - (uint64_t)w->ring_len;
    if (!w->ring || w->client_sent_seq < oldest_seq) {
        close(w->client_fd);
        w->client_fd = -1;
        return;
    }
    while (w->client_fd >= 0 && w->client_sent_seq < w->byte_seq) {
        uint64_t pending = w->byte_seq - w->client_sent_seq;
        size_t skip = w->ring_len - (size_t)pending;
        size_t pos = (w->ring_start + skip) % PTY_RING_BUF_SIZE;
        size_t chunk = PTY_RING_BUF_SIZE - pos;
        if (chunk > (size_t)pending) chunk = (size_t)pending;
        ssize_t n = write(w->client_fd, w->ring + pos, chunk);
        if (n > 0) {
            w->client_sent_seq += (uint64_t)n;
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return;
        close(w->client_fd);
        w->client_fd = -1;
        return;
    }
}

static void reap_shell_bounded(pty_worker_t *w) {
    if (w->shell_pid <= 1) return;
    for (int i = 0; i < 20; i++) {
        int st = 0;
        pid_t r = waitpid(w->shell_pid, &st, WNOHANG);
        if (r == w->shell_pid || (r < 0 && errno == ECHILD)) {
            w->shell_pid = -1;
            w->alive = false;
            return;
        }
        usleep(5000);
    }
}

static void save_meta_json(const pty_worker_t *w) {
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s.tmp", w->meta_path);
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return;
    char buf[512];
    int n = snprintf(buf, sizeof(buf),
        "{\"id\":%d,\"uuid\":\"%s\",\"workerPid\":%d,\"shellPid\":%d,"
        "\"cols\":%u,\"rows\":%u,\"alive\":%s,\"exitCode\":%d,\"exitSig\":%d,"
        "\"byteSeq\":%llu,\"title\":\"%s\"}\n",
        w->id, w->uuid, (int)getpid(), (int)w->shell_pid, w->cols, w->rows,
        w->alive ? "true" : "false", w->exit_code, w->exit_sig,
        (unsigned long long)w->byte_seq, w->title);
    if (n > 0) marks_write_all(fd, buf, (size_t)n);
    close(fd);
    rename(tmp, w->meta_path);
}

static void read_fg_info(const pty_worker_t *w, char *out, size_t cap) {
    pid_t fg = (w->pty_master >= 0) ? tcgetpgrp(w->pty_master) : -1;
    if (fg <= 1) fg = w->shell_pid;

    char cwd[PATH_MAX] = "/root";
    char linkp[64], raw[PATH_MAX];
    snprintf(linkp, sizeof(linkp), "/proc/%d/cwd", (int)fg);
    ssize_t rl = readlink(linkp, raw, sizeof(raw) - 1);
    if (rl > 0) {
        raw[rl] = '\0';
        size_t rlen = strlen(g_rootfs);
        if (strncmp(raw, g_rootfs, rlen) == 0 && (raw[rlen] == '/' || raw[rlen] == '\0')) {
            snprintf(cwd, sizeof(cwd), "%s", raw[rlen] ? raw + rlen : "/");
        } else {
            snprintf(cwd, sizeof(cwd), "%s", raw);
        }
    }

    char cmd[256] = "bash";
    snprintf(linkp, sizeof(linkp), "/proc/%d/cmdline", (int)fg);
    int fd = open(linkp, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        char cbuf[256];
        ssize_t n = read(fd, cbuf, sizeof(cbuf) - 1);
        close(fd);
        if (n > 0) {
            for (ssize_t i = 0; i < n; i++) {
                if (cbuf[i] == '\0') cbuf[i] = ' ';
                else if (cbuf[i] == '\t' || cbuf[i] == '\n' || cbuf[i] == '\r') cbuf[i] = ' ';
            }
            while (n > 0 && cbuf[n - 1] == ' ') n--;
            cbuf[n] = '\0';
            if (cbuf[0]) snprintf(cmd, sizeof(cmd), "%s", cbuf);
        }
    }
    snprintf(out, cap, "OK %s\t%s\n", cwd, cmd);
}

static int spawn_shell(pty_worker_t *w) {
    int sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) < 0) return -1;
    pid_t pid = fork();
    if (pid < 0) { close(sv[0]); close(sv[1]); return -1; }
    if (pid == 0) {
        close(sv[0]);
        if (setns(g_mnt_ns_fd, CLONE_NEWNS) < 0 || chroot(g_rootfs) < 0 || chdir("/") < 0) _exit(120);
        setsid();
        int master = open("/dev/pts/ptmx", O_RDWR | O_NOCTTY);
        char pts_name[64];
        if (master < 0 || grantpt(master) < 0 || unlockpt(master) < 0 ||
            ptsname_r(master, pts_name, sizeof(pts_name)) != 0) _exit(123);
        struct winsize ws = { .ws_row = w->rows, .ws_col = w->cols };
        ioctl(master, TIOCSWINSZ, &ws);
        if (rootd_send_fd(sv[1], master) < 0) _exit(125);
        close(sv[1]);
        int slave = open(pts_name, O_RDWR);
        if (slave < 0) _exit(126);
        ioctl(slave, TIOCSCTTY, 0);
        close(master);
        dup2(slave, STDIN_FILENO); dup2(slave, STDOUT_FILENO); dup2(slave, STDERR_FILENO);
        if (slave > 2) close(slave);
        rootd_apply_android_groups();
        rootd_set_clean_env();
        if (w->uuid[0]) setenv("MARKS_SESSION_UUID", w->uuid, 1);
        if (w->id > 0) {
            char sid_buf[24];
            snprintf(sid_buf, sizeof(sid_buf), "%d", w->id);
            setenv("MARKS_SESSION_ID", sid_buf, 1);
        }
        if (chdir("/root") < 0) (void)chdir("/");
        if (access("/bin/bash", X_OK) == 0) execl("/bin/bash", "bash", "-l", (char *)NULL);
        execl("/bin/sh", "sh", "-l", (char *)NULL);
        _exit(127);
    }
    close(sv[1]);
    int mfd = rootd_recv_fd(sv[0]);
    close(sv[0]);
    if (mfd < 0) { kill(pid, SIGKILL); waitpid(pid, NULL, 0); return -1; }
    fcntl(mfd, F_SETFL, fcntl(mfd, F_GETFL, 0) | O_NONBLOCK);
    fcntl(mfd, F_SETFD, FD_CLOEXEC);
    w->shell_pid = pid; w->pty_master = mfd; w->alive = true;
    return 0;
}

static bool handle_ctrl_conn(pty_worker_t *w, int cfd) {
    char line[512];
    if (rootd_read_line_fd(cfd, line, sizeof(line)) < 0) { close(cfd); return false; }

    if (strcmp(line, "STATUS") == 0) {
        char resp[512];
        int n = snprintf(resp, sizeof(resp), "STATUS %d %s %d %d %u %u %d %d %d %llu %s\n",
            w->id, w->uuid, (int)getpid(), (int)w->shell_pid, w->cols, w->rows,
            w->alive ? 1 : 0, w->exit_code, w->exit_sig, (unsigned long long)w->byte_seq, w->title);
        marks_write_all(cfd, resp, (size_t)n);
        close(cfd);
        return false;
    }
    if (strcmp(line, "FGINFO") == 0) {
        char resp[PATH_MAX + 300];
        read_fg_info(w, resp, sizeof(resp));
        marks_write_all(cfd, resp, strlen(resp));
        close(cfd);
        return false;
    }
    if (strncmp(line, "RESIZE ", 7) == 0) {
        unsigned cols = 0, rows = 0, wpx = 0, hpx = 0;
        if (sscanf(line + 7, "%u %u %u %u", &cols, &rows, &wpx, &hpx) >= 2 &&
            w->alive && w->pty_master >= 0 && cols > 0 && rows > 0) {
            w->cols = (uint16_t)cols;
            w->rows = (uint16_t)rows;
            if (wpx > 0) w->wpx = (uint16_t)wpx;
            if (hpx > 0) w->hpx = (uint16_t)hpx;
            struct winsize ws = { .ws_row = w->rows, .ws_col = w->cols,
                                  .ws_xpixel = w->wpx, .ws_ypixel = w->hpx };
            ioctl(w->pty_master, TIOCSWINSZ, &ws);
            marks_write_all(cfd, "OK\n", 3);
        } else {
            marks_write_all(cfd, "ERR\n", 4);
        }
        close(cfd);
        return false;
    }
    if (strncmp(line, "PASSFD ", 7) == 0) {
        unsigned cols = 0, rows = 0;
        unsigned long long from_seq = 0;
        int parsed = sscanf(line + 7, "%u %u %llu", &cols, &rows, &from_seq);
        int app_fd = rootd_recv_fd(cfd);
        marks_write_all(cfd, (app_fd >= 0) ? "OK\n" : "ERR\n", (app_fd >= 0) ? 3 : 4);
        close(cfd);
        if (app_fd < 0) return false;
        if (w->alive && w->pty_master >= 0 && cols > 0 && rows > 0) {
            w->cols = (uint16_t)cols;
            w->rows = (uint16_t)rows;
            struct winsize ws = { .ws_row = w->rows, .ws_col = w->cols,
                                  .ws_xpixel = w->wpx, .ws_ypixel = w->hpx };
            ioctl(w->pty_master, TIOCSWINSZ, &ws);
        }
        if (w->client_fd >= 0) { close(w->client_fd); w->client_fd = -1; }

        rootd_set_socket_timeouts(app_fd, 0, 0);
        int buf_sz = 512 * 1024;
        setsockopt(app_fd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));
        setsockopt(app_fd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
        int fl = fcntl(app_fd, F_GETFL, 0);
        if (fl >= 0) fcntl(app_fd, F_SETFL, fl | O_NONBLOCK);

        bool delta_ok = (parsed >= 3 && from_seq <= w->byte_seq &&
                         (w->byte_seq - from_seq) <= (uint64_t)w->ring_len);
        size_t replay = delta_ok ? (size_t)(w->byte_seq - from_seq) : w->ring_len;
        int truncated = (parsed >= 3 && !delta_ok) ? 1 : 0;
        char hdr[96];
        int hn = snprintf(hdr, sizeof(hdr), "OK %zu %llu %d\n",
                          replay, (unsigned long long)w->byte_seq, truncated);
        if (marks_write_all(app_fd, hdr, (size_t)hn) < 0 ||
            (!delta_ok && send_modes_prefix(app_fd, w) < 0)) {
            close(app_fd);
            return false;
        }
        w->client_fd = app_fd;
        w->client_sent_seq = w->byte_seq - (uint64_t)replay;
        flush_client_out(w);
        if (w->alive && w->pty_master >= 0 && !delta_ok && w->byte_seq > (uint64_t)w->ring_len) {
            pid_t fg = tcgetpgrp(w->pty_master);
            if (fg > 1) kill(-fg, SIGWINCH);
        }
        if (!w->alive && w->client_fd >= 0 && w->client_sent_seq >= w->byte_seq) {
            close(w->client_fd);
            w->client_fd = -1;
        }
        return false;
    }
    if (strcmp(line, "KILL") == 0) {
        if (w->shell_pid > 1 || w->uuid[0]) {
            rootd_kill_session_tree(w->alive ? w->shell_pid : -1, w->uuid);
            if (w->alive) reap_shell_bounded(w);
        }
        marks_write_all(cfd, "OK\n", 3);
        close(cfd);
        return true;
    }
    marks_write_all(cfd, "ERR\n", 4);
    close(cfd);
    return false;
}

void rootd_pty_worker_main(int id, const char *uuid, uint16_t cols, uint16_t rows,
                           const char *title, int ready_pipe_w) {
    setsid();
    prctl(PR_SET_NAME, "marks-pty");
    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa_c = {0}, sa_t = {0};
    sa_c.sa_handler = on_w_sigchld; sa_c.sa_flags = SA_RESTART;
    sigaction(SIGCHLD, &sa_c, NULL);
    sa_t.sa_handler = on_w_stop;
    sigaction(SIGTERM, &sa_t, NULL);

    pty_worker_t w;
    memset(&w, 0, sizeof(w));
    w.id = id;
    snprintf(w.uuid, sizeof(w.uuid), "%s", uuid);
    snprintf(w.title, sizeof(w.title), "%s", (title && *title) ? title : "bash");
    snprintf(w.sock_path, sizeof(w.sock_path), "%s/sess-%s.sock", g_sessions_dir, w.uuid);
    snprintf(w.meta_path, sizeof(w.meta_path), "%s/sess-%s.json", g_sessions_dir, w.uuid);
    w.cols = cols ? cols : 80;
    w.rows = rows ? rows : 24;
    w.pty_master = -1;
    w.client_fd = -1;
    w.ring = calloc(1, PTY_RING_BUF_SIZE);

    int lfd = rootd_create_unix_listener(w.sock_path, 0, 0, 0600);
    if (!w.ring || lfd < 0 || spawn_shell(&w) < 0) {
        uint8_t fail = 0;
        ssize_t u = write(ready_pipe_w, &fail, 1); (void)u;
        close(ready_pipe_w);
        unlink(w.sock_path);
        _exit(1);
    }

    save_meta_json(&w);
    uint8_t ok = 1;
    ssize_t u = write(ready_pipe_w, &ok, 1); (void)u;
    close(ready_pipe_w);

    while (!g_w_stop) {
        if (g_w_sigchld) {
            g_w_sigchld = 0;
            int st = 0;
            if (waitpid(w.shell_pid, &st, WNOHANG) == w.shell_pid) {
                w.alive = false;
                if (WIFEXITED(st)) { w.exit_code = WEXITSTATUS(st); w.exit_sig = 0; }
                else if (WIFSIGNALED(st)) { w.exit_sig = WTERMSIG(st); w.exit_code = 128 + w.exit_sig; }
                save_meta_json(&w);
            }
        }
        short client_events = POLLIN;
        if (w.client_fd >= 0 && w.client_sent_seq < w.byte_seq) client_events |= POLLOUT;
        struct pollfd pfds[3] = {
            { .fd = lfd, .events = POLLIN, .revents = 0 },
            { .fd = w.pty_master, .events = POLLIN, .revents = 0 },
            { .fd = w.client_fd, .events = client_events, .revents = 0 }
        };
        int prc = poll(pfds, 3, 500);
        if (prc <= 0) continue;

        if (pfds[0].revents & POLLIN) {
            int cfd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
            if (cfd >= 0) {
                rootd_set_socket_timeouts(cfd, 2000, 2000);
                if (handle_ctrl_conn(&w, cfd)) break;
            }
        }
        if (w.pty_master >= 0 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            uint8_t buf[16384];
            ssize_t n = read(w.pty_master, buf, sizeof(buf));
            if (n > 0) {
                ring_append(&w, buf, (size_t)n);
                flush_client_out(&w);
            } else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                close(w.pty_master); w.pty_master = -1;
                flush_client_out(&w);
                if (w.client_fd >= 0 && w.client_sent_seq >= w.byte_seq) {
                    close(w.client_fd); w.client_fd = -1;
                }
            }
        }
        if (w.client_fd >= 0 && (pfds[2].revents & POLLOUT)) {
            flush_client_out(&w);
        }
        if (w.client_fd >= 0 && (pfds[2].revents & (POLLIN | POLLHUP | POLLERR))) {
            uint8_t buf[16384];
            ssize_t n = read(w.client_fd, buf, sizeof(buf));
            if (n > 0 && w.pty_master >= 0) marks_write_all(w.pty_master, buf, (size_t)n);
            else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                close(w.client_fd); w.client_fd = -1;
            }
        }
        if (w.pty_master < 0 && w.client_fd >= 0 && w.client_sent_seq >= w.byte_seq) {
            close(w.client_fd); w.client_fd = -1;
        }
    }

    if (w.shell_pid > 1 || w.uuid[0]) {
        rootd_kill_session_tree(w.alive ? w.shell_pid : -1, w.uuid);
        if (w.alive) reap_shell_bounded(&w);
    }
    if (w.pty_master >= 0) close(w.pty_master);
    if (w.client_fd >= 0) close(w.client_fd);
    close(lfd);
    unlink(w.sock_path);
    unlink(w.meta_path);
    free(w.ring);
    _exit(0);
}
