// Host Android Root exec worker (host-exec.sock) with safety blocklist, audit log,
// CWD sync, SIGNAL forwarding, process-group cleanup, and non-blocking pipes.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "rootd_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define HOST_EXEC_PATH \
    "/system/bin:/system/xbin:/sbin:/vendor/bin:/product/bin:/system_ext/bin:/odm/bin:/apex/com.android.art/bin:/debug_ramdisk"

static bool has_protected_partition_ref(const char *s) {
    static const char *roots[] = {
        "/system", "/vendor", "/product", "/odm", "/apex", "/system_ext",
        "/dev/block", "/data/system", "/data/data", "/data/misc", "/data/app"
    };
    for (size_t i = 0; i < sizeof(roots) / sizeof(roots[0]); i++) {
        const char *p = strstr(s, roots[i]);
        while (p) {
            bool left_ok = (p == s || p[-1] == ' ' || p[-1] == '=' || p[-1] == '\'' || p[-1] == '"');
            char rc = p[strlen(roots[i])];
            bool right_ok = (rc == '\0' || rc == '/' || rc == ' ' || rc == '\'' || rc == '"' || rc == ';');
            if (left_ok && right_ok) return true;
            p = strstr(p + 1, roots[i]);
        }
    }
    return false;
}

static bool is_destructive_command(uint32_t argc, char **argv) {
    if (argc == 0 || !argv[0]) return true;
    char joined[1024];
    size_t off = 0;
    joined[0] = '\0';
    for (uint32_t i = 0; i < argc && off + 2 < sizeof(joined); i++) {
        if (i > 0) joined[off++] = ' ';
        size_t al = strlen(argv[i]);
        if (off + al >= sizeof(joined)) al = sizeof(joined) - off - 1;
        memcpy(joined + off, argv[i], al);
        off += al;
        joined[off] = '\0';
    }
    if (strstr(joined, "/dev/block") != NULL) return true;
    if (strstr(joined, "mkfs") != NULL || strstr(joined, "mke2fs") != NULL) return true;
    if (strstr(joined, "dd ") != NULL && strstr(joined, "of=/dev/") != NULL) return true;

    const char *base = strrchr(argv[0], '/');
    base = base ? base + 1 : argv[0];
    bool destructive_verb =
        strcmp(base, "rm") == 0 || strcmp(base, "mv") == 0 || strcmp(base, "rmdir") == 0 ||
        strcmp(base, "chmod") == 0 || strcmp(base, "chown") == 0 ||
        strstr(joined, "rm ") != NULL || strstr(joined, "mv ") != NULL ||
        (strstr(joined, "mount") != NULL && strstr(joined, "remount") != NULL && strstr(joined, "rw") != NULL);
    if (destructive_verb && has_protected_partition_ref(joined)) return true;
    return false;
}

static bool is_safe_shared_cwd(const char *cwd) {
    if (!cwd || !*cwd || strstr(cwd, "..") != NULL) return false;
    return strncmp(cwd, "/sdcard", 7) == 0 ||
           strncmp(cwd, "/storage", 8) == 0 ||
           strncmp(cwd, "/mnt/sdcard", 11) == 0;
}

static void send_host_exit(int sock_fd, int status) {
    int rc = 127;
    if (WIFEXITED(status)) rc = WEXITSTATUS(status);
    else if (WIFSIGNALED(status)) rc = 128 + WTERMSIG(status);
    int32_t net_rc = (int32_t)htonl((uint32_t)rc);
    marks_send_frame(sock_fd, MARKS_FRAME_EXIT, &net_rc, 4);
}

static void exec_host_child(const char *cwd, char **argv) {
    rootd_apply_android_groups();
    unsetenv("LD_PRELOAD");
    unsetenv("LD_LIBRARY_PATH");
    setenv("PATH", HOST_EXEC_PATH, 1);
    if (is_safe_shared_cwd(cwd)) (void)chdir(cwd);
    execvp(argv[0], argv);
    _exit(127);
}

static void run_host_pty(int sock_fd, uint16_t cols, uint16_t rows, const char *cwd, char **argv) {
    int master = open("/dev/ptmx", O_RDWR | O_NOCTTY);
    char pts_name[64];
    if (master < 0 || grantpt(master) < 0 || unlockpt(master) < 0 ||
        ptsname_r(master, pts_name, sizeof(pts_name)) != 0) _exit(127);
    struct winsize ws = { .ws_row = rows ? rows : 24, .ws_col = cols ? cols : 80 };
    ioctl(master, TIOCSWINSZ, &ws);

    pid_t cpid = fork();
    if (cpid == 0) {
        close(sock_fd);
        setsid();
        int slave = open(pts_name, O_RDWR);
        if (slave < 0) _exit(127);
        ioctl(slave, TIOCSCTTY, 0);
        close(master);
        dup2(slave, STDIN_FILENO); dup2(slave, STDOUT_FILENO); dup2(slave, STDERR_FILENO);
        if (slave > 2) close(slave);
        exec_host_child(cwd, argv);
    }

    int fl = fcntl(master, F_GETFL, 0);
    if (fl >= 0) fcntl(master, F_SETFL, fl | O_NONBLOCK);
    uint8_t buf[16384];
    while (master >= 0) {
        struct pollfd pfds[2] = {
            { .fd = master, .events = POLLIN, .revents = 0 },
            { .fd = sock_fd, .events = POLLIN, .revents = 0 }
        };
        if (poll(pfds, 2, -1) < 0) { if (errno == EINTR) continue; break; }
        if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(master, buf, sizeof(buf));
            if (n > 0) {
                if (marks_send_frame(sock_fd, MARKS_FRAME_STDOUT, buf, (uint32_t)n) < 0) {
                    kill(-cpid, SIGHUP);
                    break;
                }
            } else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                close(master);
                master = -1;
            }
        }
        if (pfds[1].revents & (POLLIN | POLLHUP | POLLERR)) {
            uint8_t ft = 0; uint32_t fl2 = 0;
            if (marks_recv_frame_hdr(sock_fd, &ft, &fl2) != 0 || fl2 > MARKS_MAX_FRAME_PAYLOAD) {
                kill(-cpid, SIGHUP);
                break;
            }
            uint8_t *fb = fl2 ? malloc(fl2) : NULL;
            if (fl2 && (!fb || marks_read_all(sock_fd, fb, fl2) != 0)) {
                free(fb);
                kill(-cpid, SIGHUP);
                break;
            }
            if (ft == MARKS_FRAME_STDIN && fl2 > 0) {
                marks_write_all(master, fb, fl2);
            } else if (ft == MARKS_FRAME_WINCH && fl2 >= 4) {
                uint16_t nc, nr;
                memcpy(&nc, fb, 2); memcpy(&nr, fb + 2, 2);
                struct winsize nws = { .ws_row = ntohs(nr), .ws_col = ntohs(nc) };
                ioctl(master, TIOCSWINSZ, &nws);
            } else if (ft == MARKS_FRAME_SIGNAL && fl2 >= 4) {
                int32_t nsig = 0;
                memcpy(&nsig, fb, 4);
                int sig = (int)ntohl((uint32_t)nsig);
                if (sig > 0 && sig < 32) kill(-cpid, sig);
            }
            free(fb);
        }
    }
    if (master >= 0) close(master);
    int st = 0;
    waitpid(cpid, &st, 0);
    send_host_exit(sock_fd, st);
}

static void run_host_pipe(int sock_fd, const char *cwd, char **argv) {
    int in_p[2], out_p[2], err_p[2];
    if (pipe2(in_p, O_CLOEXEC) < 0 || pipe2(out_p, O_CLOEXEC) < 0 || pipe2(err_p, O_CLOEXEC) < 0) _exit(127);

    pid_t cpid = fork();
    if (cpid == 0) {
        close(sock_fd);
        setpgid(0, 0);
        close(in_p[1]); close(out_p[0]); close(err_p[0]);
        dup2(in_p[0], STDIN_FILENO);
        dup2(out_p[1], STDOUT_FILENO);
        dup2(err_p[1], STDERR_FILENO);
        close(in_p[0]); close(out_p[1]); close(err_p[1]);
        exec_host_child(cwd, argv);
    }
    setpgid(cpid, cpid);
    close(in_p[0]); close(out_p[1]); close(err_p[1]);
    fcntl(in_p[1], F_SETFL, fcntl(in_p[1], F_GETFL, 0) | O_NONBLOCK);
    fcntl(out_p[0], F_SETFL, fcntl(out_p[0], F_GETFL, 0) | O_NONBLOCK);
    fcntl(err_p[0], F_SETFL, fcntl(err_p[0], F_GETFL, 0) | O_NONBLOCK);

    int out_fd = out_p[0], err_fd = err_p[0], in_fd = in_p[1];
    uint8_t *in_q = NULL;
    size_t in_q_len = 0, in_q_off = 0;
    bool in_eof_pending = false;
    bool sock_open = true;
    uint8_t buf[16384];

    while (out_fd >= 0 || err_fd >= 0) {
        struct pollfd pfds[4] = {
            { .fd = out_fd, .events = POLLIN, .revents = 0 },
            { .fd = err_fd, .events = POLLIN, .revents = 0 },
            { .fd = sock_open ? sock_fd : -1, .events = POLLIN, .revents = 0 },
            { .fd = (in_fd >= 0 && in_q_off < in_q_len) ? in_fd : -1, .events = POLLOUT, .revents = 0 }
        };
        if (poll(pfds, 4, -1) < 0) { if (errno == EINTR) continue; break; }

        if (pfds[3].revents & (POLLOUT | POLLERR | POLLHUP)) {
            ssize_t w = write(in_fd, in_q + in_q_off, in_q_len - in_q_off);
            if (w > 0) {
                in_q_off += (size_t)w;
                if (in_q_off >= in_q_len) {
                    free(in_q); in_q = NULL; in_q_len = in_q_off = 0;
                    if (in_eof_pending) { close(in_fd); in_fd = -1; }
                }
            } else if (w < 0 && errno != EAGAIN && errno != EINTR) {
                free(in_q); in_q = NULL; in_q_len = in_q_off = 0;
                close(in_fd); in_fd = -1;
            }
        }
        if (out_fd >= 0 && (pfds[0].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = read(out_fd, buf, sizeof(buf));
            if (n > 0) {
                if (marks_send_frame(sock_fd, MARKS_FRAME_STDOUT, buf, (uint32_t)n) < 0) {
                    kill(-cpid, SIGHUP); kill(-cpid, SIGKILL); break;
                }
            } else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                close(out_fd); out_fd = -1;
            }
        }
        if (err_fd >= 0 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = read(err_fd, buf, sizeof(buf));
            if (n > 0) {
                if (marks_send_frame(sock_fd, MARKS_FRAME_STDERR, buf, (uint32_t)n) < 0) {
                    kill(-cpid, SIGHUP); kill(-cpid, SIGKILL); break;
                }
            } else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                close(err_fd); err_fd = -1;
            }
        }
        if (sock_open && (pfds[2].revents & (POLLIN | POLLHUP | POLLERR))) {
            uint8_t ft = 0; uint32_t fl2 = 0;
            if (marks_recv_frame_hdr(sock_fd, &ft, &fl2) != 0 || fl2 > MARKS_MAX_FRAME_PAYLOAD) {
                sock_open = false;
                kill(-cpid, SIGHUP);
                usleep(50000);
                kill(-cpid, SIGKILL);
                break;
            }
            uint8_t *fb = fl2 ? malloc(fl2) : NULL;
            if (fl2 && (!fb || marks_read_all(sock_fd, fb, fl2) != 0)) {
                free(fb); sock_open = false;
                kill(-cpid, SIGHUP); kill(-cpid, SIGKILL); break;
            }
            if (ft == MARKS_FRAME_STDIN) {
                if (fl2 == 0) {
                    if (in_fd >= 0 && in_q_off >= in_q_len) { close(in_fd); in_fd = -1; }
                    else in_eof_pending = true;
                } else if (in_fd >= 0) {
                    size_t rem = in_q_len - in_q_off;
                    uint8_t *nq = malloc(rem + fl2);
                    if (nq) {
                        if (rem > 0) memcpy(nq, in_q + in_q_off, rem);
                        memcpy(nq + rem, fb, fl2);
                        free(in_q); in_q = nq; in_q_len = rem + fl2; in_q_off = 0;
                    }
                }
            } else if (ft == MARKS_FRAME_SIGNAL && fl2 >= 4) {
                int32_t nsig = 0;
                memcpy(&nsig, fb, 4);
                int sig = (int)ntohl((uint32_t)nsig);
                if (sig > 0 && sig < 32) kill(-cpid, sig);
            }
            free(fb);
        }
    }
    free(in_q);
    if (in_fd >= 0) close(in_fd);
    if (out_fd >= 0) close(out_fd);
    if (err_fd >= 0) close(err_fd);
    int st = 0;
    waitpid(cpid, &st, 0);
    if (sock_open) send_host_exit(sock_fd, st);
}

void rootd_handle_host_exec_worker(int sock_fd, pid_t peer_pid) {
    uint8_t ftype = 0;
    uint32_t flen = 0;
    if (marks_recv_frame_hdr(sock_fd, &ftype, &flen) != 0) _exit(1);
    bool is_v2 = (ftype == MARKS_FRAME_EXEC_PIPE_V2 || ftype == MARKS_FRAME_EXEC_PTY_V2);
    bool use_pty = (ftype == MARKS_FRAME_EXEC_PTY || ftype == MARKS_FRAME_EXEC_PTY_V2);
    if ((!is_v2 && ftype != MARKS_FRAME_EXEC_PIPE && ftype != MARKS_FRAME_EXEC_PTY) ||
        flen < 4 || flen > MARKS_MAX_FRAME_PAYLOAD) {
        _exit(1);
    }

    uint8_t *payload = malloc(flen + 1);
    if (!payload || marks_read_all(sock_fd, payload, flen) != 0) _exit(1);
    payload[flen] = '\0';

    size_t off = 0;
    uint16_t cols = 80, rows = 24;
    if (use_pty) {
        if (off + 4 > flen) _exit(1);
        uint16_t nc, nr;
        memcpy(&nc, payload + off, 2); memcpy(&nr, payload + off + 2, 2);
        cols = ntohs(nc); rows = ntohs(nr);
        off += 4;
    }
    char cwd[PATH_MAX] = "";
    if (is_v2) {
        if (off + 2 > flen) _exit(1);
        uint16_t ncwd = 0;
        memcpy(&ncwd, payload + off, 2); off += 2;
        uint16_t cwd_len = ntohs(ncwd);
        if (off + cwd_len > flen) _exit(1);
        size_t copy_len = cwd_len < sizeof(cwd) - 1 ? cwd_len : sizeof(cwd) - 1;
        memcpy(cwd, payload + off, copy_len);
        cwd[copy_len] = '\0';
        off += cwd_len;
    }
    if (off + 4 > flen) _exit(1);
    uint32_t nargc = 0;
    memcpy(&nargc, payload + off, 4); off += 4;
    uint32_t argc = ntohl(nargc);
    if (argc == 0 || argc > 256) _exit(1);

    char **argv = calloc(argc + 1, sizeof(char *));
    if (!argv) _exit(1);
    for (uint32_t i = 0; i < argc; i++) {
        if (off >= flen) _exit(1);
        argv[i] = (char *)(payload + off);
        size_t slen = strnlen(argv[i], flen - off);
        if (off + slen >= flen) _exit(1);
        off += slen + 1;
    }

    char summary[256];
    snprintf(summary, sizeof(summary), "cmd=%s argc=%u", argv[0], argc);
    if (is_destructive_command(argc, argv)) {
        rootd_audit_write("HOSTEXEC_BLOCKED", peer_pid, summary);
        static const char msg[] = "asu: blocked destructive host-partition command\n";
        marks_send_frame(sock_fd, MARKS_FRAME_STDERR, msg, sizeof(msg) - 1);
        int32_t net_rc = (int32_t)htonl(126u);
        marks_send_frame(sock_fd, MARKS_FRAME_EXIT, &net_rc, 4);
        _exit(0);
    }
    rootd_audit_write("HOSTEXEC_ALLOW", peer_pid, summary);
    if (use_pty) run_host_pty(sock_fd, cols, rows, cwd, argv);
    else run_host_pipe(sock_fd, cwd, argv);
    _exit(0);
}
