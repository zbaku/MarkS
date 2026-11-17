// marks_rootd: Persistent Root Container Daemon for MarkS Terminal.
// Runs under init (PID 1) in root cgroup, manages single CLONE_NEWNS container,
// holds PTY master FDs + 256KB ring buffers, and bridges asu via host-exec.sock.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "marks_proto.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <limits.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define MAX_SESSIONS       64
#define RING_BUF_SIZE      (256 * 1024)
#define MAX_CLIP_SIZE      (4 * 1024 * 1024)

typedef struct {
    bool active;
    int id;
    pid_t pid;
    int pty_master;
    uint16_t cols;
    uint16_t rows;
    char title[128];
    uint8_t *ring;
    size_t ring_start;
    size_t ring_len;
    bool alive;
    int exit_code;
    int client_fd;
} marks_session_t;

static char g_files_dir[PATH_MAX];
static char g_rootfs[PATH_MAX];
static char g_run_dir[PATH_MAX];
static char g_host_dir[PATH_MAX];
static char g_rootd_sock[PATH_MAX];
static char g_host_sock[PATH_MAX];
static char g_pid_file[PATH_MAX];
static uid_t g_app_uid = (uid_t)-1;
static int g_mnt_ns_fd = -1;
static pid_t g_holder_pid = -1;

static marks_session_t g_sessions[MAX_SESSIONS];
static int g_next_session_id = 1;
static char *g_clip_buf = NULL;
static size_t g_clip_len = 0;

static volatile sig_atomic_t g_sigchld = 0;
static volatile sig_atomic_t g_terminate = 0;

static void on_sigchld(int sig) {
    (void)sig;
    g_sigchld = 1;
}

static void on_sigterm(int sig) {
    (void)sig;
    g_terminate = 1;
}

static int mkdir_p(const char *path, mode_t mode) {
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

static void write_str_file(const char *path, const char *val) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd >= 0) {
        ssize_t unused = write(fd, val, strlen(val));
        (void)unused;
        close(fd);
    }
}

static void apply_android_groups(void) {
    static const gid_t gids[] = {0, 1007, 1015, 1023, 1028, 3001, 3002, 3003, 3004, 9997};
    setgid(0);
    setgroups(sizeof(gids) / sizeof(gids[0]), gids);
    setuid(0);
}

static void set_clean_container_env(const char *saved_bootcp, const char *saved_dex2oat) {
    clearenv();
    setenv("HOME", "/root", 1);
    setenv("USER", "root", 1);
    setenv("LOGNAME", "root", 1);
    setenv("SHELL", "/bin/bash", 1);
    setenv("TERM", "xterm-256color", 1);
    setenv("COLORTERM", "truecolor", 1);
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
    setenv("ANDROID_ROOT", "/system", 1);
    setenv("ANDROID_DATA", "/data", 1);
    setenv("ANDROID_ART_ROOT", "/apex/com.android.art", 1);
    if (saved_bootcp && *saved_bootcp) setenv("BOOTCLASSPATH", saved_bootcp, 1);
    if (saved_dex2oat && *saved_dex2oat) setenv("DEX2OATBOOTCLASSPATH", saved_dex2oat, 1);
}

static int send_fd(int sock, int fd_to_send) {
    char dummy = 'F';
    struct iovec iov = { .iov_base = &dummy, .iov_len = 1 };
    char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof(cbuf));
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &fd_to_send, sizeof(int));
    return sendmsg(sock, &msg, 0) < 0 ? -1 : 0;
}

static int recv_fd(int sock) {
    char dummy = 0;
    struct iovec iov = { .iov_base = &dummy, .iov_len = 1 };
    char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof(cbuf));
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);
    if (recvmsg(sock, &msg, 0) <= 0) return -1;
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    if (!cm || cm->cmsg_type != SCM_RIGHTS) return -1;
    int fd = -1;
    memcpy(&fd, CMSG_DATA(cm), sizeof(int));
    return fd;
}

static void ring_append(marks_session_t *s, const uint8_t *data, size_t len) {
    if (!s->ring || len == 0) return;
    if (len >= RING_BUF_SIZE) {
        data += (len - RING_BUF_SIZE);
        memcpy(s->ring, data, RING_BUF_SIZE);
        s->ring_start = 0;
        s->ring_len = RING_BUF_SIZE;
        return;
    }
    size_t tail = (s->ring_start + s->ring_len) % RING_BUF_SIZE;
    size_t first = RING_BUF_SIZE - tail;
    if (first >= len) {
        memcpy(s->ring + tail, data, len);
    } else {
        memcpy(s->ring + tail, data, first);
        memcpy(s->ring, data + first, len - first);
    }
    if (s->ring_len + len <= RING_BUF_SIZE) {
        s->ring_len += len;
    } else {
        size_t overflow = s->ring_len + len - RING_BUF_SIZE;
        s->ring_start = (s->ring_start + overflow) % RING_BUF_SIZE;
        s->ring_len = RING_BUF_SIZE;
    }
}

static int ring_send_all(int fd, const marks_session_t *s) {
    if (!s->ring || s->ring_len == 0) return 0;
    size_t first = RING_BUF_SIZE - s->ring_start;
    if (first >= s->ring_len) {
        return marks_write_all(fd, s->ring + s->ring_start, s->ring_len);
    }
    if (marks_write_all(fd, s->ring + s->ring_start, first) < 0) return -1;
    return marks_write_all(fd, s->ring, s->ring_len - first);
}

static void bind_if_exists(const char *src, const char *dst_rel, bool readonly) {
    struct stat st;
    if (lstat(src, &st) < 0) return;

    char dst[PATH_MAX];
    snprintf(dst, sizeof(dst), "%s%s", g_rootfs, dst_rel);
    if (S_ISDIR(st.st_mode)) {
        mkdir_p(dst, 0755);
    } else {
        char parent[PATH_MAX];
        snprintf(parent, sizeof(parent), "%s", dst);
        char *slash = strrchr(parent, '/');
        if (slash && slash != parent) {
            *slash = '\0';
            mkdir_p(parent, 0755);
        }
        int fd = open(dst, O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
        if (fd >= 0) close(fd);
    }
    if (mount(src, dst, NULL, MS_BIND | MS_REC, NULL) == 0 && readonly) {
        mount(NULL, dst, NULL, MS_REMOUNT | MS_BIND | MS_RDONLY, NULL);
    }
}

static int setup_container_mounts(void) {
    if (unshare(CLONE_NEWNS) < 0) return -1;
    if (mount(NULL, "/", NULL, MS_REC | MS_SLAVE, NULL) < 0) return -1;
    if (mount(g_rootfs, g_rootfs, NULL, MS_BIND, NULL) < 0) return -1;

    char path[PATH_MAX];
    mode_t old_mask = umask(0);

    snprintf(path, sizeof(path), "%s/proc", g_rootfs);
    mkdir_p(path, 0555);
    mount("proc", path, "proc", 0, NULL);

    snprintf(path, sizeof(path), "%s/sys", g_rootfs);
    mkdir_p(path, 0555);
    mount("sysfs", path, "sysfs", MS_RDONLY | MS_NOSUID | MS_NOEXEC | MS_NODEV, NULL);

    snprintf(path, sizeof(path), "%s/dev", g_rootfs);
    mkdir_p(path, 0755);
    mount("tmpfs", path, "tmpfs", MS_NOSUID, "size=64M,mode=0755");

    static const struct { const char *name; unsigned maj, min; } devs[] = {
        {"null", 1, 3}, {"zero", 1, 5}, {"full", 1, 7},
        {"random", 1, 8}, {"urandom", 1, 9}, {"tty", 5, 0}
    };
    for (size_t i = 0; i < sizeof(devs) / sizeof(devs[0]); i++) {
        snprintf(path, sizeof(path), "%s/dev/%s", g_rootfs, devs[i].name);
        mknod(path, S_IFCHR | 0666, makedev(devs[i].maj, devs[i].min));
        chmod(path, 0666);
    }

    static const struct { const char *link_name; const char *target; } fd_links[] = {
        {"/dev/fd", "/proc/self/fd"},
        {"/dev/stdin", "/proc/self/fd/0"},
        {"/dev/stdout", "/proc/self/fd/1"},
        {"/dev/stderr", "/proc/self/fd/2"}
    };
    for (size_t i = 0; i < sizeof(fd_links) / sizeof(fd_links[0]); i++) {
        snprintf(path, sizeof(path), "%s%s", g_rootfs, fd_links[i].link_name);
        unlink(path);
        symlink(fd_links[i].target, path);
    }

    snprintf(path, sizeof(path), "%s/dev/pts", g_rootfs);
    mkdir_p(path, 0755);
    mount("devpts", path, "devpts", 0, "newinstance,ptmxmode=0666,gid=5,mode=620");

    snprintf(path, sizeof(path), "%s/dev/ptmx", g_rootfs);
    unlink(path);
    symlink("pts/ptmx", path);

    snprintf(path, sizeof(path), "%s/dev/shm", g_rootfs);
    mkdir_p(path, 01777);
    mount("tmpfs", path, "tmpfs", MS_NOSUID | MS_NODEV, "size=512M,mode=1777");

    if (access("/dev/binderfs", F_OK) == 0) {
        bind_if_exists("/dev/binderfs", "/dev/binderfs", false);
        static const char *bnames[] = {"binder", "hwbinder", "vndbinder"};
        for (size_t i = 0; i < 3; i++) {
            char target[64];
            snprintf(target, sizeof(target), "/dev/binderfs/%s", bnames[i]);
            snprintf(path, sizeof(path), "%s/dev/%s", g_rootfs, bnames[i]);
            unlink(path);
            symlink(target, path);
        }
    } else {
        bind_if_exists("/dev/binder", "/dev/binder", false);
        bind_if_exists("/dev/hwbinder", "/dev/hwbinder", false);
        bind_if_exists("/dev/vndbinder", "/dev/vndbinder", false);
    }
    bind_if_exists("/dev/__properties__", "/dev/__properties__", false);
    bind_if_exists("/dev/socket", "/dev/socket", false);

    snprintf(path, sizeof(path), "%s/run", g_rootfs);
    mkdir_p(path, 0755);
    mount("tmpfs", path, "tmpfs", MS_NOSUID | MS_NODEV, "size=64M,mode=0755");

    snprintf(path, sizeof(path), "%s/run/lock", g_rootfs);    mkdir_p(path, 01777); chmod(path, 01777);
    snprintf(path, sizeof(path), "%s/run/user/0", g_rootfs);  mkdir_p(path, 0700);
    snprintf(path, sizeof(path), "%s/run/tmux", g_rootfs);    mkdir_p(path, 01777); chmod(path, 01777);
    snprintf(path, sizeof(path), "%s/run/marks", g_rootfs);   mkdir_p(path, 0755);
    mount(g_host_dir, path, NULL, MS_BIND | MS_REC, NULL);

    snprintf(path, sizeof(path), "%s/tmp", g_rootfs);
    mkdir_p(path, 01777);
    chmod(path, 01777);

    static const char *ro_dirs[] = {
        "/system", "/system_ext", "/product", "/vendor", "/odm", "/apex",
        "/linkerconfig", "/data/app", "/data/dalvik-cache",
        "/data/misc/apexdata/com.android.art/dalvik-cache"
    };
    for (size_t i = 0; i < sizeof(ro_dirs) / sizeof(ro_dirs[0]); i++) {
        bind_if_exists(ro_dirs[i], ro_dirs[i], true);
    }

    bind_if_exists("/storage", "/storage", false);
    bind_if_exists("/storage/emulated/0", "/sdcard", false);
    bind_if_exists("/storage/emulated/0", "/mnt/sdcard", false);

    umask(old_mask);
    return 0;
}

static int start_namespace_holder(void) {
    int sync_pipe[2];
    if (pipe2(sync_pipe, O_CLOEXEC) < 0) return -1;

    pid_t pid = fork();
    if (pid < 0) {
        close(sync_pipe[0]);
        close(sync_pipe[1]);
        return -1;
    }
    if (pid == 0) {
        close(sync_pipe[0]);
        int rc = setup_container_mounts();
        uint8_t msg = (rc == 0) ? 1 : 0;
        ssize_t unused = write(sync_pipe[1], &msg, 1);
        (void)unused;
        close(sync_pipe[1]);
        if (rc != 0) _exit(1);
        for (;;) pause();
    }

    close(sync_pipe[1]);
    uint8_t ok = 0;
    ssize_t n = read(sync_pipe[0], &ok, 1);
    close(sync_pipe[0]);
    if (n != 1 || ok != 1) {
        kill(pid, SIGKILL);
        waitpid(pid, NULL, 0);
        return -1;
    }

    char ns_path[128];
    snprintf(ns_path, sizeof(ns_path), "/proc/%d/ns/mnt", pid);
    g_mnt_ns_fd = open(ns_path, O_RDONLY | O_CLOEXEC);
    if (g_mnt_ns_fd < 0) {
        kill(pid, SIGKILL);
        waitpid(pid, NULL, 0);
        return -1;
    }
    g_holder_pid = pid;
    return 0;
}

static int spawn_container_session(uint16_t cols, uint16_t rows, const char *title) {
    int slot = -1;
    for (int i = 0; i < MAX_SESSIONS; i++) {
        if (!g_sessions[i].active) { slot = i; break; }
    }
    if (slot < 0) return -1;

    int sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) < 0) return -1;

    const char *saved_bootcp = getenv("BOOTCLASSPATH");
    const char *saved_dex2oat = getenv("DEX2OATBOOTCLASSPATH");
    char *bootcp_copy = saved_bootcp ? strdup(saved_bootcp) : NULL;
    char *dex2oat_copy = saved_dex2oat ? strdup(saved_dex2oat) : NULL;

    pid_t pid = fork();
    if (pid < 0) {
        close(sv[0]); close(sv[1]);
        free(bootcp_copy); free(dex2oat_copy);
        return -1;
    }

    if (pid == 0) {
        close(sv[0]);
        if (setns(g_mnt_ns_fd, CLONE_NEWNS) < 0) _exit(120);
        if (chroot(g_rootfs) < 0) _exit(121);
        if (chdir("/") < 0) _exit(122);
        setsid();

        int master = open("/dev/pts/ptmx", O_RDWR | O_NOCTTY);
        if (master < 0) _exit(123);
        if (grantpt(master) < 0 || unlockpt(master) < 0) _exit(124);

        char pts_name[64];
        if (ptsname_r(master, pts_name, sizeof(pts_name)) != 0) _exit(125);

        struct winsize ws = { .ws_row = rows ? rows : 24, .ws_col = cols ? cols : 80, .ws_xpixel = 0, .ws_ypixel = 0 };
        ioctl(master, TIOCSWINSZ, &ws);

        if (send_fd(sv[1], master) < 0) _exit(126);
        close(sv[1]);

        int slave = open(pts_name, O_RDWR);
        if (slave < 0) _exit(127);
        ioctl(slave, TIOCSCTTY, 0);
        close(master);

        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) close(slave);

        apply_android_groups();
        set_clean_container_env(bootcp_copy, dex2oat_copy);
        if (chdir("/root") < 0) chdir("/");

        if (access("/bin/bash", X_OK) == 0) {
            execl("/bin/bash", "bash", "-l", (char *)NULL);
        }
        execl("/bin/sh", "sh", "-l", (char *)NULL);
        _exit(127);
    }

    free(bootcp_copy);
    free(dex2oat_copy);
    close(sv[1]);

    int master_fd = recv_fd(sv[0]);
    close(sv[0]);
    if (master_fd < 0) {
        kill(pid, SIGKILL);
        waitpid(pid, NULL, 0);
        return -1;
    }

    int flags = fcntl(master_fd, F_GETFL, 0);
    if (flags >= 0) fcntl(master_fd, F_SETFL, flags | O_NONBLOCK);
    fcntl(master_fd, F_SETFD, FD_CLOEXEC);

    marks_session_t *s = &g_sessions[slot];
    memset(s, 0, sizeof(*s));
    s->active = true;
    s->id = g_next_session_id++;
    s->pid = pid;
    s->pty_master = master_fd;
    s->cols = cols ? cols : 80;
    s->rows = rows ? rows : 24;
    snprintf(s->title, sizeof(s->title), "%s", (title && *title) ? title : "bash");
    s->ring = calloc(1, RING_BUF_SIZE);
    s->alive = true;
    s->client_fd = -1;
    return s->id;
}

static void send_host_exit(int sock_fd, int status) {
    int rc = 127;
    if (WIFEXITED(status)) rc = WEXITSTATUS(status);
    else if (WIFSIGNALED(status)) rc = 128 + WTERMSIG(status);
    int32_t net_rc = (int32_t)htonl((uint32_t)rc);
    marks_send_frame(sock_fd, MARKS_FRAME_EXIT, &net_rc, 4);
}

static void handle_host_exec_worker(int sock_fd) {
    uint8_t ftype = 0;
    uint32_t flen = 0;
    if (marks_recv_frame_hdr(sock_fd, &ftype, &flen) != 0) _exit(1);
    if ((ftype != MARKS_FRAME_EXEC_PIPE && ftype != MARKS_FRAME_EXEC_PTY) ||
        flen < 4 || flen > MARKS_MAX_FRAME_PAYLOAD) {
        _exit(1);
    }

    uint8_t *payload = malloc(flen + 1);
    if (!payload) _exit(1);
    if (marks_read_all(sock_fd, payload, flen) != 0) _exit(1);
    payload[flen] = '\0';

    size_t off = 0;
    bool use_pty = (ftype == MARKS_FRAME_EXEC_PTY);
    uint16_t cols = 80, rows = 24;
    if (use_pty) {
        if (flen < 8) _exit(1);
        uint16_t nc, nr;
        memcpy(&nc, payload, 2);
        memcpy(&nr, payload + 2, 2);
        cols = ntohs(nc);
        rows = ntohs(nr);
        off = 4;
    }

    uint32_t nargc = 0;
    memcpy(&nargc, payload + off, 4);
    off += 4;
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

    if (use_pty) {
        int master = open("/dev/ptmx", O_RDWR | O_NOCTTY);
        if (master < 0 || grantpt(master) < 0 || unlockpt(master) < 0) _exit(127);
        char pts_name[64];
        if (ptsname_r(master, pts_name, sizeof(pts_name)) != 0) _exit(127);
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
            dup2(slave, STDIN_FILENO);
            dup2(slave, STDOUT_FILENO);
            dup2(slave, STDERR_FILENO);
            if (slave > 2) close(slave);
            apply_android_groups();
            unsetenv("LD_PRELOAD");
            unsetenv("LD_LIBRARY_PATH");
            setenv("PATH", "/system/bin:/system/xbin:/sbin:/vendor/bin", 1);
            execvp(argv[0], argv);
            _exit(127);
        }

        int fl = fcntl(master, F_GETFL, 0);
        if (fl >= 0) fcntl(master, F_SETFL, fl | O_NONBLOCK);
        bool sock_open = true;
        uint8_t buf[16384];
        while (master >= 0) {
            struct pollfd pfds[2];
            pfds[0].fd = master;
            pfds[0].events = POLLIN;
            pfds[0].revents = 0;
            pfds[1].fd = sock_open ? sock_fd : -1;
            pfds[1].events = POLLIN;
            pfds[1].revents = 0;
            if (poll(pfds, 2, -1) < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
                ssize_t n = read(master, buf, sizeof(buf));
                if (n > 0) {
                    if (marks_send_frame(sock_fd, MARKS_FRAME_STDOUT, buf, (uint32_t)n) < 0) break;
                } else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                    close(master);
                    master = -1;
                }
            }
            if (sock_open && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
                uint8_t ft = 0; uint32_t fl2 = 0;
                if (marks_recv_frame_hdr(sock_fd, &ft, &fl2) != 0 || fl2 > MARKS_MAX_FRAME_PAYLOAD) {
                    sock_open = false;
                    kill(cpid, SIGHUP);
                    break;
                }
                uint8_t *fb = fl2 ? malloc(fl2) : NULL;
                if (fl2 && (!fb || marks_read_all(sock_fd, fb, fl2) != 0)) {
                    free(fb);
                    sock_open = false;
                    break;
                }
                if (ft == MARKS_FRAME_STDIN) {
                    if (fl2 > 0) marks_write_all(master, fb, fl2);
                } else if (ft == MARKS_FRAME_WINCH && fl2 >= 4) {
                    uint16_t nc, nr;
                    memcpy(&nc, fb, 2); memcpy(&nr, fb + 2, 2);
                    struct winsize nws = { .ws_row = ntohs(nr), .ws_col = ntohs(nc) };
                    ioctl(master, TIOCSWINSZ, &nws);
                }
                free(fb);
            }
        }
        int st = 0;
        waitpid(cpid, &st, 0);
        send_host_exit(sock_fd, st);
        _exit(0);
    } else {
        int in_p[2], out_p[2], err_p[2];
        if (pipe2(in_p, O_CLOEXEC) < 0 || pipe2(out_p, O_CLOEXEC) < 0 || pipe2(err_p, O_CLOEXEC) < 0) _exit(127);

        pid_t cpid = fork();
        if (cpid == 0) {
            close(sock_fd);
            close(in_p[1]); close(out_p[0]); close(err_p[0]);
            dup2(in_p[0], STDIN_FILENO);
            dup2(out_p[1], STDOUT_FILENO);
            dup2(err_p[1], STDERR_FILENO);
            close(in_p[0]); close(out_p[1]); close(err_p[1]);
            apply_android_groups();
            unsetenv("LD_PRELOAD");
            unsetenv("LD_LIBRARY_PATH");
            setenv("PATH", "/system/bin:/system/xbin:/sbin:/vendor/bin", 1);
            execvp(argv[0], argv);
            _exit(127);
        }

        close(in_p[0]); close(out_p[1]); close(err_p[1]);
        int out_open = out_p[0], err_open = err_p[0], in_open = in_p[1];
        bool sock_open = true;
        uint8_t buf[16384];

        while (out_open >= 0 || err_open >= 0) {
            struct pollfd pfds[3];
            pfds[0].fd = out_open; pfds[0].events = POLLIN; pfds[0].revents = 0;
            pfds[1].fd = err_open; pfds[1].events = POLLIN; pfds[1].revents = 0;
            pfds[2].fd = (sock_open && in_open >= 0) ? sock_fd : -1;
            pfds[2].events = POLLIN; pfds[2].revents = 0;
            if (poll(pfds, 3, -1) < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (out_open >= 0 && (pfds[0].revents & (POLLIN | POLLHUP | POLLERR))) {
                ssize_t n = read(out_open, buf, sizeof(buf));
                if (n > 0) marks_send_frame(sock_fd, MARKS_FRAME_STDOUT, buf, (uint32_t)n);
                else if (n == 0 || (n < 0 && errno != EINTR)) { close(out_open); out_open = -1; }
            }
            if (err_open >= 0 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
                ssize_t n = read(err_open, buf, sizeof(buf));
                if (n > 0) marks_send_frame(sock_fd, MARKS_FRAME_STDERR, buf, (uint32_t)n);
                else if (n == 0 || (n < 0 && errno != EINTR)) { close(err_open); err_open = -1; }
            }
            if (sock_open && in_open >= 0 && (pfds[2].revents & (POLLIN | POLLHUP | POLLERR))) {
                uint8_t ft = 0; uint32_t fl2 = 0;
                if (marks_recv_frame_hdr(sock_fd, &ft, &fl2) != 0 || fl2 > MARKS_MAX_FRAME_PAYLOAD) {
                    close(in_open); in_open = -1; sock_open = false;
                } else {
                    uint8_t *fb = fl2 ? malloc(fl2) : NULL;
                    if (fl2 && (!fb || marks_read_all(sock_fd, fb, fl2) != 0)) {
                        free(fb); close(in_open); in_open = -1; sock_open = false;
                    } else if (ft == MARKS_FRAME_STDIN) {
                        if (fl2 == 0) { close(in_open); in_open = -1; }
                        else marks_write_all(in_open, fb, fl2);
                    }
                    free(fb);
                }
            }
        }
        if (in_open >= 0) close(in_open);
        int st = 0;
        waitpid(cpid, &st, 0);
        send_host_exit(sock_fd, st);
        _exit(0);
    }
}

static marks_session_t *find_session_by_id(int id) {
    for (int i = 0; i < MAX_SESSIONS; i++) {
        if (g_sessions[i].active && g_sessions[i].id == id) return &g_sessions[i];
    }
    return NULL;
}

static bool verify_peer_cred(int fd) {
    struct ucred cred;
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) < 0) return false;
    if (cred.uid == 0) return true;
    if (g_app_uid != (uid_t)-1 && cred.uid == g_app_uid) return true;
    return false;
}

static int read_line_fd(int fd, char *buf, size_t max_len) {
    size_t off = 0;
    while (off + 1 < max_len) {
        char c = 0;
        ssize_t n = read(fd, &c, 1);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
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

static void handle_rootd_client(int cfd) {
    char line[8192];
    if (read_line_fd(cfd, line, sizeof(line)) < 0) {
        close(cfd);
        return;
    }

    if (strcmp(line, "PING") == 0) {
        marks_write_all(cfd, "PONG\n", 5);
        close(cfd);
        return;
    }

    if (strcmp(line, "LIST") == 0) {
        for (int i = 0; i < MAX_SESSIONS; i++) {
            marks_session_t *s = &g_sessions[i];
            if (!s->active) continue;
            char row[512];
            int n = snprintf(row, sizeof(row), "SESSION %d %d %u %u %d %d %s\n",
                             s->id, (int)s->pid, s->cols, s->rows,
                             s->alive ? 1 : 0, s->exit_code, s->title);
            if (n > 0) marks_write_all(cfd, row, (size_t)n);
        }
        marks_write_all(cfd, "END\n", 4);
        close(cfd);
        return;
    }

    if (strncmp(line, "NEW ", 4) == 0) {
        unsigned cols = 80, rows = 24;
        char title[128] = "bash";
        const char *p = line + 4;
        char *end1 = NULL, *end2 = NULL;
        cols = (unsigned)strtoul(p, &end1, 10);
        if (end1 && *end1 == ' ') {
            rows = (unsigned)strtoul(end1 + 1, &end2, 10);
            if (end2 && *end2 == ' ' && *(end2 + 1) != '\0') {
                snprintf(title, sizeof(title), "%s", end2 + 1);
            }
        }
        int id = spawn_container_session((uint16_t)cols, (uint16_t)rows, title);
        if (id < 0) {
            marks_write_all(cfd, "ERR spawn\n", 10);
        } else {
            char resp[64];
            int n = snprintf(resp, sizeof(resp), "OK %d\n", id);
            marks_write_all(cfd, resp, (size_t)n);
        }
        close(cfd);
        return;
    }

    if (strncmp(line, "ATTACH ", 7) == 0) {
        int id = 0; unsigned cols = 0, rows = 0;
        if (sscanf(line + 7, "%d %u %u", &id, &cols, &rows) < 1) {
            marks_write_all(cfd, "ERR args\n", 9);
            close(cfd);
            return;
        }
        marks_session_t *s = find_session_by_id(id);
        if (!s) {
            marks_write_all(cfd, "ERR not found\n", 14);
            close(cfd);
            return;
        }
        if (s->alive && s->pty_master >= 0 && cols > 0 && rows > 0) {
            s->cols = (uint16_t)cols;
            s->rows = (uint16_t)rows;
            struct winsize ws = { .ws_row = s->rows, .ws_col = s->cols };
            ioctl(s->pty_master, TIOCSWINSZ, &ws);
        }
        if (s->client_fd >= 0) {
            close(s->client_fd);
            s->client_fd = -1;
        }
        char hdr[64];
        int hn = snprintf(hdr, sizeof(hdr), "OK %zu\n", s->ring_len);
        if (marks_write_all(cfd, hdr, (size_t)hn) < 0 || ring_send_all(cfd, s) < 0) {
            close(cfd);
            return;
        }
        if (!s->alive) {
            close(cfd);
            return;
        }
        int sndbuf = 512 * 1024;
        int rcvbuf = 512 * 1024;
        setsockopt(cfd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
        setsockopt(cfd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));
        int fl = fcntl(cfd, F_GETFL, 0);
        if (fl >= 0) fcntl(cfd, F_SETFL, fl | O_NONBLOCK);
        s->client_fd = cfd;
        return;
    }

    if (strncmp(line, "RESIZE ", 7) == 0) {
        int id = 0; unsigned cols = 0, rows = 0, w_px = 0, h_px = 0;
        if (sscanf(line + 7, "%d %u %u %u %u", &id, &cols, &rows, &w_px, &h_px) >= 3) {
            marks_session_t *s = find_session_by_id(id);
            if (s && s->alive && s->pty_master >= 0 && cols > 0 && rows > 0) {
                s->cols = (uint16_t)cols;
                s->rows = (uint16_t)rows;
                struct winsize ws = {
                    .ws_row = (uint16_t)rows, .ws_col = (uint16_t)cols,
                    .ws_xpixel = (uint16_t)w_px, .ws_ypixel = (uint16_t)h_px
                };
                ioctl(s->pty_master, TIOCSWINSZ, &ws);
                marks_write_all(cfd, "OK\n", 3);
                close(cfd);
                return;
            }
        }
        marks_write_all(cfd, "ERR resize\n", 11);
        close(cfd);
        return;
    }

    if (strncmp(line, "KILL ", 5) == 0) {
        int id = atoi(line + 5);
        marks_session_t *s = find_session_by_id(id);
        if (!s) {
            marks_write_all(cfd, "ERR not found\n", 14);
            close(cfd);
            return;
        }
        if (s->pid > 0) {
            kill(-s->pid, SIGHUP);
            kill(s->pid, SIGKILL);
        }
        if (s->pty_master >= 0) close(s->pty_master);
        if (s->client_fd >= 0) close(s->client_fd);
        free(s->ring);
        memset(s, 0, sizeof(*s));
        s->pty_master = -1;
        s->client_fd = -1;
        marks_write_all(cfd, "OK\n", 3);
        close(cfd);
        return;
    }

    if (strncmp(line, "EXEC ", 5) == 0) {
        const char *cmd = line + 5;
        const char *saved_bootcp = getenv("BOOTCLASSPATH");
        const char *saved_dex2oat = getenv("DEX2OATBOOTCLASSPATH");
        char *bootcp_copy = saved_bootcp ? strdup(saved_bootcp) : NULL;
        char *dex2oat_copy = saved_dex2oat ? strdup(saved_dex2oat) : NULL;
        pid_t p = fork();
        if (p == 0) {
            if (setns(g_mnt_ns_fd, CLONE_NEWNS) < 0) _exit(120);
            if (chroot(g_rootfs) < 0) _exit(121);
            chdir("/root");
            dup2(cfd, STDOUT_FILENO);
            dup2(cfd, STDERR_FILENO);
            int dn = open("/dev/null", O_RDONLY);
            if (dn >= 0) { dup2(dn, STDIN_FILENO); close(dn); }
            close(cfd);
            apply_android_groups();
            set_clean_container_env(bootcp_copy, dex2oat_copy);
            if (access("/bin/bash", X_OK) == 0) {
                execl("/bin/bash", "bash", "-lc", cmd, (char *)NULL);
            }
            execl("/bin/sh", "sh", "-lc", cmd, (char *)NULL);
            _exit(127);
        }
        free(bootcp_copy);
        free(dex2oat_copy);
        close(cfd);
        return;
    }

    if (strncmp(line, "CLIP_SET ", 9) == 0) {
        size_t len = (size_t)strtoul(line + 9, NULL, 10);
        if (len > MAX_CLIP_SIZE) {
            marks_write_all(cfd, "ERR size\n", 9);
            close(cfd);
            return;
        }
        char *nb = len ? malloc(len) : NULL;
        if (len && (!nb || marks_read_all(cfd, nb, len) != 0)) {
            free(nb);
            close(cfd);
            return;
        }
        free(g_clip_buf);
        g_clip_buf = nb;
        g_clip_len = len;
        marks_write_all(cfd, "OK\n", 3);
        close(cfd);
        return;
    }

    if (strcmp(line, "CLIP_GET") == 0) {
        char hdr[64];
        int hn = snprintf(hdr, sizeof(hdr), "OK %zu\n", g_clip_len);
        marks_write_all(cfd, hdr, (size_t)hn);
        if (g_clip_len > 0 && g_clip_buf) marks_write_all(cfd, g_clip_buf, g_clip_len);
        close(cfd);
        return;
    }

    marks_write_all(cfd, "ERR unknown\n", 12);
    close(cfd);
}

static int create_unix_listener(const char *path, uid_t owner_uid, mode_t mode) {
    unlink(path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(addr.sun_path)) {
        close(fd);
        errno = ENAMETOOLONG;
        return -1;
    }
    strcpy(addr.sun_path, path);

    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        close(fd);
        return -1;
    }
    if (owner_uid != (uid_t)-1) {
        chown(path, owner_uid, owner_uid);
    }
    chmod(path, mode);

    if (listen(fd, 32) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static bool check_already_running(const char *sock_path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(sock_path) >= sizeof(addr.sun_path)) {
        close(fd);
        return false;
    }
    strcpy(addr.sun_path, sock_path);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        close(fd);
        return false;
    }
    marks_write_all(fd, "PING\n", 5);
    char buf[16] = {0};
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    bool ok = false;
    if (poll(&pfd, 1, 1000) > 0) {
        ssize_t n = read(fd, buf, sizeof(buf) - 1);
        if (n > 0 && strncmp(buf, "PONG", 4) == 0) ok = true;
    }
    close(fd);
    return ok;
}

static void reap_children(void) {
    int st = 0;
    pid_t p;
    while ((p = waitpid(-1, &st, WNOHANG)) > 0) {
        if (p == g_holder_pid) {
            g_terminate = 1;
            continue;
        }
        for (int i = 0; i < MAX_SESSIONS; i++) {
            marks_session_t *s = &g_sessions[i];
            if (s->active && s->pid == p) {
                s->alive = false;
                if (WIFEXITED(st)) s->exit_code = WEXITSTATUS(st);
                else if (WIFSIGNALED(st)) s->exit_code = 128 + WTERMSIG(st);
                if (s->pty_master >= 0) {
                    close(s->pty_master);
                    s->pty_master = -1;
                }
                if (s->client_fd >= 0) {
                    close(s->client_fd);
                    s->client_fd = -1;
                }
            }
        }
    }
}

static void daemonize_self(const char *log_path) {
    pid_t p1 = fork();
    if (p1 < 0) _exit(1);
    if (p1 > 0) _exit(0);
    if (setsid() < 0) _exit(1);
    pid_t p2 = fork();
    if (p2 < 0) _exit(1);
    if (p2 > 0) _exit(0);

    chdir("/");
    int dn = open("/dev/null", O_RDONLY);
    if (dn >= 0) {
        dup2(dn, STDIN_FILENO);
        if (dn > 2) close(dn);
    }
    int lf = open(log_path, O_WRONLY | O_CREAT | O_APPEND, 0600);
    if (lf >= 0) {
        dup2(lf, STDOUT_FILENO);
        dup2(lf, STDERR_FILENO);
        if (lf > 2) close(lf);
    }
}

static uint64_t parse_tar_octal(const uint8_t *p, size_t n) {
    uint64_t v = 0;
    size_t i = 0;
    while (i < n && (p[i] == ' ' || p[i] == '\0')) i++;
    while (i < n && p[i] >= '0' && p[i] <= '7') {
        v = (v << 3) | (uint64_t)(p[i] - '0');
        i++;
    }
    return v;
}

static bool sanitize_rel_path(const char *raw, char *out, size_t cap) {
    while (*raw == '.' && raw[1] == '/') raw += 2;
    while (*raw == '/') raw++;
    if (strcmp(raw, ".") == 0 || *raw == '\0') {
        snprintf(out, cap, ".");
        return true;
    }
    const char *s = raw;
    while (*s) {
        if (s[0] == '.' && s[1] == '.' && (s[2] == '/' || s[2] == '\0')) return false;
        const char *slash = strchr(s, '/');
        if (!slash) break;
        s = slash + 1;
    }
    snprintf(out, cap, "%s", raw);
    size_t l = strlen(out);
    while (l > 1 && out[l - 1] == '/') out[--l] = '\0';
    return true;
}

static void ensure_parent_dir(const char *path) {
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s", path);
    char *slash = strrchr(tmp, '/');
    if (slash && slash != tmp) {
        *slash = '\0';
        mkdir_p(tmp, 0755);
    }
}

static int extract_tar_cmd(const char *tar_src, const char *dest_dir) {
    int in_fd = (strcmp(tar_src, "-") == 0) ? STDIN_FILENO : open(tar_src, O_RDONLY | O_CLOEXEC);
    if (in_fd < 0) {
        fprintf(stderr, "extract-tar: open %s: %s\n", tar_src, strerror(errno));
        return 1;
    }
    if (mkdir_p(dest_dir, 0755) < 0) {
        fprintf(stderr, "extract-tar: mkdir %s: %s\n", dest_dir, strerror(errno));
        if (in_fd != STDIN_FILENO) close(in_fd);
        return 1;
    }

    char *pax_path = NULL, *pax_link = NULL;
    char *gnu_name = NULL, *gnu_link = NULL;
    uint8_t blk[512];
    int rc = 0;

    while (1) {
        int r = marks_read_all(in_fd, blk, 512);
        if (r == 1) break;
        if (r < 0) { rc = 1; break; }

        bool zero = true;
        for (int i = 0; i < 512; i++) {
            if (blk[i] != 0) { zero = false; break; }
        }
        if (zero) break;

        uint8_t type = blk[156];
        uint64_t size = parse_tar_octal(blk + 124, 12);
        mode_t mode = (mode_t)parse_tar_octal(blk + 100, 8) & 07777;
        uid_t uid = (uid_t)parse_tar_octal(blk + 108, 8);
        gid_t gid = (gid_t)parse_tar_octal(blk + 116, 8);

        if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
            char *meta = malloc((size_t)size + 1);
            if (!meta || (size > 0 && marks_read_all(in_fd, meta, (size_t)size) != 0)) {
                free(meta); rc = 1; break;
            }
            meta[size] = '\0';
            size_t pad = (512 - (size % 512)) % 512;
            uint8_t pbuf[512];
            if (pad > 0 && marks_read_all(in_fd, pbuf, pad) != 0) { free(meta); rc = 1; break; }
            if (type == 'L') { free(gnu_name); gnu_name = meta; }
            else if (type == 'K') { free(gnu_link); gnu_link = meta; }
            else if (type == 'x') {
                char *p = meta;
                while (*p) {
                    char *nl = strchr(p, '\n');
                    if (nl) *nl = '\0';
                    char *eq = strchr(p, '=');
                    if (eq) {
                        *eq = '\0';
                        char *sp = strchr(p, ' ');
                        const char *k = sp ? sp + 1 : p;
                        if (strcmp(k, "path") == 0) { free(pax_path); pax_path = strdup(eq + 1); }
                        else if (strcmp(k, "linkpath") == 0) { free(pax_link); pax_link = strdup(eq + 1); }
                    }
                    if (!nl) break;
                    p = nl + 1;
                }
                free(meta);
            } else {
                free(meta);
            }
            continue;
        }

        char name_buf[PATH_MAX];
        if (pax_path) {
            snprintf(name_buf, sizeof(name_buf), "%s", pax_path);
        } else if (gnu_name) {
            snprintf(name_buf, sizeof(name_buf), "%s", gnu_name);
        } else {
            char npart[101], ppart[156];
            memcpy(npart, blk, 100); npart[100] = '\0';
            memcpy(ppart, blk + 345, 155); ppart[155] = '\0';
            if (ppart[0]) snprintf(name_buf, sizeof(name_buf), "%s/%s", ppart, npart);
            else snprintf(name_buf, sizeof(name_buf), "%s", npart);
        }

        char link_buf[PATH_MAX];
        if (pax_link) {
            snprintf(link_buf, sizeof(link_buf), "%s", pax_link);
        } else if (gnu_link) {
            snprintf(link_buf, sizeof(link_buf), "%s", gnu_link);
        } else {
            memcpy(link_buf, blk + 157, 100);
            link_buf[100] = '\0';
        }
        free(pax_path); pax_path = NULL;
        free(pax_link); pax_link = NULL;
        free(gnu_name); gnu_name = NULL;
        free(gnu_link); gnu_link = NULL;

        char rel[PATH_MAX], full[PATH_MAX];
        if (!sanitize_rel_path(name_buf, rel, sizeof(rel))) {
            rc = 1; break;
        }
        if (strcmp(rel, ".") == 0) snprintf(full, sizeof(full), "%s", dest_dir);
        else snprintf(full, sizeof(full), "%s/%s", dest_dir, rel);

        if (type == '5') {
            mkdir_p(full, 0755);
            lchown(full, uid, gid);
            chmod(full, mode);
        } else if (type == '2') {
            ensure_parent_dir(full);
            unlink(full);
            if (symlink(link_buf, full) == 0) lchown(full, uid, gid);
        } else if (type == '1') {
            char lrel[PATH_MAX], lfull[PATH_MAX];
            if (sanitize_rel_path(link_buf, lrel, sizeof(lrel))) {
                snprintf(lfull, sizeof(lfull), "%s/%s", dest_dir, lrel);
                ensure_parent_dir(full);
                unlink(full);
                link(lfull, full);
            }
        } else if (type == '0' || type == '\0') {
            ensure_parent_dir(full);
            unlink(full);
            int ofd = open(full, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
            if (ofd < 0) { rc = 1; break; }
            uint64_t rem = size;
            uint8_t fbuf[32768];
            while (rem > 0) {
                size_t chunk = rem > sizeof(fbuf) ? sizeof(fbuf) : (size_t)rem;
                if (marks_read_all(in_fd, fbuf, chunk) != 0 || marks_write_all(ofd, fbuf, chunk) < 0) {
                    rc = 1; break;
                }
                rem -= chunk;
            }
            fchown(ofd, uid, gid);
            fchmod(ofd, mode);
            close(ofd);
            if (rc != 0) break;
        }

        if (type != '5' && type != '2' && type != '1' && type != '0' && type != '\0' && size > 0) {
            uint64_t rem = size;
            uint8_t skip[4096];
            while (rem > 0) {
                size_t chunk = rem > sizeof(skip) ? sizeof(skip) : (size_t)rem;
                if (marks_read_all(in_fd, skip, chunk) != 0) { rc = 1; break; }
                rem -= chunk;
            }
            if (rc != 0) break;
        }
        size_t pad = (512 - (size % 512)) % 512;
        uint8_t pbuf[512];
        if (pad > 0 && marks_read_all(in_fd, pbuf, pad) != 0) { rc = 1; break; }
    }

    free(pax_path); free(pax_link); free(gnu_name); free(gnu_link);
    if (in_fd != STDIN_FILENO) close(in_fd);
    return rc;
}

int main(int argc, char **argv) {
    if (argc >= 4 && strcmp(argv[1], "--extract-tar") == 0) {
        return extract_tar_cmd(argv[2], argv[3]);
    }
    bool foreground = false;
    const char *files_dir = NULL;
    long explicit_uid = -1;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--foreground") == 0) {
            foreground = true;
        } else if (strcmp(argv[i], "--files-dir") == 0 && i + 1 < argc) {
            files_dir = argv[++i];
        } else if (strcmp(argv[i], "--app-uid") == 0 && i + 1 < argc) {
            explicit_uid = strtol(argv[++i], NULL, 10);
        } else if (!files_dir) {
            files_dir = argv[i];
        } else if (explicit_uid < 0) {
            explicit_uid = strtol(argv[i], NULL, 10);
        }
    }

    if (!files_dir || !*files_dir) {
        fprintf(stderr, "Usage: %s [--foreground] <files_dir> [app_uid]\n", argv[0]);
        return 2;
    }

    snprintf(g_files_dir, sizeof(g_files_dir), "%s", files_dir);
    snprintf(g_rootfs, sizeof(g_rootfs), "%s/rootfs", g_files_dir);
    snprintf(g_run_dir, sizeof(g_run_dir), "%s/run", g_files_dir);
    snprintf(g_host_dir, sizeof(g_host_dir), "%s/run/host", g_files_dir);
    snprintf(g_rootd_sock, sizeof(g_rootd_sock), "%s/run/rootd.sock", g_files_dir);
    snprintf(g_host_sock, sizeof(g_host_sock), "%s/run/host/host-exec.sock", g_files_dir);
    snprintf(g_pid_file, sizeof(g_pid_file), "%s/run/rootd.pid", g_files_dir);

    if (explicit_uid >= 0) {
        g_app_uid = (uid_t)explicit_uid;
    } else {
        struct stat dst;
        if (stat(g_files_dir, &dst) == 0 && dst.st_uid != 0) {
            g_app_uid = dst.st_uid;
        }
    }

    mkdir_p(g_run_dir, 0750);
    if (g_app_uid != (uid_t)-1) chown(g_run_dir, 0, g_app_uid);
    chmod(g_run_dir, 0750);

    mkdir_p(g_host_dir, 0700);
    chown(g_host_dir, 0, 0);
    chmod(g_host_dir, 0700);

    if (check_already_running(g_rootd_sock)) {
        return 0;
    }

    char log_path[PATH_MAX];
    snprintf(log_path, sizeof(log_path), "%s/rootd.log", g_run_dir);
    if (!foreground) {
        daemonize_self(log_path);
    }

    char pid_str[32];
    snprintf(pid_str, sizeof(pid_str), "%d\n", (int)getpid());
    int pf = open(g_pid_file, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (pf >= 0) {
        marks_write_all(pf, pid_str, strlen(pid_str));
        close(pf);
    }

    write_str_file("/sys/fs/cgroup/cgroup.procs", pid_str);
    write_str_file("/proc/self/oom_score_adj", "-900\n");

    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa_chld = {0};
    sa_chld.sa_handler = on_sigchld;
    sa_chld.sa_flags = SA_RESTART;
    sigaction(SIGCHLD, &sa_chld, NULL);

    struct sigaction sa_term = {0};
    sa_term.sa_handler = on_sigterm;
    sigaction(SIGTERM, &sa_term, NULL);
    sigaction(SIGINT, &sa_term, NULL);

    for (int i = 0; i < MAX_SESSIONS; i++) {
        g_sessions[i].pty_master = -1;
        g_sessions[i].client_fd = -1;
    }

    if (start_namespace_holder() < 0) {
        fprintf(stderr, "marks_rootd: start_namespace_holder failed: %s\n", strerror(errno));
        return 1;
    }

    char clip_sock[PATH_MAX];
    snprintf(clip_sock, sizeof(clip_sock), "%s/clip.sock", g_host_dir);

    int rootd_fd = create_unix_listener(g_rootd_sock, g_app_uid, 0600);
    int host_fd = create_unix_listener(g_host_sock, 0, 0600);
    int clip_fd = create_unix_listener(clip_sock, 0, 0600);
    if (rootd_fd < 0 || host_fd < 0 || clip_fd < 0) {
        fprintf(stderr, "marks_rootd: failed to bind sockets: %s\n", strerror(errno));
        return 1;
    }

    while (!g_terminate) {
        if (g_sigchld) {
            g_sigchld = 0;
            reap_children();
        }

        struct pollfd pfds[3 + MAX_SESSIONS * 2];
        int pfd_sess[3 + MAX_SESSIONS * 2];
        bool pfd_is_pty[3 + MAX_SESSIONS * 2];
        int nfds = 0;

        pfds[nfds].fd = rootd_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0;
        pfd_sess[nfds] = -1; pfd_is_pty[nfds] = false; nfds++;

        pfds[nfds].fd = host_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0;
        pfd_sess[nfds] = -1; pfd_is_pty[nfds] = false; nfds++;

        pfds[nfds].fd = clip_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0;
        pfd_sess[nfds] = -1; pfd_is_pty[nfds] = false; nfds++;

        for (int i = 0; i < MAX_SESSIONS; i++) {
            if (!g_sessions[i].active) continue;
            if (g_sessions[i].pty_master >= 0) {
                pfds[nfds].fd = g_sessions[i].pty_master;
                pfds[nfds].events = POLLIN;
                pfds[nfds].revents = 0;
                pfd_sess[nfds] = i;
                pfd_is_pty[nfds] = true;
                nfds++;
            }
            if (g_sessions[i].client_fd >= 0) {
                pfds[nfds].fd = g_sessions[i].client_fd;
                pfds[nfds].events = POLLIN;
                pfds[nfds].revents = 0;
                pfd_sess[nfds] = i;
                pfd_is_pty[nfds] = false;
                nfds++;
            }
        }

        int prc = poll(pfds, (nfds_t)nfds, 1000);
        if (prc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (prc == 0) continue;

        if (pfds[0].revents & POLLIN) {
            int cfd = accept4(rootd_fd, NULL, NULL, SOCK_CLOEXEC);
            if (cfd >= 0) {
                if (verify_peer_cred(cfd)) handle_rootd_client(cfd);
                else close(cfd);
            }
        }
        if (pfds[1].revents & POLLIN) {
            int cfd = accept4(host_fd, NULL, NULL, SOCK_CLOEXEC);
            if (cfd >= 0) {
                if (verify_peer_cred(cfd)) {
                    pid_t w = fork();
                    if (w == 0) {
                        close(rootd_fd); close(host_fd); close(clip_fd);
                        handle_host_exec_worker(cfd);
                        _exit(0);
                    }
                }
                close(cfd);
            }
        }
        if (pfds[2].revents & POLLIN) {
            int cfd = accept4(clip_fd, NULL, NULL, SOCK_CLOEXEC);
            if (cfd >= 0) {
                if (verify_peer_cred(cfd)) handle_rootd_client(cfd);
                else close(cfd);
            }
        }

        for (int j = 3; j < nfds; j++) {
            int si = pfd_sess[j];
            if (si < 0 || !g_sessions[si].active) continue;
            marks_session_t *s = &g_sessions[si];
            if (pfd_is_pty[j] && (pfds[j].revents & (POLLIN | POLLHUP | POLLERR))) {
                uint8_t buf[16384];
                ssize_t n = read(s->pty_master, buf, sizeof(buf));
                if (n > 0) {
                    ring_append(s, buf, (size_t)n);
                    if (s->client_fd >= 0) {
                        if (marks_write_all(s->client_fd, buf, (size_t)n) < 0) {
                            close(s->client_fd);
                            s->client_fd = -1;
                        }
                    }
                } else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                    close(s->pty_master);
                    s->pty_master = -1;
                    if (s->client_fd >= 0) {
                        close(s->client_fd);
                        s->client_fd = -1;
                    }
                }
            } else if (!pfd_is_pty[j] && (pfds[j].revents & (POLLIN | POLLHUP | POLLERR))) {
                uint8_t buf[16384];
                ssize_t n = read(s->client_fd, buf, sizeof(buf));
                if (n > 0 && s->pty_master >= 0) {
                    marks_write_all(s->pty_master, buf, (size_t)n);
                } else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                    close(s->client_fd);
                    s->client_fd = -1;
                }
            }
        }
    }

    if (g_holder_pid > 0) kill(g_holder_pid, SIGKILL);
    close(rootd_fd);
    close(host_fd);
    close(clip_fd);
    unlink(g_rootd_sock);
    unlink(g_host_sock);
    unlink(clip_sock);
    unlink(g_pid_file);
    return 0;
}
