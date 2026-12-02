// Session registry, worker adoption across rootd restarts, and recursive process-tree cleanup.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "rootd_internal.h"

#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

rootd_session_ref_t g_sessions[ROOTD_MAX_SESSIONS];
static int g_next_session_id = 1;

static uint64_t splitmix64(uint64_t x) {
    x += 0x9E3779B97F4A7C15ULL;
    x = (x ^ (x >> 30)) * 0xBF58476D1CE4E5B9ULL;
    x = (x ^ (x >> 27)) * 0x94D049BB133111EBULL;
    return x ^ (x >> 31);
}

static bool read_os_random(uint8_t *buf, size_t len) {
#ifdef SYS_getrandom
    size_t off = 0;
    while (off < len) {
        long r = syscall(SYS_getrandom, buf + off, len - off, 0);
        if (r > 0) {
            off += (size_t)r;
        } else if (errno == EINTR) {
            continue;
        } else {
            break;
        }
    }
    if (off == len) return true;
#endif
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    bool ok = (marks_read_all(fd, buf, len) == 0);
    close(fd);
    return ok;
}

void rootd_generate_uuid_ex(char *out, size_t cap, bool allow_os_random) {
    if (!out || cap == 0) return;
    uint8_t b[16] = {0};
    if (!(allow_os_random && read_os_random(b, sizeof(b)))) {
        static atomic_uint_fast64_t fallback_seq = 0;
        uint64_t seq = (uint64_t)atomic_fetch_add(&fallback_seq, 1u) + 1ULL;
        struct timespec ts_rt = {0}, ts_mono = {0};
        clock_gettime(CLOCK_REALTIME, &ts_rt);
        clock_gettime(CLOCK_MONOTONIC, &ts_mono);
        uint64_t s1 = splitmix64(((uint64_t)ts_rt.tv_sec << 32) ^ (uint64_t)ts_rt.tv_nsec ^ seq);
        uint64_t s2 = splitmix64(((uint64_t)ts_mono.tv_nsec << 16) ^ ((uint64_t)getpid() << 40) ^
                                 (uint64_t)(uintptr_t)b ^ (seq * 0x517CC1B727220A95ULL));
        memcpy(b, &s1, 8);
        memcpy(b + 8, &s2, 8);
    }
    b[6] = (uint8_t)((b[6] & 0x0Fu) | 0x40u);
    b[8] = (uint8_t)((b[8] & 0x3Fu) | 0x80u);
    snprintf(out, cap,
        "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
        b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
        b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]);
}

static void generate_uuid(char *out, size_t cap) {
    rootd_generate_uuid_ex(out, cap, true);
}

static bool read_proc_ppid(pid_t pid, pid_t *ppid_out) {
    char p[64], buf[512];
    snprintf(p, sizeof(p), "/proc/%d/stat", (int)pid);
    int fd = open(p, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';
    char *rp = strrchr(buf, ')');
    if (!rp) return false;
    char state = 0;
    int ppid = 0;
    if (sscanf(rp + 2, "%c %d", &state, &ppid) == 2) {
        *ppid_out = (pid_t)ppid;
        return true;
    }
    return false;
}

static void append_unique_pid(pid_t *list, int *count, int max_count, pid_t p) {
    if (p <= 1 || p == getpid() || *count >= max_count) return;
    for (int k = 0; k < *count; k++) {
        if (list[k] == p) return;
    }
    list[(*count)++] = p;
}

static bool proc_in_container_mnt_ns(pid_t pid) {
    if (pid <= 1 || g_mnt_ns_fd < 0) return false;
    struct stat ns_container, ns_peer;
    char pns[64];
    snprintf(pns, sizeof(pns), "/proc/%d/ns/mnt", (int)pid);
    if (fstat(g_mnt_ns_fd, &ns_container) != 0 || stat(pns, &ns_peer) != 0) return false;
    return ns_container.st_dev == ns_peer.st_dev && ns_container.st_ino == ns_peer.st_ino;
}

static bool proc_has_env_marker(pid_t pid, const char *needle, size_t nlen) {
    char p[64];
    snprintf(p, sizeof(p), "/proc/%d/environ", (int)pid);
    int fd = open(p, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char buf[16384];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';
    size_t pos = 0;
    while (pos < (size_t)n) {
        size_t len = strlen(buf + pos);
        if (len == nlen && memcmp(buf + pos, needle, nlen) == 0) return true;
        pos += len + 1;
    }
    return false;
}

static void collect_tree_pids(pid_t root_pid, const char *uuid, pid_t *list, int *count, int max_count) {
    if (*count >= max_count) return;
    if (root_pid > 1) append_unique_pid(list, count, max_count, root_pid);
    if (uuid && uuid[0] && g_mnt_ns_fd >= 0) {
        char needle[96];
        int nl = snprintf(needle, sizeof(needle), "MARKS_SESSION_UUID=%s", uuid);
        DIR *ed = opendir("/proc");
        if (ed && nl > 0) {
            struct dirent *ede;
            while ((ede = readdir(ed)) != NULL && *count < max_count) {
                if (!isdigit((unsigned char)ede->d_name[0])) continue;
                pid_t p = (pid_t)atoi(ede->d_name);
                if (proc_in_container_mnt_ns(p) && proc_has_env_marker(p, needle, (size_t)nl)) {
                    append_unique_pid(list, count, max_count, p);
                }
            }
            closedir(ed);
        }
    }
    for (int idx = 0; idx < *count && *count < max_count; idx++) {
        pid_t parent = list[idx];
        DIR *d = opendir("/proc");
        if (!d) break;
        struct dirent *de;
        while ((de = readdir(d)) != NULL && *count < max_count) {
            if (!isdigit((unsigned char)de->d_name[0])) continue;
            pid_t p = (pid_t)atoi(de->d_name);
            if (p <= 1 || p == getpid()) continue;
            pid_t pp = 0;
            if (read_proc_ppid(p, &pp) && pp == parent) append_unique_pid(list, count, max_count, p);
        }
        closedir(d);
    }
}

void rootd_kill_session_tree(pid_t root_pid, const char *uuid) {
    if (root_pid <= 1 && (!uuid || !uuid[0])) return;
    pid_t pids[512];
    int count = 0;
    collect_tree_pids(root_pid, uuid, pids, &count, 512);
    if (root_pid > 1) kill(-root_pid, SIGHUP);
    for (int i = count - 1; i >= 0; i--) kill(pids[i], SIGTERM);

    bool any_alive = false;
    for (int step = 0; step < 6; step++) {
        any_alive = false;
        for (int i = count - 1; i >= 0; i--) {
            if (kill(pids[i], 0) == 0) { any_alive = true; break; }
        }
        if (!any_alive) break;
        usleep(25000);
    }
    if (any_alive) {
        if (root_pid > 1) kill(-root_pid, SIGKILL);
        for (int i = count - 1; i >= 0; i--) kill(pids[i], SIGKILL);
    }
}

static bool query_worker_status(const char *sock_path, rootd_session_ref_t *out) {
    int fd = rootd_connect_unix(sock_path);
    if (fd < 0) return false;
    bool ok = false;
    if (marks_write_all(fd, "STATUS\n", 7) == 0) {
        char line[512];
        if (rootd_read_line_fd(fd, line, sizeof(line)) > 0 && strncmp(line, "STATUS ", 7) == 0) {
            int id = 0, wpid = 0, spid = 0, alive = 0, ec = 0, esig = 0;
            unsigned cols = 80, rows = 24;
            unsigned long long seq = 0;
            char uuid[40] = {0}, title[128] = "bash";
            int n = sscanf(line + 7, "%d %39s %d %d %u %u %d %d %d %llu %127[^\n]",
                           &id, uuid, &wpid, &spid, &cols, &rows, &alive, &ec, &esig, &seq, title);
            if (n >= 10) {
                out->active = true;
                out->id = id;
                snprintf(out->uuid, sizeof(out->uuid), "%s", uuid);
                out->worker_pid = (pid_t)wpid;
                out->shell_pid = (pid_t)spid;
                out->cols = (uint16_t)cols;
                out->rows = (uint16_t)rows;
                out->alive = (alive != 0);
                out->exit_code = ec;
                out->exit_sig = esig;
                out->byte_seq = (uint64_t)seq;
                snprintf(out->title, sizeof(out->title), "%s", title);
                snprintf(out->sock_path, sizeof(out->sock_path), "%s", sock_path);
                ok = true;
            }
        }
    }
    close(fd);
    return ok;
}

static rootd_session_ref_t *find_slot_by_id(int id) {
    for (int i = 0; i < ROOTD_MAX_SESSIONS; i++) {
        if (g_sessions[i].active && g_sessions[i].id == id) return &g_sessions[i];
    }
    return NULL;
}

static int find_free_slot(void) {
    for (int i = 0; i < ROOTD_MAX_SESSIONS; i++) {
        if (!g_sessions[i].active) return i;
    }
    return -1;
}

void rootd_sessions_init(void) {
    memset(g_sessions, 0, sizeof(g_sessions));
    g_next_session_id = 1;
}

void rootd_sessions_adopt_existing(void) {
    DIR *d = opendir(g_sessions_dir);
    if (!d) return;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (strncmp(de->d_name, "sess-", 5) != 0) continue;
        size_t nl = strlen(de->d_name);
        if (nl < 10 || strcmp(de->d_name + nl - 5, ".sock") != 0) continue;
        char sp[PATH_MAX];
        snprintf(sp, sizeof(sp), "%s/%s", g_sessions_dir, de->d_name);
        rootd_session_ref_t tmp;
        memset(&tmp, 0, sizeof(tmp));
        if (query_worker_status(sp, &tmp)) {
            int slot = find_free_slot();
            if (slot >= 0) {
                g_sessions[slot] = tmp;
                if (tmp.id >= g_next_session_id) g_next_session_id = tmp.id + 1;
            }
        } else {
            unlink(sp);
            char mp[PATH_MAX];
            snprintf(mp, sizeof(mp), "%.*s.json", (int)(strlen(sp) - 5), sp);
            unlink(mp);
        }
    }
    closedir(d);
}

void rootd_sessions_refresh_all(void) {
    for (int i = 0; i < ROOTD_MAX_SESSIONS; i++) {
        if (!g_sessions[i].active) continue;
        rootd_session_ref_t updated;
        memset(&updated, 0, sizeof(updated));
        if (query_worker_status(g_sessions[i].sock_path, &updated)) {
            g_sessions[i] = updated;
        } else {
            g_sessions[i].active = false;
        }
    }
}

static void close_unneeded_fds(int keep1, int keep2) {
    DIR *d = opendir("/proc/self/fd");
    if (!d) {
        for (int fd = 3; fd < 256; fd++) {
            if (fd != keep1 && fd != keep2) close(fd);
        }
        return;
    }
    int dfd = dirfd(d);
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (!isdigit((unsigned char)de->d_name[0])) continue;
        int fd = atoi(de->d_name);
        if (fd > 2 && fd != dfd && fd != keep1 && fd != keep2) close(fd);
    }
    closedir(d);
}

int rootd_session_spawn(uint16_t cols, uint16_t rows, const char *title, char *uuid_out, size_t uuid_cap) {
    rootd_sessions_refresh_all();
    int slot = find_free_slot();
    if (slot < 0) return -1;

    int id = g_next_session_id++;
    char uuid[40];
    generate_uuid(uuid, sizeof(uuid));

    int ready_pipe[2];
    if (pipe2(ready_pipe, O_CLOEXEC) < 0) return -1;

    pid_t mid = fork();
    if (mid < 0) { close(ready_pipe[0]); close(ready_pipe[1]); return -1; }
    if (mid == 0) {
        close(ready_pipe[0]);
        pid_t w = fork();
        if (w == 0) {
            close_unneeded_fds(g_mnt_ns_fd, ready_pipe[1]);
            rootd_pty_worker_main(id, uuid, cols ? cols : 80, rows ? rows : 24, title, ready_pipe[1]);
            _exit(1);
        }
        _exit(w < 0 ? 1 : 0);
    }
    close(ready_pipe[1]);
    waitpid(mid, NULL, 0);

    uint8_t ok = 0;
    ssize_t n = read(ready_pipe[0], &ok, 1);
    close(ready_pipe[0]);
    if (n != 1 || ok != 1) return -1;

    char sp[PATH_MAX];
    snprintf(sp, sizeof(sp), "%s/sess-%s.sock", g_sessions_dir, uuid);
    rootd_session_ref_t ref;
    memset(&ref, 0, sizeof(ref));
    if (!query_worker_status(sp, &ref)) return -1;

    g_sessions[slot] = ref;
    if (uuid_out && uuid_cap > 0) snprintf(uuid_out, uuid_cap, "%s", uuid);
    return id;
}

int rootd_session_attach(int id, int client_fd, uint16_t cols, uint16_t rows,
                         uint64_t from_seq, bool has_from_seq) {
    rootd_session_ref_t *s = find_slot_by_id(id);
    if (!s) return -1;
    int wfd = rootd_connect_unix(s->sock_path);
    if (wfd < 0) { s->active = false; return -1; }
    char cmd[128];
    int n = has_from_seq
        ? snprintf(cmd, sizeof(cmd), "PASSFD %u %u %llu\n", cols, rows, (unsigned long long)from_seq)
        : snprintf(cmd, sizeof(cmd), "PASSFD %u %u\n", cols, rows);
    if (marks_write_all(wfd, cmd, (size_t)n) < 0 || rootd_send_fd(wfd, client_fd) < 0) {
        close(wfd);
        return -1;
    }
    char resp[32];
    int rl = rootd_read_line_fd(wfd, resp, sizeof(resp));
    close(wfd);
    return (rl > 0 && strncmp(resp, "OK", 2) == 0) ? 0 : -1;
}

int rootd_session_resize(int id, uint16_t cols, uint16_t rows, uint16_t w_px, uint16_t h_px) {
    rootd_session_ref_t *s = find_slot_by_id(id);
    if (!s) return -1;
    int wfd = rootd_connect_unix(s->sock_path);
    if (wfd < 0) return -1;
    char cmd[96], resp[32];
    int n = snprintf(cmd, sizeof(cmd), "RESIZE %u %u %u %u\n", cols, rows, w_px, h_px);
    int rc = (marks_write_all(wfd, cmd, (size_t)n) == 0 &&
              rootd_read_line_fd(wfd, resp, sizeof(resp)) > 0 &&
              strncmp(resp, "OK", 2) == 0) ? 0 : -1;
    close(wfd);
    return rc;
}

int rootd_session_fginfo(int id, char *out_buf, size_t out_cap) {
    rootd_session_ref_t *s = find_slot_by_id(id);
    if (!s) return -1;
    int wfd = rootd_connect_unix(s->sock_path);
    if (wfd < 0) return -1;
    int rc = (marks_write_all(wfd, "FGINFO\n", 7) == 0 &&
              rootd_read_line_fd(wfd, out_buf, out_cap) > 0 &&
              strncmp(out_buf, "OK ", 3) == 0) ? 0 : -1;
    close(wfd);
    return rc;
}

int rootd_session_kill(int id) {
    rootd_session_ref_t *s = find_slot_by_id(id);
    if (!s) return -1;
    int wfd = rootd_connect_unix(s->sock_path);
    if (wfd >= 0) {
        marks_write_all(wfd, "KILL\n", 5);
        char resp[32];
        rootd_read_line_fd(wfd, resp, sizeof(resp));
        close(wfd);
    } else if (s->alive && s->shell_pid > 1) {
        rootd_kill_session_tree(s->shell_pid, s->uuid);
        if (s->worker_pid > 1) kill(s->worker_pid, SIGKILL);
    } else if (s->uuid[0]) {
        rootd_kill_session_tree(-1, s->uuid);
    }
    unlink(s->sock_path);
    s->active = false;
    return 0;
}

void rootd_session_kill_all(void) {
    rootd_sessions_refresh_all();
    for (int i = 0; i < ROOTD_MAX_SESSIONS; i++) {
        if (g_sessions[i].active) rootd_session_kill(g_sessions[i].id);
    }
}
