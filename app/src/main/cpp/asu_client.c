// asu: Android Host Root bridge client for MarkS Terminal (v2 protocol).
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "marks_proto.h"

#include <errno.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <termios.h>
#include <unistd.h>

static volatile sig_atomic_t g_got_winch = 0;
static volatile sig_atomic_t g_pending_sig = 0;
static struct termios g_orig_termios;
static bool g_raw_mode = false;

static void on_sigwinch(int sig) {
    (void)sig;
    g_got_winch = 1;
}

static void on_forward_sig(int sig) {
    g_pending_sig = sig;
}

static void restore_tty(void) {
    if (g_raw_mode) {
        tcsetattr(STDIN_FILENO, TCSAFLUSH, &g_orig_termios);
        g_raw_mode = false;
    }
}

static int connect_host_exec(const char *sock_path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(sock_path) >= sizeof(addr.sun_path)) {
        close(fd);
        errno = ENAMETOOLONG;
        return -1;
    }
    strcpy(addr.sun_path, sock_path);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        int saved = errno;
        close(fd);
        errno = saved;
        return -1;
    }
    return fd;
}

static int send_exec_v2(int sock_fd, bool use_pty, uint16_t cols, uint16_t rows,
                        const char *cwd, int argc, char **argv) {
    if (argc <= 0 || (uint32_t)argc > MARKS_HOSTEXEC_MAX_ARGC) {
        errno = E2BIG;
        return -1;
    }
    size_t cwd_len = cwd ? strlen(cwd) : 0;
    if (cwd_len > 65535u) cwd_len = 0;
    size_t total = (use_pty ? 4u : 0u) + 2u + cwd_len + 4u;
    for (int i = 0; i < argc; i++) total += strlen(argv[i]) + 1u;
    if (total > MARKS_MAX_FRAME_PAYLOAD) {
        errno = E2BIG;
        return -1;
    }

    uint8_t *buf = malloc(total);
    if (!buf) return -1;
    size_t off = 0;
    if (use_pty) {
        uint16_t nc = htons(cols), nr = htons(rows);
        memcpy(buf + off, &nc, 2); off += 2;
        memcpy(buf + off, &nr, 2); off += 2;
    }
    uint16_t ncwd = htons((uint16_t)cwd_len);
    memcpy(buf + off, &ncwd, 2); off += 2;
    if (cwd_len > 0) {
        memcpy(buf + off, cwd, cwd_len);
        off += cwd_len;
    }
    uint32_t nargc = htonl((uint32_t)argc);
    memcpy(buf + off, &nargc, 4); off += 4;
    for (int i = 0; i < argc; i++) {
        size_t slen = strlen(argv[i]) + 1u;
        memcpy(buf + off, argv[i], slen);
        off += slen;
    }

    uint8_t ftype = use_pty ? MARKS_FRAME_EXEC_PTY_V2 : MARKS_FRAME_EXEC_PIPE_V2;
    int rc = marks_send_frame(sock_fd, ftype, buf, (uint32_t)off);
    free(buf);
    return rc;
}

static void send_winch(int sock_fd) {
    struct winsize ws;
    if (ioctl(STDIN_FILENO, TIOCGWINSZ, &ws) == 0 && ws.ws_col > 0 && ws.ws_row > 0) {
        uint16_t payload[2] = { htons(ws.ws_col), htons(ws.ws_row) };
        marks_send_frame(sock_fd, MARKS_FRAME_WINCH, payload, sizeof(payload));
    }
}

static void send_signal_frame(int sock_fd, int sig) {
    int32_t net_sig = (int32_t)htonl((uint32_t)sig);
    marks_send_frame(sock_fd, MARKS_FRAME_SIGNAL, &net_sig, sizeof(net_sig));
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);

    const char *sock_path = getenv("MARKS_HOST_EXEC_SOCK");
    if (!sock_path || !*sock_path) sock_path = MARKS_HOST_EXEC_SOCK_CONTAINER;

    bool force_tty = false;
    bool direct_exec = false;
    int arg_idx = 1;
    while (arg_idx < argc) {
        if (strcmp(argv[arg_idx], "-t") == 0) {
            force_tty = true;
            arg_idx++;
        } else if (strcmp(argv[arg_idx], "--") == 0) {
            direct_exec = true;
            arg_idx++;
            break;
        } else {
            break;
        }
    }

    char *default_shell_argv[] = { "/system/bin/sh", NULL };
    char *cmd_argv_storage[4];
    int exec_argc = 0;
    char **exec_argv = NULL;
    bool use_pty = false;

    if (arg_idx >= argc) {
        exec_argc = 1;
        exec_argv = default_shell_argv;
        use_pty = isatty(STDIN_FILENO) && isatty(STDOUT_FILENO);
    } else if (!direct_exec && strcmp(argv[arg_idx], "-c") == 0) {
        if (arg_idx + 1 >= argc) {
            fprintf(stderr, "asu: -c requires a command string\n");
            return 2;
        }
        cmd_argv_storage[0] = "/system/bin/sh";
        cmd_argv_storage[1] = "-c";
        cmd_argv_storage[2] = argv[arg_idx + 1];
        cmd_argv_storage[3] = NULL;
        exec_argc = 3;
        exec_argv = cmd_argv_storage;
        use_pty = force_tty && isatty(STDIN_FILENO) && isatty(STDOUT_FILENO);
    } else {
        exec_argc = argc - arg_idx;
        exec_argv = &argv[arg_idx];
        use_pty = force_tty && isatty(STDIN_FILENO) && isatty(STDOUT_FILENO);
    }

    int sock_fd = connect_host_exec(sock_path);
    if (sock_fd < 0) {
        fprintf(stderr, "asu: connect %s failed: %s\n", sock_path, strerror(errno));
        return 127;
    }

    uint16_t cols = 80, rows = 24;
    if (use_pty) {
        struct winsize ws;
        if (ioctl(STDIN_FILENO, TIOCGWINSZ, &ws) == 0 && ws.ws_col > 0 && ws.ws_row > 0) {
            cols = ws.ws_col;
            rows = ws.ws_row;
        }
    }

    char cwd_buf[PATH_MAX];
    const char *cwd = getcwd(cwd_buf, sizeof(cwd_buf));
    if (send_exec_v2(sock_fd, use_pty, cols, rows, cwd ? cwd : "", exec_argc, exec_argv) < 0) {
        if (exec_argc <= 0 || (uint32_t)exec_argc > MARKS_HOSTEXEC_MAX_ARGC) {
            fprintf(stderr, "asu: too many arguments (%d > %u)\n", exec_argc, MARKS_HOSTEXEC_MAX_ARGC);
        } else {
            fprintf(stderr, "asu: send request failed: %s\n", strerror(errno));
        }
        close(sock_fd);
        return 127;
    }

    struct sigaction sa_sig;
    memset(&sa_sig, 0, sizeof(sa_sig));
    sa_sig.sa_handler = on_forward_sig;
    sigaction(SIGTERM, &sa_sig, NULL);
    sigaction(SIGHUP, &sa_sig, NULL);

    if (use_pty) {
        if (tcgetattr(STDIN_FILENO, &g_orig_termios) == 0) {
            struct termios raw = g_orig_termios;
            cfmakeraw(&raw);
            if (tcsetattr(STDIN_FILENO, TCSAFLUSH, &raw) == 0) {
                g_raw_mode = true;
                atexit(restore_tty);
            }
        }
        struct sigaction sa_w;
        memset(&sa_w, 0, sizeof(sa_w));
        sa_w.sa_handler = on_sigwinch;
        sigaction(SIGWINCH, &sa_w, NULL);
    } else {
        sigaction(SIGINT, &sa_sig, NULL);
    }

    int exit_code = 127;
    bool stdin_open = true;
    size_t frame_cap = 65536;
    uint8_t *frame_buf = malloc(frame_cap);
    if (!frame_buf) {
        close(sock_fd);
        restore_tty();
        return 127;
    }

    while (1) {
        if (g_got_winch) {
            g_got_winch = 0;
            if (use_pty) send_winch(sock_fd);
        }
        if (g_pending_sig) {
            int sig = (int)g_pending_sig;
            g_pending_sig = 0;
            send_signal_frame(sock_fd, sig);
            if (use_pty && (sig == SIGTERM || sig == SIGHUP)) {
                exit_code = 128 + sig;
                break;
            }
        }

        struct pollfd pfds[2];
        pfds[0].fd = sock_fd;
        pfds[0].events = POLLIN;
        pfds[0].revents = 0;
        pfds[1].fd = stdin_open ? STDIN_FILENO : -1;
        pfds[1].events = POLLIN;
        pfds[1].revents = 0;

        int prc = poll(pfds, 2, -1);
        if (prc < 0) {
            if (errno == EINTR) continue;
            break;
        }

        if (stdin_open && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            uint8_t inbuf[16384];
            ssize_t n = read(STDIN_FILENO, inbuf, sizeof(inbuf));
            if (n > 0) {
                if (marks_send_frame(sock_fd, MARKS_FRAME_STDIN, inbuf, (uint32_t)n) < 0) break;
            } else if (n == 0 || (n < 0 && errno != EINTR && errno != EAGAIN)) {
                marks_send_frame(sock_fd, MARKS_FRAME_STDIN, NULL, 0);
                stdin_open = false;
            }
        }

        if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            uint8_t ftype = 0;
            uint32_t flen = 0;
            if (marks_recv_frame_hdr(sock_fd, &ftype, &flen) != 0) break;
            if (flen > MARKS_MAX_FRAME_PAYLOAD) {
                fprintf(stderr, "asu: frame too large (%u)\n", flen);
                exit_code = 127;
                break;
            }
            if (flen > frame_cap) {
                uint8_t *nb = realloc(frame_buf, flen);
                if (!nb) { exit_code = 127; break; }
                frame_buf = nb;
                frame_cap = flen;
            }
            if (flen > 0 && marks_read_all(sock_fd, frame_buf, flen) != 0) break;

            if (ftype == MARKS_FRAME_STDOUT) {
                marks_write_all(STDOUT_FILENO, frame_buf, flen);
            } else if (ftype == MARKS_FRAME_STDERR) {
                marks_write_all(STDERR_FILENO, frame_buf, flen);
            } else if (ftype == MARKS_FRAME_EXIT && flen >= 4) {
                int32_t net_rc = 0;
                memcpy(&net_rc, frame_buf, 4);
                exit_code = (int)ntohl((uint32_t)net_rc);
                break;
            }
        }
    }

    free(frame_buf);
    close(sock_fd);
    restore_tty();
    return exit_code;
}
