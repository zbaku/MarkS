// marks_rootd: Modular root container control-plane daemon.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "rootd_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

char g_files_dir[PATH_MAX];
char g_rootfs[PATH_MAX];
char g_persist_dir[PATH_MAX];
char g_run_dir[PATH_MAX];
char g_host_dir[PATH_MAX];
char g_bridge_dir[PATH_MAX];
char g_net_dir[PATH_MAX];
char g_shared_dir[PATH_MAX];
char g_sessions_dir[PATH_MAX];
char g_rootd_sock[PATH_MAX];
char g_host_sock[PATH_MAX];
char g_pid_file[PATH_MAX];
char g_audit_log[PATH_MAX];
uid_t g_app_uid = (uid_t)-1;
int g_mnt_ns_fd = -1;
pid_t g_holder_pid = -1;
volatile int g_terminate = 0;
volatile int g_sigchld = 0;

#define ROOTD_MAX_HOSTEXEC_WORKERS 32
static pid_t g_hostexec_pids[ROOTD_MAX_HOSTEXEC_WORKERS];
static int g_hostexec_active = 0;

static void track_hostexec_pid(pid_t pid) {
    for (int i = 0; i < ROOTD_MAX_HOSTEXEC_WORKERS; i++) {
        if (g_hostexec_pids[i] <= 0) {
            g_hostexec_pids[i] = pid;
            g_hostexec_active++;
            return;
        }
    }
}

static void reap_child_pid(pid_t pid) {
    for (int i = 0; i < ROOTD_MAX_HOSTEXEC_WORKERS; i++) {
        if (g_hostexec_pids[i] == pid) {
            g_hostexec_pids[i] = 0;
            if (g_hostexec_active > 0) g_hostexec_active--;
            return;
        }
    }
}

static void on_sigchld(int sig) { (void)sig; g_sigchld = 1; }
static void on_sigterm(int sig) { (void)sig; g_terminate = 1; }

static void handle_rootd_client(int cfd) {
    char line[8192];
    if (rootd_read_line_fd(cfd, line, sizeof(line)) < 0) { close(cfd); return; }

    if (strcmp(line, "PING") == 0) {
        marks_write_all(cfd, "PONG\n", 5);
    } else if (strcmp(line, "VERSION") == 0) {
        char resp[32];
        int n = snprintf(resp, sizeof(resp), "VERSION %u\n", MARKS_PROTO_VERSION);
        marks_write_all(cfd, resp, (size_t)n);
    } else if (strcmp(line, "HEALTH") == 0) {
        rootd_sessions_refresh_all();
        int total = 0, alive = 0;
        for (int i = 0; i < ROOTD_MAX_SESSIONS; i++) {
            if (g_sessions[i].active) { total++; if (g_sessions[i].alive) alive++; }
        }
        char resp[256];
        int n = snprintf(resp, sizeof(resp),
            "OK {\"proto\":%u,\"pid\":%d,\"holderPid\":%d,\"sessions\":%d,\"alive\":%d,\"nsOk\":%s}\n",
            MARKS_PROTO_VERSION, (int)getpid(), (int)g_holder_pid, total, alive,
            (g_mnt_ns_fd >= 0) ? "true" : "false");
        marks_write_all(cfd, resp, (size_t)n);
    } else if (strcmp(line, "LIST") == 0) {
        rootd_sessions_refresh_all();
        for (int i = 0; i < ROOTD_MAX_SESSIONS; i++) {
            rootd_session_ref_t *s = &g_sessions[i];
            if (!s->active) continue;
            char row[512];
            int n = snprintf(row, sizeof(row), "SESSION %d %s %d %u %u %d %d %d %llu %s\n",
                s->id, s->uuid, (int)s->shell_pid, s->cols, s->rows, s->alive ? 1 : 0,
                s->exit_code, s->exit_sig, (unsigned long long)s->byte_seq, s->title);
            if (n > 0) marks_write_all(cfd, row, (size_t)n);
        }
        marks_write_all(cfd, "END\n", 4);
    } else if (strncmp(line, "NEW ", 4) == 0) {
        unsigned cols = 80, rows = 24;
        char title[128] = "bash";
        char *e1 = NULL, *e2 = NULL;
        cols = (unsigned)strtoul(line + 4, &e1, 10);
        if (e1 && *e1 == ' ') {
            rows = (unsigned)strtoul(e1 + 1, &e2, 10);
            if (e2 && *e2 == ' ' && *(e2 + 1)) snprintf(title, sizeof(title), "%s", e2 + 1);
        }
        char uuid[40] = {0};
        int id = rootd_session_spawn((uint16_t)cols, (uint16_t)rows, title, uuid, sizeof(uuid));
        if (id < 0) marks_write_all(cfd, "ERR spawn\n", 10);
        else {
            char resp[96];
            int n = snprintf(resp, sizeof(resp), "OK %d %s\n", id, uuid);
            marks_write_all(cfd, resp, (size_t)n);
        }
    } else if (strncmp(line, "ATTACH ", 7) == 0) {
        int id = 0; unsigned cols = 0, rows = 0; unsigned long long from_seq = 0;
        int cnt = sscanf(line + 7, "%d %u %u %llu", &id, &cols, &rows, &from_seq);
        if (cnt < 1 || rootd_session_attach(id, cfd, (uint16_t)cols, (uint16_t)rows,
                                            (uint64_t)from_seq, cnt >= 4) < 0) {
            marks_write_all(cfd, "ERR attach\n", 11);
        }
    } else if (strncmp(line, "RESIZE ", 7) == 0) {
        int id = 0; unsigned cols = 0, rows = 0, wpx = 0, hpx = 0;
        if (sscanf(line + 7, "%d %u %u %u %u", &id, &cols, &rows, &wpx, &hpx) >= 3 &&
            rootd_session_resize(id, (uint16_t)cols, (uint16_t)rows, (uint16_t)wpx, (uint16_t)hpx) == 0) {
            marks_write_all(cfd, "OK\n", 3);
        } else {
            marks_write_all(cfd, "ERR resize\n", 11);
        }
    } else if (strncmp(line, "FGINFO ", 7) == 0) {
        char resp[PATH_MAX + 300];
        if (rootd_session_fginfo(atoi(line + 7), resp, sizeof(resp)) == 0) {
            marks_write_all(cfd, resp, strlen(resp));
            marks_write_all(cfd, "\n", 1);
        } else {
            marks_write_all(cfd, "ERR fginfo\n", 11);
        }
    } else if (strncmp(line, "KILL ", 5) == 0) {
        if (rootd_session_kill(atoi(line + 5)) == 0) marks_write_all(cfd, "OK\n", 3);
        else marks_write_all(cfd, "ERR not found\n", 14);
    } else if (strcmp(line, "KILL_ALL") == 0) {
        rootd_session_kill_all();
        marks_write_all(cfd, "OK\n", 3);
    } else if (strcmp(line, "SHUTDOWN") == 0) {
        marks_write_all(cfd, "OK\n", 3);
        g_terminate = 1;
    } else if (strncmp(line, "EXEC ", 5) == 0) {
        const char *cmd = line + 5;
        pid_t p = fork();
        if (p == 0) {
            rootd_set_socket_timeouts(cfd, 0, 0);
            if (setns(g_mnt_ns_fd, CLONE_NEWNS) < 0) _exit(120);
            if (chroot(g_rootfs) < 0) _exit(121);
            (void)chdir("/root");
            dup2(cfd, STDOUT_FILENO); dup2(cfd, STDERR_FILENO);
            int dn = open("/dev/null", O_RDONLY);
            if (dn >= 0) { dup2(dn, STDIN_FILENO); close(dn); }
            close(cfd);
            rootd_apply_android_groups();
            rootd_set_clean_env();
            if (access("/bin/bash", X_OK) == 0) execl("/bin/bash", "bash", "-lc", cmd, (char *)NULL);
            execl("/bin/sh", "sh", "-lc", cmd, (char *)NULL);
            _exit(127);
        }
    } else {
        marks_write_all(cfd, "ERR unknown\n", 12);
    }
    close(cfd);
}

static bool check_already_running(const char *sock_path) {
    int fd = rootd_connect_unix(sock_path);
    if (fd < 0) return false;
    bool ok = false;
    if (marks_write_all(fd, "PING\n", 5) == 0) {
        char buf[32];
        if (rootd_read_line_fd(fd, buf, sizeof(buf)) > 0 && strcmp(buf, "PONG") == 0) ok = true;
    }
    close(fd);
    return ok;
}

static void daemonize_self(const char *log_path) {
    pid_t p1 = fork();
    if (p1 < 0) _exit(1);
    if (p1 > 0) _exit(0);
    if (setsid() < 0) _exit(1);
    pid_t p2 = fork();
    if (p2 < 0) _exit(1);
    if (p2 > 0) _exit(0);
    (void)chdir("/");
    int dn = open("/dev/null", O_RDONLY);
    if (dn >= 0) { dup2(dn, STDIN_FILENO); if (dn > 2) close(dn); }
    int lf = open(log_path, O_WRONLY | O_CREAT | O_APPEND, 0600);
    if (lf >= 0) { dup2(lf, STDOUT_FILENO); dup2(lf, STDERR_FILENO); if (lf > 2) close(lf); }
}

int main(int argc, char **argv) {
    if (argc >= 4 && strcmp(argv[1], "--extract-tar") == 0) {
        return rootd_extract_tar_cmd(argv[2], argv[3]);
    }
    bool foreground = false;
    const char *files_dir = NULL;
    long explicit_uid = -1;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--foreground") == 0) foreground = true;
        else if (strcmp(argv[i], "--files-dir") == 0 && i + 1 < argc) files_dir = argv[++i];
        else if (strcmp(argv[i], "--app-uid") == 0 && i + 1 < argc) explicit_uid = strtol(argv[++i], NULL, 10);
        else if (!files_dir) files_dir = argv[i];
        else if (explicit_uid < 0) explicit_uid = strtol(argv[i], NULL, 10);
    }
    if (!files_dir || !*files_dir) return 2;

    snprintf(g_files_dir, sizeof(g_files_dir), "%s", files_dir);
    snprintf(g_rootfs, sizeof(g_rootfs), "%s/rootfs", g_files_dir);
    snprintf(g_persist_dir, sizeof(g_persist_dir), "%s/persist", g_files_dir);
    snprintf(g_run_dir, sizeof(g_run_dir), "%s/run", g_files_dir);
    snprintf(g_host_dir, sizeof(g_host_dir), "%s/run/host", g_files_dir);
    snprintf(g_bridge_dir, sizeof(g_bridge_dir), "%s/run/bridge", g_files_dir);
    snprintf(g_net_dir, sizeof(g_net_dir), "%s/run/net", g_files_dir);
    snprintf(g_shared_dir, sizeof(g_shared_dir), "%s/shared", g_files_dir);
    snprintf(g_sessions_dir, sizeof(g_sessions_dir), "%s/run/sessions", g_files_dir);
    snprintf(g_rootd_sock, sizeof(g_rootd_sock), "%s/run/rootd.sock", g_files_dir);
    snprintf(g_host_sock, sizeof(g_host_sock), "%s/run/host/host-exec.sock", g_files_dir);
    snprintf(g_pid_file, sizeof(g_pid_file), "%s/run/rootd.pid", g_files_dir);
    snprintf(g_audit_log, sizeof(g_audit_log), "%s/run/audit.log", g_files_dir);

    if (explicit_uid >= 0) g_app_uid = (uid_t)explicit_uid;
    else { struct stat dst; if (stat(g_files_dir, &dst) == 0 && dst.st_uid != 0) g_app_uid = dst.st_uid; }

    rootd_mkdir_p(g_run_dir, 0750);
    if (g_app_uid != (uid_t)-1) (void)chown(g_run_dir, 0, g_app_uid);
    chmod(g_run_dir, 0750);
    rootd_mkdir_p(g_host_dir, 0755);     (void)chown(g_host_dir, 0, 0); chmod(g_host_dir, 0755);
    rootd_mkdir_p(g_sessions_dir, 0700); (void)chown(g_sessions_dir, 0, 0); chmod(g_sessions_dir, 0700);
    rootd_mkdir_p(g_bridge_dir, 0750);   rootd_mkdir_p(g_net_dir, 0755); rootd_mkdir_p(g_shared_dir, 0755);
    if (g_app_uid != (uid_t)-1) {
        (void)chown(g_bridge_dir, g_app_uid, g_app_uid);
        (void)chown(g_net_dir, g_app_uid, g_app_uid);
        (void)chown(g_shared_dir, g_app_uid, g_app_uid);
    }

    if (check_already_running(g_rootd_sock)) return 0;

    char log_path[PATH_MAX];
    snprintf(log_path, sizeof(log_path), "%s/rootd.log", g_run_dir);
    if (!foreground) daemonize_self(log_path);

    char pid_str[32];
    snprintf(pid_str, sizeof(pid_str), "%d\n", (int)getpid());
    int pf = open(g_pid_file, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (pf >= 0) { marks_write_all(pf, pid_str, strlen(pid_str)); close(pf); }
    rootd_write_str_file("/sys/fs/cgroup/cgroup.procs", pid_str);
    rootd_write_str_file("/proc/self/oom_score_adj", "-900\n");

    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa_c = {0}, sa_t = {0};
    sa_c.sa_handler = on_sigchld; sa_c.sa_flags = SA_RESTART;
    sigaction(SIGCHLD, &sa_c, NULL);
    sa_t.sa_handler = on_sigterm;
    sigaction(SIGTERM, &sa_t, NULL); sigaction(SIGINT, &sa_t, NULL);

    rootd_sessions_init();
    if (rootd_init_namespace() < 0) return 1;
    rootd_sessions_adopt_existing();

    int rootd_fd = rootd_create_unix_listener(g_rootd_sock, g_app_uid, g_app_uid, 0600);
    int host_fd = rootd_create_unix_listener(g_host_sock, 0, 0, 0600);
    if (rootd_fd < 0 || host_fd < 0) { rootd_stop_namespace_holder(); return 1; }

    while (!g_terminate) {
        if (g_sigchld) {
            g_sigchld = 0;
            pid_t p;
            while ((p = waitpid(-1, NULL, WNOHANG)) > 0) {
                reap_child_pid(p);
                if (p == g_holder_pid) g_terminate = 1;
            }
            if (g_terminate) break;
        }
        struct pollfd pfds[2] = {
            { .fd = rootd_fd, .events = POLLIN, .revents = 0 },
            { .fd = host_fd, .events = POLLIN, .revents = 0 }
        };
        int prc = poll(pfds, 2, 1000);
        if (prc <= 0) continue;
        if (pfds[0].revents & POLLIN) {
            int cfd = accept4(rootd_fd, NULL, NULL, SOCK_CLOEXEC);
            if (cfd >= 0) {
                if (rootd_verify_app_peer(cfd)) {
                    rootd_set_socket_timeouts(cfd, 4000, 4000);
                    handle_rootd_client(cfd);
                } else {
                    close(cfd);
                }
            }
        }
        if (pfds[1].revents & POLLIN) {
            int cfd = accept4(host_fd, NULL, NULL, SOCK_CLOEXEC);
            if (cfd >= 0) {
                pid_t ppid = -1;
                if (rootd_verify_container_peer(cfd, &ppid)) {
                    if (g_hostexec_active >= ROOTD_MAX_HOSTEXEC_WORKERS) {
                        pid_t wp;
                        while ((wp = waitpid(-1, NULL, WNOHANG)) > 0) {
                            reap_child_pid(wp);
                            if (wp == g_holder_pid) g_terminate = 1;
                        }
                    }
                    if (g_hostexec_active >= ROOTD_MAX_HOSTEXEC_WORKERS) {
                        rootd_audit_write("HOSTEXEC_BUSY", ppid, "worker limit 32 reached");
                    } else {
                        rootd_set_socket_timeouts(cfd, 4000, 4000);
                        pid_t w = fork();
                        if (w == 0) {
                            close(rootd_fd); close(host_fd);
                            rootd_handle_host_exec_worker(cfd, ppid);
                            _exit(0);
                        } else if (w > 0) {
                            track_hostexec_pid(w);
                        }
                    }
                } else {
                    rootd_audit_write("HOSTEXEC_DENIED_PEER", ppid, "invalid peer uid/ns");
                }
                close(cfd);
            }
        }
    }

    rootd_stop_namespace_holder();
    close(rootd_fd);
    close(host_fd);
    unlink(g_rootd_sock);
    unlink(g_host_sock);
    unlink(g_pid_file);
    return 0;
}
