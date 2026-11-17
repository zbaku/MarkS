// asu: Android Host Root bridge client for MarkS Terminal.
// Connects to /run/marks/host-exec.sock (or $MARKS_HOST_EXEC_SOCK) and runs
// interactive shells or commands in the host Android root namespace (u:r:magisk:s0).
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "marks_proto.h"

#include <errno.h>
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
static struct termios g_orig_termios;
static bool g_raw_mode = false;

static void on_sigwinch(int sig) {
    (void)sig;
    g_got_winch = 1;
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

static int send_exec_request(int sock_fd, bool use_pty, uint16_t cols, uint16_t rows,
                             int argc, char **argv) {
    size_t total = (use_pty ? 4 : 0) + 4;
    for (int i = 0; i < argc; i++) {
        total += strlen(argv[i]) + 1;
    }
    if (total > MARKS_MAX_FRAME_PAYLOAD) {
        errno = E2BIG;
        return -1;
    }

    uint8_t *buf = malloc(total);
    if (!buf) return -1;

    size_t off = 0;
    if (use_pty) {
        uint16_t nc = htons(cols);
        uint16_t nr = htons(rows);
        memcpy(buf + off, &nc, 2); off += 2;
        memcpy(buf + off, &nr, 2); off += 2;
    }
    uint32_t nargc = htonl((uint32_t)argc);
    memcpy(buf + off, &nargc, 4); off += 4;
    for (int i = 0; i < argc; i++) {
        size_t slen = strlen(argv[i]) + 1;
        memcpy(buf + off, argv[i], slen);
        off += slen;
    }

    int rc = marks_send_frame(sock_fd, use_pty ? MARKS_FRAME_EXEC_PTY : MARKS_FRAME_EXEC_PIPE,
                              buf, (uint32_t)off);
    free(buf);
    return rc;
}

static void send_winch(int sock_fd) {
    struct winsize ws;
    if (ioctl(STDIN_FILENO, TIOCGWINSZ, &ws) == 0 && ws.ws_col > 0 && ws.ws_row > 0) {
        uint16_t payload[2];
        payload[0] = htons(ws.ws_col);
        payload[1] = htons(ws.ws_row);
        marks_send_frame(sock_fd, MARKS_FRAME_WINCH, payload, sizeof(payload));
    }
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);

    const char *sock_path = getenv("MARKS_HOST_EXEC_SOCK");
    if (!sock_path || !*sock_path) sock_path = MARKS_HOST_EXEC_SOCK_CONTAINER;

    bool force_tty = false;
    int arg_idx = 1;
    if (arg_idx < argc && strcmp(argv[arg_idx], "-t") == 0) {
        force_tty = true;
        arg_idx++;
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
    } else if (strcmp(argv[arg_idx], "-c") == 0) {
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
        fprintf(stderr, "asu: failed to connect to %s: %s\n", sock_path, strerror(errno));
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

    if (send_exec_request(sock_fd, use_pty, cols, rows, exec_argc, exec_argv) < 0) {
        fprintf(stderr, "asu: failed to send request: %s\n", strerror(errno));
        close(sock_fd);
        return 127;
    }

    if (use_pty) {
        if (tcgetattr(STDIN_FILENO, &g_orig_termios) == 0) {
            struct termios raw = g_orig_termios;
            cfmakeraw(&raw);
            if (tcsetattr(STDIN_FILENO, TCSAFLUSH, &raw) == 0) {
                g_raw_mode = true;
                atexit(restore_tty);
            }
        }
        struct sigaction sa;
        memset(&sa, 0, sizeof(sa));
        sa.sa_handler = on_sigwinch;
        sigaction(SIGWINCH, &sa, NULL);
    }

    int exit_code = 0;
    bool stdin_open = true;
    uint8_t *frame_buf = malloc(65536);
    size_t frame_cap = 65536;
    if (!frame_buf) {
        close(sock_fd);
        return 1;
    }

    while (1) {
        if (g_got_winch) {
            g_got_winch = 0;
            if (use_pty) send_winch(sock_fd);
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
                if (marks_send_frame(sock_fd, MARKS_FRAME_STDIN, inbuf, (uint32_t)n) < 0) {
                    break;
                }
            } else if (n == 0 || (n < 0 && errno != EINTR && errno != EAGAIN)) {
                marks_send_frame(sock_fd, MARKS_FRAME_STDIN, NULL, 0);
                stdin_open = false;
            }
        }

        if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            uint8_t ftype = 0;
            uint32_t flen = 0;
            int hrc = marks_recv_frame_hdr(sock_fd, &ftype, &flen);
            if (hrc != 0) break;

            if (flen > MARKS_MAX_FRAME_PAYLOAD) {
                fprintf(stderr, "asu: protocol frame too large (%u)\n", flen);
                exit_code = 127;
                break;
            }
            if (flen > frame_cap) {
                uint8_t *nb = realloc(frame_buf, flen);
                if (!nb) {
                    exit_code = 1;
                    break;
                }
                frame_buf = nb;
                frame_cap = flen;
            }
            if (flen > 0) {
                if (marks_read_all(sock_fd, frame_buf, flen) != 0) break;
            }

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
