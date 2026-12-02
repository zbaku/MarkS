#ifndef MARKS_ROOTD_INTERNAL_H
#define MARKS_ROOTD_INTERNAL_H

#include "marks_proto.h"

#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <sys/types.h>

#define ROOTD_MAX_SESSIONS   16
#define PTY_RING_BUF_SIZE    (8u * 1024u * 1024u)
#define ROOTD_AUDIT_MAX_SIZE (512u * 1024u)

typedef struct {
    bool active;
    int id;
    char uuid[40];
    pid_t worker_pid;
    pid_t shell_pid;
    uint16_t cols;
    uint16_t rows;
    bool alive;
    int exit_code;
    int exit_sig;
    uint64_t byte_seq;
    char title[128];
    char sock_path[PATH_MAX];
} rootd_session_ref_t;

extern char g_files_dir[PATH_MAX];
extern char g_rootfs[PATH_MAX];
extern char g_persist_dir[PATH_MAX];
extern char g_run_dir[PATH_MAX];
extern char g_host_dir[PATH_MAX];
extern char g_bridge_dir[PATH_MAX];
extern char g_net_dir[PATH_MAX];
extern char g_shared_dir[PATH_MAX];
extern char g_sessions_dir[PATH_MAX];
extern char g_rootd_sock[PATH_MAX];
extern char g_host_sock[PATH_MAX];
extern char g_pid_file[PATH_MAX];
extern char g_audit_log[PATH_MAX];
extern uid_t g_app_uid;
extern int g_mnt_ns_fd;
extern pid_t g_holder_pid;
extern volatile int g_terminate;
extern volatile int g_sigchld;
extern rootd_session_ref_t g_sessions[ROOTD_MAX_SESSIONS];

// Common utilities (rootd_main.c)
int rootd_mkdir_p(const char *path, mode_t mode);
void rootd_write_str_file(const char *path, const char *val);
void rootd_apply_android_groups(void);
void rootd_set_clean_env(void);
int rootd_create_unix_listener(const char *path, uid_t owner_uid, gid_t owner_gid, mode_t mode);
int rootd_connect_unix(const char *path);
bool rootd_verify_app_peer(int fd);
bool rootd_verify_container_peer(int fd, pid_t *out_pid);
int rootd_read_line_fd_timeout(int fd, char *buf, size_t cap, int total_timeout_ms);
int rootd_read_line_fd(int fd, char *buf, size_t cap);
void rootd_set_socket_timeouts(int fd, int rcv_ms, int snd_ms);
int rootd_send_fd(int sock, int fd_to_send);
int rootd_recv_fd(int sock);

// Mount namespace & persistence (rootd_mount.c)
int rootd_init_namespace(void);
void rootd_stop_namespace_holder(void);

// Session registry & lifecycle (rootd_session.c)
void rootd_generate_uuid_ex(char *out, size_t cap, bool allow_os_random);
void rootd_sessions_init(void);
void rootd_sessions_adopt_existing(void);
void rootd_sessions_refresh_all(void);
int rootd_session_spawn(uint16_t cols, uint16_t rows, const char *title, char *uuid_out, size_t uuid_cap);
int rootd_session_attach(int id, int client_fd, uint16_t cols, uint16_t rows, uint64_t from_seq, bool has_from_seq);
int rootd_session_resize(int id, uint16_t cols, uint16_t rows, uint16_t w_px, uint16_t h_px);
int rootd_session_fginfo(int id, char *out_buf, size_t out_cap);
int rootd_session_kill(int id);
void rootd_session_kill_all(void);
void rootd_kill_session_tree(pid_t root_pid, const char *uuid);

// Detached per-session PTY worker (rootd_pty_worker.c)
void rootd_pty_worker_main(int id, const char *uuid, uint16_t cols, uint16_t rows,
                           const char *title, int ready_pipe_w);

// Host root exec worker & security (rootd_hostexec.c)
bool rootd_is_destructive_command(uint32_t argc, char **argv);
void rootd_handle_host_exec_worker(int sock_fd, pid_t peer_pid);
void rootd_audit_write(const char *event, pid_t peer_pid, const char *detail);

// Native tar extractor (rootd_tar.c)
int rootd_extract_tar_cmd(const char *tar_src, const char *dest_dir);

#endif // MARKS_ROOTD_INTERNAL_H
