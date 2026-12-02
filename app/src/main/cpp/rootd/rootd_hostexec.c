// Host Android Root exec worker (host-exec.sock) with strict read-only protected-path
// enforcement, openat2(RESOLVE_BENEATH|RESOLVE_NO_SYMLINKS), child mount-ns read-only
// hardening, audit log, CWD sync, SIGNAL forwarding, and non-blocking pipes.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "rootd_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/openat2.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#if defined(__aarch64__)
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#endif

#ifndef AT_RECURSIVE
#define AT_RECURSIVE 0x8000
#endif

#define HOST_EXEC_PATH \
    "/system/bin:/system/xbin:/sbin:/vendor/bin:/product/bin:/system_ext/bin:/odm/bin:/apex/com.android.art/bin"
#define HOSTEXEC_MAX_TOTAL_ARGV_BYTES (64u * 1024u)
#define HOSTEXEC_MAX_VARS 32u
#define HOSTEXEC_MAX_VAR_NAME 64u
#define HOSTEXEC_MAX_VAR_VAL 1024u
#define HOSTEXEC_MAX_TOK_LEN 4096u
#define HOSTEXEC_MAX_SHELL_DEPTH 4
#define HOSTEXEC_FRAME_IO_TIMEOUT_MS 4000
#define HOSTEXEC_PIPE_MAX_WALL_MS (15LL * 60LL * 1000LL)
#define HOSTEXEC_INQ_HIGH_WATER (1024u * 1024u)
#define HOSTEXEC_INQ_HARD_CAP (5u * 1024u * 1024u)

static bool str_equals(const char *a, size_t alen, const char *b) {
    size_t blen = strlen(b);
    return alen == blen && memcmp(a, b, blen) == 0;
}

static const char *token_basename(const char *tok, size_t len, size_t *out_len) {
    size_t start = 0;
    for (size_t i = 0; i < len; i++) {
        if (tok[i] == '/') start = i + 1;
    }
    *out_len = len - start;
    return tok + start;
}

static bool is_readonly_cmd_tok(const char *base, size_t len) {
    static const char *cmds[] = {
        "ls", "stat", "cat", "head", "tail", "wc", "file", "readlink", "realpath",
        "md5sum", "sha1sum", "sha256sum", "sha512sum", "cksum",
        "grep", "egrep", "fgrep", "strings", "hexdump", "od", "xxd",
        "du", "df", "diff", "cmp", "comm", "cut", "tr", "basename", "dirname",
        "test", "[", "[[", "echo", "printf", "true", "false",
        "id", "whoami", "pwd", "uname", "lsattr", "readelf", "nm", "which",
        "ps", "pgrep", "lsof", "getprop", "dumpsys", "logcat"
    };
    for (size_t i = 0; i < sizeof(cmds) / sizeof(cmds[0]); i++) {
        if (str_equals(base, len, cmds[i])) return true;
    }
    return false;
}

static bool is_shell_benign_builtin(const char *tok, size_t len) {
    static const char *words[] = {
        "for", "in", "case", "esac", "fi", "done", "}",
        "continue", "break", "return", "exit", "shift", "set", "unset", ":"
    };
    for (size_t i = 0; i < sizeof(words) / sizeof(words[0]); i++) {
        if (str_equals(tok, len, words[i])) return true;
    }
    return false;
}

static bool is_shell_bin_tok(const char *base, size_t len) {
    static const char *shells[] = { "sh", "bash", "ash", "dash", "zsh", "mksh" };
    for (size_t i = 0; i < sizeof(shells) / sizeof(shells[0]); i++) {
        if (str_equals(base, len, shells[i])) return true;
    }
    return false;
}

static bool is_wrapper_bin_tok(const char *base, size_t len) {
    static const char *wrappers[] = {
        "toybox", "busybox", "env", "xargs", "nohup", "nice",
        "timeout", "exec", "command", "time"
    };
    for (size_t i = 0; i < sizeof(wrappers) / sizeof(wrappers[0]); i++) {
        if (str_equals(base, len, wrappers[i])) return true;
    }
    return false;
}

static bool is_shell_cmd_prefix_word(const char *tok, size_t len) {
    static const char *words[] = {
        "do", "then", "else", "elif", "if", "while", "until", "!", "{",
        "export", "local", "readonly", "declare"
    };
    for (size_t i = 0; i < sizeof(words) / sizeof(words[0]); i++) {
        if (str_equals(tok, len, words[i])) return true;
    }
    return false;
}

static bool is_unconditional_block_cmd(const char *base, size_t len) {
    if (len >= 4 && memcmp(base, "mkfs", 4) == 0) return true;
    static const char *blocked[] = {
        "mke2fs", "su", "sudo", "magisk", "ksud", "apd",
        "nsenter", "unshare", "chroot", "pivot_root",
        "reboot", "poweroff", "halt", "shutdown",
        "setenforce", "insmod", "rmmod", "modprobe",
        "kexec", "flash_image", "fastboot"
    };
    for (size_t i = 0; i < sizeof(blocked) / sizeof(blocked[0]); i++) {
        if (str_equals(base, len, blocked[i])) return true;
    }
    return false;
}

static bool is_env_assignment_tok(const char *tok, size_t len) {
    if (len == 0 || tok[0] == '=' || (tok[0] >= '0' && tok[0] <= '9')) return false;
    for (size_t i = 0; i < len; i++) {
        char c = tok[i];
        if (c == '=') return i > 0;
        bool ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
                  (c >= '0' && c <= '9') || c == '_';
        if (!ok) return false;
    }
    return false;
}

static bool is_env_assignment_prefix(const char *tok, size_t len) {
    const char *eq = memchr(tok, '=', len);
    if (!eq || eq == tok) return false;
    return is_env_assignment_tok(tok, (size_t)(eq - tok) + 1u);
}

static bool is_all_digits(const char *tok, size_t len) {
    if (len == 0) return false;
    for (size_t i = 0; i < len; i++) {
        if (tok[i] < '0' || tok[i] > '9') return false;
    }
    return true;
}

static bool contains_dotdot_segment(const char *tok, size_t len) {
    size_t i = 0;
    while (i < len) {
        while (i < len && (tok[i] == '/' || tok[i] == '\\')) i++;
        size_t s = i;
        while (i < len && tok[i] != '/' && tok[i] != '\\') i++;
        if (i - s == 2 && tok[s] == '.' && tok[s + 1] == '.') return true;
    }
    return false;
}

static bool normalize_abs_path(const char *raw, size_t len, char *out, size_t cap) {
    if (!raw || len == 0 || raw[0] != '/' || cap < 2) return false;
    size_t out_len = 1;
    out[0] = '/';
    out[1] = '\0';

    size_t i = 0;
    while (i < len) {
        while (i < len && raw[i] == '/') i++;
        if (i >= len) break;
        size_t seg_start = i;
        while (i < len && raw[i] != '/') i++;
        size_t seg_len = i - seg_start;
        const char *seg = raw + seg_start;

        if (seg_len == 1 && seg[0] == '.') {
            continue;
        }
        if (seg_len == 2 && seg[0] == '.' && seg[1] == '.') {
            if (out_len > 1) {
                while (out_len > 1 && out[out_len - 1] != '/') out_len--;
                if (out_len > 1) out_len--;
                out[out_len] = '\0';
            }
            continue;
        }
        size_t need = (out_len > 1 ? 1u : 0u) + seg_len;
        if (out_len + need >= cap) return false;
        if (out_len > 1) out[out_len++] = '/';
        memcpy(out + out_len, seg, seg_len);
        out_len += seg_len;
        out[out_len] = '\0';
    }
    return true;
}

static bool path_matches_root(const char *norm, const char *root) {
    size_t rlen = strlen(root);
    return strncmp(norm, root, rlen) == 0 && (norm[rlen] == '\0' || norm[rlen] == '/');
}

static bool is_normalized_protected_path(const char *norm, bool *is_dev_block) {
    static const char *roots[] = {
        "/system", "/vendor", "/product", "/odm", "/apex", "/system_ext",
        "/dev/block", "/data/system", "/data/data", "/data/user", "/data/misc", "/data/app"
    };
    if (path_matches_root(norm, "/dev/block")) {
        if (is_dev_block) *is_dev_block = true;
        return true;
    }
    for (size_t i = 0; i < sizeof(roots) / sizeof(roots[0]); i++) {
        if (path_matches_root(norm, roots[i])) {
            return true;
        }
    }
    return false;
}

static bool resolve_realpath_with_ancestor(const char *norm_abs, char *out, size_t cap) {
    char cand[PATH_MAX];
    char realbuf[PATH_MAX];
    size_t len = strlen(norm_abs);
    if (len == 0 || len >= sizeof(cand)) return false;
    memcpy(cand, norm_abs, len + 1);

    if (realpath(cand, realbuf) != NULL) {
        if (strlen(realbuf) >= cap) return false;
        strcpy(out, realbuf);
        return true;
    }

    size_t cut = len;
    while (cut > 0) {
        while (cut > 0 && cand[cut] != '/') cut--;
        char prefix[PATH_MAX];
        const char *suffix;
        if (cut == 0) {
            strcpy(prefix, "/");
            suffix = cand; // starts with '/'
        } else {
            memcpy(prefix, cand, cut);
            prefix[cut] = '\0';
            suffix = cand + cut; // starts with '/'
        }
        if (realpath(prefix, realbuf) != NULL) {
            size_t rlen = strlen(realbuf);
            size_t slen = strlen(suffix);
            if (rlen == 1 && realbuf[0] == '/') {
                if (slen >= cap) return false;
                memcpy(out, suffix, slen + 1);
            } else {
                if (rlen + slen >= cap) return false;
                memcpy(out, realbuf, rlen);
                memcpy(out + rlen, suffix, slen + 1);
            }
            return true;
        }
        if (cut == 0) break;
        cut--;
    }
    return false;
}

static int openat2_beneath_no_symlinks(int dirfd, const char *rel, uint64_t flags) {
    if (dirfd < 0 || !rel || !*rel) {
        errno = EINVAL;
        return -1;
    }
    if (strcmp(rel, ".") == 0) {
        return openat(dirfd, ".", (int)(flags | O_CLOEXEC));
    }
#ifdef __NR_openat2
    struct open_how how;
    memset(&how, 0, sizeof(how));
    how.flags = flags | O_CLOEXEC;
    how.mode = 0;
    how.resolve = RESOLVE_BENEATH | RESOLVE_NO_SYMLINKS | RESOLVE_NO_MAGICLINKS;
    long r = syscall(__NR_openat2, dirfd, rel, &how, sizeof(how));
    if (r >= 0) return (int)r;
    if (errno != ENOSYS) return -1;
#endif
    // Fallback for kernels without openat2: segment-by-segment O_NOFOLLOW.
    int cur = openat(dirfd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (cur < 0) return -1;
    const char *p = rel;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *slash = strchr(p, '/');
        size_t clen = slash ? (size_t)(slash - p) : strlen(p);
        if (clen == 0 || clen >= PATH_MAX) { close(cur); errno = ENAMETOOLONG; return -1; }
        char comp[PATH_MAX];
        memcpy(comp, p, clen);
        comp[clen] = '\0';
        if (strcmp(comp, ".") == 0) { p += clen; continue; }
        if (strcmp(comp, "..") == 0) { close(cur); errno = EXDEV; return -1; }
        bool is_last = (slash == NULL || slash[1] == '\0');
        int oflags = is_last ? (int)(flags | O_NOFOLLOW | O_CLOEXEC)
                             : (O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        int next = openat(cur, comp, oflags);
        close(cur);
        if (next < 0) return -1;
        cur = next;
        if (!slash) break;
        p = slash + 1;
    }
    return cur;
}

static bool is_safe_cp_dest_token(const char *tok, size_t len) {
    if (!tok || len == 0 || tok[0] != '/') return false;
    if (memchr(tok, '$', len) != NULL) return false;
    char norm[PATH_MAX];
    if (!normalize_abs_path(tok, len, norm, sizeof(norm))) return false;
    if (path_matches_root(norm, "/dev") || is_normalized_protected_path(norm, NULL)) return false;

    char real_norm[PATH_MAX];
    if (!resolve_realpath_with_ancestor(norm, real_norm, sizeof(real_norm))) return false;
    if (path_matches_root(real_norm, "/dev") || is_normalized_protected_path(real_norm, NULL)) return false;
    return true;
}

static void inspect_path_token(const char *tok, size_t len, bool is_cmd_pos,
                               bool allow_realpath, bool *hit_dev_block,
                               bool *has_protected_ref) {
    if (!tok || len == 0 || tok[0] != '/') return;
    char norm[PATH_MAX];
    if (!normalize_abs_path(tok, len, norm, sizeof(norm))) {
        // Fail closed on abnormally long/overflowing absolute paths.
        *has_protected_ref = true;
        return;
    }
    bool dev_blk = false;
    bool hit = is_normalized_protected_path(norm, &dev_blk);
    if (dev_blk) *hit_dev_block = true;
    if (hit && !is_cmd_pos) *has_protected_ref = true;

    if (allow_realpath && (!hit || !*hit_dev_block)) {
        char real_norm[PATH_MAX];
        if (resolve_realpath_with_ancestor(norm, real_norm, sizeof(real_norm))) {
            bool real_dev_blk = false;
            bool real_hit = is_normalized_protected_path(real_norm, &real_dev_blk);
            if (real_dev_blk) *hit_dev_block = true;
            if (real_hit && !is_cmd_pos) *has_protected_ref = true;
        }
    }
}

static bool has_rw_mount_opt(const char *tok, size_t len) {
    size_t i = 0;
    while (i < len) {
        size_t s = i;
        while (i < len && tok[i] != ',') i++;
        if (str_equals(tok + s, i - s, "rw")) return true;
        if (i < len && tok[i] == ',') i++;
    }
    return false;
}

static bool has_remount_opt(const char *tok, size_t len) {
    size_t i = 0;
    while (i < len) {
        size_t s = i;
        while (i < len && tok[i] != ',') i++;
        if (str_equals(tok + s, i - s, "remount")) return true;
        if (i < len && tok[i] == ',') i++;
    }
    return false;
}

typedef struct {
    char name[HOSTEXEC_MAX_VAR_NAME];
    size_t name_len;
    char val[HOSTEXEC_MAX_VAR_VAL];
    size_t val_len;
} hostexec_var_t;

typedef struct {
    bool immediate_block;
    bool has_non_readonly_cmd;
    bool has_protected_ref;
    bool saw_any_cmd;
    bool has_multiple_cmds;
    bool saw_boundary;
    bool saw_cd;
    bool saw_dd;
    bool saw_of_dangerous;
    bool saw_mount;
    bool saw_remount;
    bool saw_rw;
    bool saw_shell;
    bool saw_ln_or_mount;
    bool in_cp_cmd;
    bool cp_expect_target_dir;
    bool cp_target_unsafe;
    bool cp_end_of_opts;
    int cp_pos_count;
    bool cp_last_pos_safe;
    bool in_ln_cmd;
    bool expect_shell_script;
    bool in_eval_cmd;
    bool eval_cmd_pos;
    bool expect_subcmd;
    bool expect_redir_target;
    bool in_find_cmd;
    bool expect_find_exec_cmd;
    hostexec_var_t vars[HOSTEXEC_MAX_VARS];
    size_t var_count;
} hostexec_scan_state_t;

static void finalize_pending_cp(hostexec_scan_state_t *st) {
    if (!st->in_cp_cmd) return;
    st->in_cp_cmd = false;
    if (st->saw_cd || st->cp_expect_target_dir || st->cp_target_unsafe ||
        st->cp_pos_count < 2 || !st->cp_last_pos_safe) {
        st->has_non_readonly_cmd = true;
    }
    st->cp_expect_target_dir = false;
    st->cp_target_unsafe = false;
    st->cp_end_of_opts = false;
    st->cp_pos_count = 0;
    st->cp_last_pos_safe = false;
}

static bool scan_shell_string(const char *s, size_t len, bool start_in_cmd_pos,
                              bool standalone_arg, hostexec_scan_state_t *st, int depth);

static const hostexec_var_t *find_scan_var(const hostexec_scan_state_t *st, const char *name, size_t nlen) {
    for (size_t i = 0; i < st->var_count; i++) {
        if (st->vars[i].name_len == nlen && memcmp(st->vars[i].name, name, nlen) == 0) {
            return &st->vars[i];
        }
    }
    return NULL;
}

static void set_scan_var(hostexec_scan_state_t *st, const char *name, size_t nlen,
                         const char *val, size_t vlen) {
    if (!name || nlen == 0) return;
    if (vlen >= HOSTEXEC_MAX_VAR_VAL) {
        if (val && val[0] == '/') st->has_protected_ref = true;
        return;
    }
    if (nlen >= HOSTEXEC_MAX_VAR_NAME) return;
    for (size_t i = 0; i < st->var_count; i++) {
        if (st->vars[i].name_len == nlen && memcmp(st->vars[i].name, name, nlen) == 0) {
            if (vlen > 0) memcpy(st->vars[i].val, val, vlen);
            st->vars[i].val[vlen] = '\0';
            st->vars[i].val_len = vlen;
            return;
        }
    }
    size_t idx = st->var_count;
    if (st->var_count >= HOSTEXEC_MAX_VARS) {
        memmove(&st->vars[0], &st->vars[1], (HOSTEXEC_MAX_VARS - 1u) * sizeof(hostexec_var_t));
        idx = HOSTEXEC_MAX_VARS - 1u;
    } else {
        st->var_count++;
    }
    memcpy(st->vars[idx].name, name, nlen);
    st->vars[idx].name[nlen] = '\0';
    st->vars[idx].name_len = nlen;
    if (vlen > 0) memcpy(st->vars[idx].val, val, vlen);
    st->vars[idx].val[vlen] = '\0';
    st->vars[idx].val_len = vlen;
}

static void inspect_single_token(const char *tok, size_t len, bool standalone_arg,
                                 bool *cmd_pos, hostexec_scan_state_t *st, int depth) {
    if (len == 0) return;

    if (st->expect_redir_target) {
        st->expect_redir_target = false;
        if (tok[0] == '/') {
            bool redir_dev = false;
            bool redir_prot = false;
            inspect_path_token(tok, len, false, true, &redir_dev, &redir_prot);
            if (redir_dev || redir_prot) st->immediate_block = true;
        }
        return;
    }

    size_t base_len = 0;
    const char *base = token_basename(tok, len, &base_len);

    if (*cmd_pos) {
        finalize_pending_cp(st);
        if (st->saw_boundary && st->saw_any_cmd) {
            st->has_multiple_cmds = true;
        }
        st->saw_boundary = false;
        st->in_find_cmd = false;
        st->in_ln_cmd = false;
        st->expect_find_exec_cmd = false;
        st->saw_shell = false;

        if (is_unconditional_block_cmd(base, base_len)) {
            st->immediate_block = true;
            return;
        }

        if (is_env_assignment_tok(tok, len)) {
            const char *eq = memchr(tok, '=', len);
            if (eq) {
                size_t nlen = (size_t)(eq - tok);
                const char *val = eq + 1;
                size_t vlen = (size_t)((tok + len) - val);
                set_scan_var(st, tok, nlen, val, vlen);
                if (vlen > 0 && val[0] == '/') {
                    inspect_path_token(val, vlen, false, true, &st->immediate_block, &st->has_protected_ref);
                }
            }
        }

        if (str_equals(base, base_len, "eval")) {
            st->in_eval_cmd = true;
            st->eval_cmd_pos = true;
            st->saw_any_cmd = true;
            st->expect_subcmd = false;
            *cmd_pos = false;
            return;
        }

        bool is_decl_word = str_equals(tok, len, "export") || str_equals(tok, len, "local") ||
                            str_equals(tok, len, "readonly") || str_equals(tok, len, "declare");
        bool keep_cmd_pos = false;
        if (is_wrapper_bin_tok(base, base_len) ||
            is_shell_cmd_prefix_word(tok, len) ||
            is_env_assignment_tok(tok, len)) {
            keep_cmd_pos = true;
        } else if (st->expect_subcmd && (tok[0] == '-' || is_all_digits(tok, len))) {
            keep_cmd_pos = true;
        }

        if (!keep_cmd_pos) {
            st->saw_any_cmd = true;
            if (str_equals(base, base_len, "dd")) {
                st->saw_dd = true;
                st->has_non_readonly_cmd = true;
            } else if (str_equals(base, base_len, "mount")) {
                st->saw_mount = true;
                st->saw_ln_or_mount = true;
                st->has_non_readonly_cmd = true;
            } else if (str_equals(base, base_len, "cd")) {
                st->saw_cd = true;
                st->has_non_readonly_cmd = true;
            } else if (str_equals(base, base_len, "ln")) {
                st->in_ln_cmd = true;
                st->saw_ln_or_mount = true;
                st->has_non_readonly_cmd = true;
            } else if (str_equals(base, base_len, "cp")) {
                st->in_cp_cmd = true;
                st->cp_expect_target_dir = false;
                st->cp_target_unsafe = false;
                st->cp_end_of_opts = false;
                st->cp_pos_count = 0;
                st->cp_last_pos_safe = false;
            } else if (str_equals(base, base_len, "find")) {
                st->in_find_cmd = true;
            } else if (is_shell_bin_tok(base, base_len)) {
                st->saw_shell = true;
            } else if (!is_readonly_cmd_tok(base, base_len) &&
                       !is_shell_benign_builtin(tok, len)) {
                st->has_non_readonly_cmd = true;
            }
        }

        // Check command-position token for /dev/block (unconditionally blocked),
        // without treating e.g. /system/bin/ls itself as a protected target.
        if (tok[0] == '/') {
            inspect_path_token(tok, len, true, standalone_arg, &st->immediate_block, &st->has_protected_ref);
        }

        if (keep_cmd_pos) {
            st->expect_subcmd = is_wrapper_bin_tok(base, base_len) || is_decl_word || st->expect_subcmd;
            *cmd_pos = true;
        } else {
            st->expect_subcmd = false;
            *cmd_pos = false;
        }
        return;
    }

    (void)depth;
    // Argument position checks
    if (st->saw_shell) {
        if (tok[0] == '-' && len >= 2 && memchr(tok + 1, 'c', len - 1) != NULL) {
            st->expect_shell_script = true;
            st->saw_shell = false;
        } else if (tok[0] != '-') {
            // Non-option script path passed to shell (e.g. `sh /sdcard/script.sh`)
            st->has_non_readonly_cmd = true;
        }
    }

    if (st->in_find_cmd) {
        if (str_equals(tok, len, "-delete") ||
            str_equals(tok, len, "-fls") ||
            (len >= 7 && memcmp(tok, "-fprint", 7) == 0)) {
            st->has_non_readonly_cmd = true;
        } else if (str_equals(tok, len, "-exec") || str_equals(tok, len, "-execdir") ||
                   str_equals(tok, len, "-ok") || str_equals(tok, len, "-okdir")) {
            st->has_non_readonly_cmd = true;
            st->expect_find_exec_cmd = true;
            *cmd_pos = true;
            return;
        }
    }

    if (st->in_cp_cmd) {
        if (st->cp_expect_target_dir) {
            st->cp_expect_target_dir = false;
            if (!is_safe_cp_dest_token(tok, len)) {
                st->cp_target_unsafe = true;
            }
        } else if (!st->cp_end_of_opts && str_equals(tok, len, "--")) {
            st->cp_end_of_opts = true;
        } else if (!st->cp_end_of_opts && tok[0] == '-') {
            if (str_equals(tok, len, "-t") || str_equals(tok, len, "--target-directory")) {
                st->cp_expect_target_dir = true;
            } else if (len >= 19 && memcmp(tok, "--target-directory=", 19) == 0) {
                if (!is_safe_cp_dest_token(tok + 19, len - 19)) {
                    st->cp_target_unsafe = true;
                }
            } else if (tok[1] == 't' && len > 2) {
                if (!is_safe_cp_dest_token(tok + 2, len - 2)) {
                    st->cp_target_unsafe = true;
                }
            }
        } else {
            st->cp_pos_count++;
            st->cp_last_pos_safe = is_safe_cp_dest_token(tok, len);
        }
    }

    if (st->in_ln_cmd) {
        if (contains_dotdot_segment(tok, len)) {
            st->immediate_block = true;
        }
        if (tok[0] == '/') {
            bool ln_dev = false;
            bool ln_prot = false;
            inspect_path_token(tok, len, false, true, &ln_dev, &ln_prot);
            if (ln_dev || ln_prot) st->immediate_block = true;
        }
    }

    if (len >= 3 && memcmp(tok, "of=", 3) == 0) {
        const char *val = tok + 3;
        size_t vlen = len - 3;
        if (vlen > 0 && val[0] == '/') {
            char norm[PATH_MAX];
            if (!normalize_abs_path(val, vlen, norm, sizeof(norm)) ||
                path_matches_root(norm, "/dev") ||
                is_normalized_protected_path(norm, NULL)) {
                st->saw_of_dangerous = true;
            } else {
                char real_norm[PATH_MAX];
                if (resolve_realpath_with_ancestor(norm, real_norm, sizeof(real_norm)) &&
                    (path_matches_root(real_norm, "/dev") || is_normalized_protected_path(real_norm, NULL))) {
                    st->saw_of_dangerous = true;
                }
            }
        }
    }

    if (has_remount_opt(tok, len)) st->saw_remount = true;
    if (has_rw_mount_opt(tok, len)) st->saw_rw = true;

    if (tok[0] == '/') {
        inspect_path_token(tok, len, false, true, &st->immediate_block, &st->has_protected_ref);
    } else {
        const char *eq = memchr(tok, '=', len);
        if (eq) {
            const char *val = eq + 1;
            size_t vlen = (size_t)((tok + len) - val);
            if (vlen > 0 && val[0] == '/') {
                inspect_path_token(val, vlen, false, true, &st->immediate_block, &st->has_protected_ref);
            }
        }
    }
}

static bool is_shell_sep_char(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\r' ||
           c == ';' || c == '|' || c == '&' || c == '(' || c == ')' ||
           c == '`' || c == '<' || c == '>';
}

static bool is_cmd_boundary_char(char c) {
    return c == ';' || c == '|' || c == '&' || c == '(' || c == '`' || c == '\n';
}

static bool is_var_start_char(char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
}

static bool is_var_body_char(char c) {
    return is_var_start_char(c) || (c >= '0' && c <= '9');
}

static bool append_tok_bytes(char *tokbuf, size_t cap, size_t *toklen, const char *src, size_t n,
                             hostexec_scan_state_t *st) {
    if (n > cap - 1u - *toklen) {
        st->immediate_block = true;
        return false;
    }
    if (n > 0) memcpy(tokbuf + *toklen, src, n);
    *toklen += n;
    tokbuf[*toklen] = '\0';
    return true;
}

static size_t find_matching_paren(const char *s, size_t len, size_t start) {
    int pdepth = 1;
    bool sq = false, dq = false;
    for (size_t i = start; i < len; i++) {
        char c = s[i];
        if (sq) {
            if (c == '\'') sq = false;
            continue;
        }
        if (c == '\\' && i + 1 < len) {
            i++;
            continue;
        }
        if (dq) {
            if (c == '"') dq = false;
            else if (c == '$' && i + 1 < len && s[i + 1] == '(') { pdepth++; i++; }
            continue;
        }
        if (c == '\'') sq = true;
        else if (c == '"') dq = true;
        else if (c == '(') pdepth++;
        else if (c == ')') {
            pdepth--;
            if (pdepth == 0) return i;
        }
    }
    return len;
}

static size_t consume_var_expansion(const char *s, size_t len, size_t pos,
                                    char *tokbuf, size_t cap, size_t *toklen,
                                    hostexec_scan_state_t *st) {
    // pos points at '$'
    if (pos + 1 >= len) {
        append_tok_bytes(tokbuf, cap, toklen, "$", 1, st);
        return pos + 1;
    }
    if (s[pos + 1] == '{') {
        size_t ns = pos + 2;
        if (ns < len && is_var_start_char(s[ns])) {
            size_t ne = ns + 1;
            while (ne < len && is_var_body_char(s[ne])) ne++;
            size_t close = ne;
            int bdepth = 1;
            while (close < len && bdepth > 0) {
                if (s[close] == '\\' && close + 1 < len) {
                    close += 2;
                    continue;
                }
                if (s[close] == '{') bdepth++;
                else if (s[close] == '}') {
                    bdepth--;
                    if (bdepth == 0) break;
                }
                close++;
            }
            if (close < len && s[close] == '}') {
                const hostexec_var_t *v = find_scan_var(st, s + ns, ne - ns);
                if (v != NULL && v->val_len > 0) {
                    append_tok_bytes(tokbuf, cap, toklen, v->val, v->val_len, st);
                } else if (v == NULL && ne + 1 < close &&
                           ((s[ne] == ':' && (s[ne + 1] == '-' || s[ne + 1] == '=')) || s[ne] == '-')) {
                    size_t fb_start = (s[ne] == ':') ? ne + 2 : ne + 1;
                    append_tok_bytes(tokbuf, cap, toklen, s + fb_start, close - fb_start, st);
                } else {
                    append_tok_bytes(tokbuf, cap, toklen, s + pos, close + 1 - pos, st);
                }
                return close + 1;
            }
        }
        append_tok_bytes(tokbuf, cap, toklen, "${", 2, st);
        return pos + 2;
    }
    if (is_var_start_char(s[pos + 1])) {
        size_t ne = pos + 2;
        while (ne < len && is_var_body_char(s[ne])) ne++;
        const hostexec_var_t *v = find_scan_var(st, s + pos + 1, ne - (pos + 1));
        if (v != NULL) {
            append_tok_bytes(tokbuf, cap, toklen, v->val, v->val_len, st);
        } else {
            append_tok_bytes(tokbuf, cap, toklen, s + pos, ne - pos, st);
        }
        return ne;
    }
    append_tok_bytes(tokbuf, cap, toklen, "$", 1, st);
    return pos + 1;
}

static void flush_shell_token(char *tokbuf, size_t *toklen, bool saw_quote,
                              bool *cmd_pos, hostexec_scan_state_t *st, int depth) {
    if (*toklen == 0 && !saw_quote) return;
    if (*toklen == 0) {
        // Quoted empty token ("") still advances command/arg position if not a redirect
        *cmd_pos = false;
        return;
    }
    if (st->expect_shell_script) {
        st->expect_shell_script = false;
        st->saw_shell = false;
        if (depth >= HOSTEXEC_MAX_SHELL_DEPTH) {
            st->immediate_block = true;
            *toklen = 0;
            tokbuf[0] = '\0';
            return;
        }
        bool saved_eval = st->in_eval_cmd;
        st->in_eval_cmd = false;
        scan_shell_string(tokbuf, *toklen, true, true, st, depth + 1);
        st->in_eval_cmd = saved_eval;
        if (saved_eval) st->eval_cmd_pos = false;
        *cmd_pos = false;
        *toklen = 0;
        tokbuf[0] = '\0';
        return;
    }
    if (st->in_eval_cmd) {
        if (depth >= HOSTEXEC_MAX_SHELL_DEPTH) {
            st->immediate_block = true;
            *toklen = 0;
            tokbuf[0] = '\0';
            return;
        }
        bool start_pos = st->eval_cmd_pos;
        bool saved_eval = st->in_eval_cmd;
        st->in_eval_cmd = false;
        bool next_pos = scan_shell_string(tokbuf, *toklen, start_pos, true, st, depth + 1);
        st->in_eval_cmd = saved_eval;
        st->eval_cmd_pos = next_pos;
        *cmd_pos = false;
        *toklen = 0;
        tokbuf[0] = '\0';
        return;
    }
    inspect_single_token(tokbuf, *toklen, true, cmd_pos, st, depth);
    *toklen = 0;
    tokbuf[0] = '\0';
}

static size_t scan_backtick_subshell(const char *s, size_t len, size_t open_tick_idx,
                                     bool start_in_cmd_pos, bool was_cmd_pos,
                                     hostexec_scan_state_t *st, int depth) {
    st->has_multiple_cmds = true;
    if (was_cmd_pos) st->has_non_readonly_cmd = true;
    size_t bt_end = open_tick_idx + 1u;
    while (bt_end < len && s[bt_end] != '`') {
        if (s[bt_end] == '\\' && bt_end + 1u < len) bt_end += 2u;
        else bt_end++;
    }
    if (depth >= HOSTEXEC_MAX_SHELL_DEPTH) {
        st->immediate_block = true;
        return len;
    }
    size_t raw_len = bt_end - (open_tick_idx + 1u);
    char stack_buf[1024];
    char *inner = (raw_len + 1u <= sizeof(stack_buf)) ? stack_buf : malloc(raw_len + 1u);
    if (!inner) {
        st->immediate_block = true;
        return len;
    }
    size_t out_len = 0;
    size_t j = open_tick_idx + 1u;
    while (j < bt_end) {
        char ch = s[j];
        if (ch == '\\' && j + 1u < bt_end) {
            char nx = s[j + 1u];
            if (nx == '$' || nx == '`' || nx == '\\') {
                inner[out_len++] = nx;
                j += 2u;
                continue;
            }
        }
        inner[out_len++] = ch;
        j++;
    }
    inner[out_len] = '\0';
    (void)scan_shell_string(inner, out_len, start_in_cmd_pos, false, st, depth + 1);
    if (inner != stack_buf) free(inner);
    return (bt_end < len) ? (bt_end + 1u) : len;
}

static bool scan_shell_string(const char *s, size_t len, bool start_in_cmd_pos,
                              bool standalone_arg, hostexec_scan_state_t *st, int depth) {
    (void)standalone_arg;
    bool cmd_pos = start_in_cmd_pos;
    char tokbuf[HOSTEXEC_MAX_TOK_LEN];
    size_t toklen = 0;
    tokbuf[0] = '\0';
    bool saw_quote = false;
    size_t i = 0;

    while (i < len && !st->immediate_block) {
        char c = s[i];

        if (c == '\'') {
            saw_quote = true;
            i++;
            while (i < len && s[i] != '\'') {
                if (!append_tok_bytes(tokbuf, sizeof(tokbuf), &toklen, &s[i], 1, st)) return cmd_pos;
                i++;
            }
            if (i < len && s[i] == '\'') i++;
            continue;
        }

        if (c == '"') {
            saw_quote = true;
            i++;
            while (i < len && s[i] != '"' && !st->immediate_block) {
                char dc = s[i];
                if (dc == '\\' && i + 1 < len) {
                    char nc = s[i + 1];
                    if (nc == '"' || nc == '\\' || nc == '$' || nc == '`') {
                        if (!append_tok_bytes(tokbuf, sizeof(tokbuf), &toklen, &nc, 1, st)) return cmd_pos;
                        i += 2;
                        continue;
                    }
                    if (!append_tok_bytes(tokbuf, sizeof(tokbuf), &toklen, &s[i], 2, st)) return cmd_pos;
                    i += 2;
                    continue;
                }
                if (dc == '$' && i + 1 < len && s[i + 1] == '(') {
                    st->has_multiple_cmds = true;
                    if (cmd_pos && !is_env_assignment_prefix(tokbuf, toklen)) {
                        st->has_non_readonly_cmd = true;
                    }
                    if (depth >= HOSTEXEC_MAX_SHELL_DEPTH) {
                        st->immediate_block = true;
                        return cmd_pos;
                    }
                    size_t sub_end = find_matching_paren(s, len, i + 2);
                    scan_shell_string(s + i + 2, sub_end - (i + 2), true, false, st, depth + 1);
                    i = (sub_end < len) ? (sub_end + 1) : len;
                    continue;
                }
                if (dc == '`') {
                    bool was_cmd_pos = cmd_pos && !is_env_assignment_prefix(tokbuf, toklen);
                    i = scan_backtick_subshell(s, len, i, true, was_cmd_pos, st, depth);
                    continue;
                }
                if (dc == '$') {
                    i = consume_var_expansion(s, len, i, tokbuf, sizeof(tokbuf), &toklen, st);
                    continue;
                }
                if (!append_tok_bytes(tokbuf, sizeof(tokbuf), &toklen, &dc, 1, st)) return cmd_pos;
                i++;
            }
            if (i < len && s[i] == '"') i++;
            continue;
        }

        if (c == '\\' && i + 1 < len) {
            if (!append_tok_bytes(tokbuf, sizeof(tokbuf), &toklen, &s[i + 1], 1, st)) return cmd_pos;
            i += 2;
            continue;
        }

        if (c == '$' && i + 1 < len && s[i + 1] == '(') {
            bool was_cmd_pos = cmd_pos && !is_env_assignment_prefix(tokbuf, toklen);
            flush_shell_token(tokbuf, &toklen, saw_quote, &cmd_pos, st, depth);
            saw_quote = false;
            finalize_pending_cp(st);
            st->saw_boundary = true;
            st->has_multiple_cmds = true;
            if (was_cmd_pos) st->has_non_readonly_cmd = true;
            cmd_pos = true;
            st->expect_redir_target = false;
            i += 2;
            continue;
        }

        if (c == '$') {
            i = consume_var_expansion(s, len, i, tokbuf, sizeof(tokbuf), &toklen, st);
            continue;
        }

        if (c == '`') {
            bool was_cmd_pos = cmd_pos && !is_env_assignment_prefix(tokbuf, toklen);
            flush_shell_token(tokbuf, &toklen, saw_quote, &cmd_pos, st, depth);
            saw_quote = false;
            finalize_pending_cp(st);
            st->saw_boundary = true;
            i = scan_backtick_subshell(s, len, i, true, was_cmd_pos, st, depth);
            cmd_pos = false;
            st->expect_redir_target = false;
            continue;
        }

        if (c == '>') {
            if (!saw_quote && toklen > 0 && is_all_digits(tokbuf, toklen)) {
                toklen = 0;
                tokbuf[0] = '\0';
            } else {
                flush_shell_token(tokbuf, &toklen, saw_quote, &cmd_pos, st, depth);
                saw_quote = false;
            }
            i++;
            if (i < len && s[i] == '>') i++;
            if (i < len && s[i] == '&') {
                i++;
                st->expect_redir_target = false;
            } else {
                st->expect_redir_target = true;
            }
            continue;
        }

        if (is_shell_sep_char(c)) {
            bool was_cmd_pos = cmd_pos && !is_env_assignment_prefix(tokbuf, toklen);
            flush_shell_token(tokbuf, &toklen, saw_quote, &cmd_pos, st, depth);
            saw_quote = false;
            if (is_cmd_boundary_char(c)) {
                if (c == '`' && was_cmd_pos) st->has_non_readonly_cmd = true;
                finalize_pending_cp(st);
                if (st->saw_any_cmd) st->saw_boundary = true;
                cmd_pos = true;
                st->expect_redir_target = false;
                st->expect_shell_script = false;
                st->saw_shell = false;
                st->in_eval_cmd = false;
                st->eval_cmd_pos = false;
            }
            i++;
            continue;
        }

        if (!append_tok_bytes(tokbuf, sizeof(tokbuf), &toklen, &c, 1, st)) return cmd_pos;
        i++;
    }

    if (!st->immediate_block) {
        flush_shell_token(tokbuf, &toklen, saw_quote, &cmd_pos, st, depth);
    }
    return cmd_pos;
}

bool rootd_is_destructive_command(uint32_t argc, char **argv) {
    if (argc == 0 || !argv || !argv[0]) return true;

    size_t total_bytes = 0;
    for (uint32_t i = 0; i < argc; i++) {
        if (!argv[i]) return true;
        size_t alen = strlen(argv[i]);
        if (alen + 1u > HOSTEXEC_MAX_TOTAL_ARGV_BYTES - total_bytes) {
            return true;
        }
        total_bytes += alen + 1u;
    }

    hostexec_scan_state_t st;
    memset(&st, 0, sizeof(st));
    bool next_arg_cmd_pos = true;

    for (uint32_t i = 0; i < argc && !st.immediate_block; i++) {
        const char *arg = argv[i];
        size_t alen = strlen(arg);
        bool has_shell_meta = false;
        for (size_t k = 0; k < alen; k++) {
            if (is_shell_sep_char(arg[k])) {
                has_shell_meta = true;
                break;
            }
        }

        if (st.expect_shell_script) {
            st.expect_shell_script = false;
            st.saw_shell = false;
            bool saved_eval = st.in_eval_cmd;
            st.in_eval_cmd = false;
            scan_shell_string(arg, alen, true, !has_shell_meta, &st, 0);
            st.in_eval_cmd = saved_eval;
            if (saved_eval) st.eval_cmd_pos = false;
            next_arg_cmd_pos = false;
            continue;
        }

        if (st.in_eval_cmd) {
            bool saved_eval = st.in_eval_cmd;
            st.in_eval_cmd = false;
            st.eval_cmd_pos = scan_shell_string(arg, alen, st.eval_cmd_pos, !has_shell_meta, &st, 0);
            st.in_eval_cmd = saved_eval;
            next_arg_cmd_pos = false;
            continue;
        }

        if (has_shell_meta) {
            scan_shell_string(arg, alen, next_arg_cmd_pos, false, &st, 0);
            next_arg_cmd_pos = st.expect_subcmd || st.expect_find_exec_cmd;
        } else {
            bool cmd_pos = next_arg_cmd_pos || st.expect_subcmd || st.expect_find_exec_cmd;
            inspect_single_token(arg, alen, true, &cmd_pos, &st, 0);
            next_arg_cmd_pos = cmd_pos;
        }
    }

    finalize_pending_cp(&st);
    if (st.immediate_block) return true;
    if (st.saw_dd && st.saw_of_dangerous) return true;
    if (st.saw_mount && st.saw_remount && st.saw_rw) st.has_non_readonly_cmd = true;
    if (st.saw_ln_or_mount && st.has_multiple_cmds) return true;
    if (st.has_non_readonly_cmd && st.has_protected_ref) return true;
    return false;
}

static int open_safe_shared_cwd_fd(const char *cwd) {
    if (!cwd || cwd[0] != '/' || contains_dotdot_segment(cwd, strlen(cwd))) return -1;
    char norm[PATH_MAX];
    if (!normalize_abs_path(cwd, strlen(cwd), norm, sizeof(norm))) return -1;

    static const char *allowed_bases[] = {
        "/storage/emulated/0",
        "/sdcard",
        "/mnt/sdcard",
        "/storage"
    };
    const char *matched_base = NULL;
    const char *rel = NULL;
    for (size_t i = 0; i < sizeof(allowed_bases) / sizeof(allowed_bases[0]); i++) {
        const char *b = allowed_bases[i];
        size_t blen = strlen(b);
        if (strncmp(norm, b, blen) == 0 && (norm[blen] == '\0' || norm[blen] == '/')) {
            matched_base = b;
            rel = (norm[blen] == '\0') ? "." : (norm + blen + 1);
            break;
        }
    }
    if (!matched_base) return -1;

    char base_real[PATH_MAX];
    if (realpath(matched_base, base_real) == NULL) return -1;
    if (!path_matches_root(base_real, "/sdcard") &&
        !path_matches_root(base_real, "/storage") &&
        !path_matches_root(base_real, "/mnt/sdcard")) {
        return -1;
    }

    int base_fd = open(base_real, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (base_fd < 0) return -1;

    int cwd_fd = openat2_beneath_no_symlinks(base_fd, (rel && *rel) ? rel : ".", O_RDONLY | O_DIRECTORY);
    close(base_fd);
    if (cwd_fd < 0) return -1;

    char fd_link[64], final_real[PATH_MAX];
    snprintf(fd_link, sizeof(fd_link), "/proc/self/fd/%d", cwd_fd);
    ssize_t rl = readlink(fd_link, final_real, sizeof(final_real) - 1);
    if (rl <= 0) {
        close(cwd_fd);
        return -1;
    }
    final_real[rl] = '\0';
    if ((!path_matches_root(final_real, "/sdcard") &&
         !path_matches_root(final_real, "/storage") &&
         !path_matches_root(final_real, "/mnt/sdcard")) ||
        is_normalized_protected_path(final_real, NULL)) {
        close(cwd_fd);
        return -1;
    }
    return cwd_fd;
}

static unsigned long statvfs_to_mount_flags(const struct statvfs *sv) {
    unsigned long f = 0;
    if (sv->f_flag & ST_NOSUID) f |= MS_NOSUID;
    if (sv->f_flag & ST_NODEV) f |= MS_NODEV;
    if (sv->f_flag & ST_NOEXEC) f |= MS_NOEXEC;
    if (sv->f_flag & ST_NOATIME) f |= MS_NOATIME;
    if (sv->f_flag & ST_NODIRATIME) f |= MS_NODIRATIME;
    if (sv->f_flag & ST_RELATIME) f |= MS_RELATIME;
#if defined(ST_NOSYMFOLLOW) && defined(MS_NOSYMFOLLOW)
    if (sv->f_flag & ST_NOSYMFOLLOW) f |= MS_NOSYMFOLLOW;
#endif
    return f;
}

static int try_mount_setattr_ro(const char *path, unsigned int flags) {
#if defined(__NR_mount_setattr) && defined(MOUNT_ATTR_RDONLY)
    struct mount_attr attr;
    memset(&attr, 0, sizeof(attr));
    attr.attr_set = MOUNT_ATTR_RDONLY;
    return (int)syscall(__NR_mount_setattr, AT_FDCWD, path, flags, &attr, sizeof(attr));
#else
    (void)path;
    (void)flags;
    errno = ENOSYS;
    return -1;
#endif
}

static void remount_single_mnt_ro(const char *path) {
    if (try_mount_setattr_ro(path, 0) == 0) return;
    unsigned long extra_flags = 0;
    struct statvfs sv;
    if (statvfs(path, &sv) == 0) extra_flags = statvfs_to_mount_flags(&sv);
    (void)mount(NULL, path, NULL, MS_REMOUNT | MS_BIND | MS_RDONLY | extra_flags, NULL);
}

static void unescape_mountinfo_path(const char *src, char *dst, size_t cap) {
    size_t di = 0;
    for (size_t si = 0; src[si] != '\0' && di + 1 < cap; si++) {
        if (src[si] == '\\' &&
            src[si + 1] >= '0' && src[si + 1] <= '7' &&
            src[si + 2] >= '0' && src[si + 2] <= '7' &&
            src[si + 3] >= '0' && src[si + 3] <= '7') {
            int val = ((src[si + 1] - '0') << 6) |
                      ((src[si + 2] - '0') << 3) |
                      (src[si + 3] - '0');
            dst[di++] = (char)val;
            si += 3;
        } else {
            dst[di++] = src[si];
        }
    }
    dst[di] = '\0';
}

static void remount_remaining_rw_submounts_ro(const char *const *ro_roots, size_t root_cnt) {
    FILE *fp = fopen("/proc/self/mountinfo", "re");
    if (!fp) return;

    enum { MAX_RW_SUBMOUNTS = 64 };
    char *rw_mnts[MAX_RW_SUBMOUNTS];
    size_t rw_cnt = 0;
    char line[8192];

    while (fgets(line, sizeof(line), fp) != NULL && rw_cnt < MAX_RW_SUBMOUNTS) {
        char *p = line;
        char *fields[6] = {NULL};
        int fi = 0;
        while (*p && fi < 6) {
            while (*p == ' ' || *p == '\t') p++;
            if (!*p || *p == '\n') break;
            fields[fi++] = p;
            while (*p && *p != ' ' && *p != '\t' && *p != '\n') p++;
            if (*p) *p++ = '\0';
        }
        if (fi < 6) continue;
        const char *opts = fields[5];
        if (!(strcmp(opts, "rw") == 0 || strncmp(opts, "rw,", 3) == 0)) continue;

        char mnt[PATH_MAX];
        unescape_mountinfo_path(fields[4], mnt, sizeof(mnt));
        bool matched = false;
        for (size_t i = 0; i < root_cnt; i++) {
            if (path_matches_root(mnt, ro_roots[i])) {
                matched = true;
                break;
            }
        }
        if (!matched) continue;

        bool dup = false;
        for (size_t k = 0; k < rw_cnt; k++) {
            if (strcmp(rw_mnts[k], mnt) == 0) {
                dup = true;
                break;
            }
        }
        if (dup) continue;
        char *copy = strdup(mnt);
        if (copy) rw_mnts[rw_cnt++] = copy;
    }
    fclose(fp);

    for (size_t i = 0; i < rw_cnt; i++) {
        remount_single_mnt_ro(rw_mnts[i]);
        free(rw_mnts[i]);
    }
}

static void harden_host_child_mount_ns(void) {
    if (unshare(CLONE_NEWNS) != 0) _exit(126);
    if (mount(NULL, "/", NULL, MS_REC | MS_SLAVE, NULL) != 0) _exit(126);

    static const char *ro_roots[] = {
        "/system", "/vendor", "/product", "/odm", "/apex", "/system_ext",
        "/data/system", "/data/data", "/data/user", "/data/misc", "/data/app",
        "/data_mirror"
    };
    char seen[sizeof(ro_roots) / sizeof(ro_roots[0])][PATH_MAX];
    size_t seen_cnt = 0;

    // Pass 1: recursively mark writable protected roots read-only without hiding submounts.
    for (size_t i = 0; i < sizeof(ro_roots) / sizeof(ro_roots[0]); i++) {
        struct stat st;
        if (stat(ro_roots[i], &st) != 0 || !S_ISDIR(st.st_mode)) continue;
        char rp[PATH_MAX];
        if (realpath(ro_roots[i], rp) == NULL) continue;
        bool dup = false;
        for (size_t k = 0; k < seen_cnt; k++) {
            if (strcmp(seen[k], rp) == 0) { dup = true; break; }
        }
        if (dup) continue;
        snprintf(seen[seen_cnt++], PATH_MAX, "%s", rp);

        struct statvfs sv;
        if (statvfs(rp, &sv) == 0 && (sv.f_flag & ST_RDONLY) != 0) continue;
        if (try_mount_setattr_ro(rp, AT_RECURSIVE) == 0) continue;
        if (mount(rp, rp, NULL, MS_BIND | MS_REC, NULL) != 0) continue;
        if (try_mount_setattr_ro(rp, AT_RECURSIVE) != 0) {
            remount_single_mnt_ro(rp);
        }
    }

    // Pass 2: catch any writable submounts under read-only tops or on legacy kernels.
    remount_remaining_rw_submounts_ro(ro_roots, sizeof(ro_roots) / sizeof(ro_roots[0]));

    // Pass 3: mask /dev/block behind an empty read-only 0000 tmpfs.
    struct stat blk_st;
    if (stat("/dev/block", &blk_st) == 0 && S_ISDIR(blk_st.st_mode)) {
        (void)mount("tmpfs", "/dev/block", "tmpfs",
                    MS_RDONLY | MS_NOSUID | MS_NOEXEC | MS_NODEV, "size=4k,mode=0000");
    }
}

static void send_host_exit_code(int sock_fd, int rc) {
    int32_t net_rc = (int32_t)htonl((uint32_t)rc);
    marks_send_frame(sock_fd, MARKS_FRAME_EXIT, &net_rc, 4);
}

static void send_host_exit(int sock_fd, int status) {
    int rc = 127;
    if (WIFEXITED(status)) rc = WEXITSTATUS(status);
    else if (WIFSIGNALED(status)) rc = 128 + WTERMSIG(status);
    send_host_exit_code(sock_fd, rc);
}

static long long hostexec_mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000L);
}

static void reap_child_bounded(pid_t cpid, int *status_out, int grace_ms) {
    int st = 0;
    long long deadline = hostexec_mono_ms() + grace_ms;
    for (;;) {
        pid_t w = waitpid(cpid, &st, WNOHANG);
        if (w == cpid || (w < 0 && errno != EINTR)) {
            if (status_out) *status_out = st;
            return;
        }
        if (hostexec_mono_ms() >= deadline) break;
        usleep(10000);
    }
    kill(-cpid, SIGKILL);
    kill(-cpid, SIGCONT);
    long long kill_deadline = hostexec_mono_ms() + 500;
    for (;;) {
        pid_t w = waitpid(cpid, &st, WNOHANG);
        if (w == cpid || (w < 0 && errno != EINTR)) {
            if (status_out) *status_out = st;
            return;
        }
        if (hostexec_mono_ms() >= kill_deadline) break;
        usleep(10000);
    }
    if (status_out) *status_out = 9;
}

static void install_host_exec_seccomp(void) {
#if defined(__aarch64__) && defined(SECCOMP_MODE_FILTER)
    static const int blocked_nrs[] = {
#ifdef __NR_setns
        __NR_setns,
#endif
#ifdef __NR_unshare
        __NR_unshare,
#endif
#ifdef __NR_mount
        __NR_mount,
#endif
#ifdef __NR_umount2
        __NR_umount2,
#endif
#ifdef __NR_pivot_root
        __NR_pivot_root,
#endif
#ifdef __NR_chroot
        __NR_chroot,
#endif
#ifdef __NR_init_module
        __NR_init_module,
#endif
#ifdef __NR_finit_module
        __NR_finit_module,
#endif
#ifdef __NR_delete_module
        __NR_delete_module,
#endif
#ifdef __NR_reboot
        __NR_reboot,
#endif
#ifdef __NR_kexec_load
        __NR_kexec_load,
#endif
#ifdef __NR_kexec_file_load
        __NR_kexec_file_load,
#endif
#ifdef __NR_mount_setattr
        __NR_mount_setattr,
#endif
#ifdef __NR_open_tree
        __NR_open_tree,
#endif
#ifdef __NR_move_mount
        __NR_move_mount,
#endif
#ifdef __NR_fsopen
        __NR_fsopen,
#endif
#ifdef __NR_fsconfig
        __NR_fsconfig,
#endif
#ifdef __NR_fsmount
        __NR_fsmount,
#endif
#ifdef __NR_fspick
        __NR_fspick,
#endif
#ifdef __NR_bpf
        __NR_bpf,
#endif
    };
    const size_t n_blocked = sizeof(blocked_nrs) / sizeof(blocked_nrs[0]);
    if (n_blocked == 0) return;

    struct sock_filter filter[64];
    size_t idx = 0;
    filter[idx++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, (uint32_t)offsetof(struct seccomp_data, arch));
    filter[idx++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0);
    filter[idx++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA));
    filter[idx++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, (uint32_t)offsetof(struct seccomp_data, nr));
    for (size_t i = 0; i < n_blocked; i++) {
        filter[idx++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)blocked_nrs[i], 0, 1);
        filter[idx++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA));
    }
    filter[idx++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);

    struct sock_fprog prog = {
        .len = (unsigned short)idx,
        .filter = filter,
    };
    (void)prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
    (void)prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog);
#endif
}

static void exec_host_child(const char *cwd, char **argv) {
    harden_host_child_mount_ns();
    rootd_apply_android_groups();
    unsetenv("LD_PRELOAD");
    unsetenv("LD_LIBRARY_PATH");
    setenv("PATH", HOST_EXEC_PATH, 1);
    int cwd_fd = open_safe_shared_cwd_fd(cwd);
    if (cwd_fd >= 0) {
        if (fchdir(cwd_fd) != 0) {}
        close(cwd_fd);
    }
    install_host_exec_seccomp();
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
    if (cpid < 0) {
        close(master);
        static const char msg[] = "asu: fork failed\n";
        marks_send_frame(sock_fd, MARKS_FRAME_STDERR, msg, sizeof(msg) - 1);
        send_host_exit_code(sock_fd, 127);
        return;
    }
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
    bool sock_open = true;
    while (master >= 0) {
        struct pollfd pfds[2] = {
            { .fd = master, .events = POLLIN, .revents = 0 },
            { .fd = sock_fd, .events = POLLIN, .revents = 0 }
        };
        int prc = poll(pfds, 2, 1000);
        if (prc < 0) { if (errno == EINTR) continue; break; }
        if (prc == 0) continue;
        if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(master, buf, sizeof(buf));
            if (n > 0) {
                if (marks_send_frame(sock_fd, MARKS_FRAME_STDOUT, buf, (uint32_t)n) < 0) {
                    sock_open = false;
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
                sock_open = false;
                kill(-cpid, SIGHUP);
                break;
            }
            uint8_t *fb = fl2 ? malloc(fl2) : NULL;
            if (fl2 && (!fb || marks_read_all(sock_fd, fb, fl2) != 0)) {
                free(fb);
                sock_open = false;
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
    reap_child_bounded(cpid, &st, sock_open ? 1000 : 300);
    if (sock_open) send_host_exit(sock_fd, st);
}

static void run_host_pipe(int sock_fd, const char *cwd, char **argv) {
    int in_p[2], out_p[2], err_p[2];
    if (pipe2(in_p, O_CLOEXEC) < 0 || pipe2(out_p, O_CLOEXEC) < 0 || pipe2(err_p, O_CLOEXEC) < 0) _exit(127);

    pid_t cpid = fork();
    if (cpid < 0) {
        close(in_p[0]); close(in_p[1]);
        close(out_p[0]); close(out_p[1]);
        close(err_p[0]); close(err_p[1]);
        static const char msg[] = "asu: fork failed\n";
        marks_send_frame(sock_fd, MARKS_FRAME_STDERR, msg, sizeof(msg) - 1);
        send_host_exit_code(sock_fd, 127);
        return;
    }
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
    size_t in_q_len = 0, in_q_off = 0, in_q_cap = 0;
    bool in_eof_pending = false;
    bool sock_open = true;
    bool child_reaped = false;
    int child_status = 0;
    long long start_ms = hostexec_mono_ms();
    uint8_t buf[16384];

    while (out_fd >= 0 || err_fd >= 0) {
        if (!child_reaped) {
            int wst = 0;
            pid_t wp = waitpid(cpid, &wst, WNOHANG | WUNTRACED);
            if (wp == cpid) {
                if (WIFSTOPPED(wst)) {
                    kill(-cpid, SIGKILL);
                    kill(-cpid, SIGCONT);
                    static const char stop_msg[] = "asu: host-exec child stopped unexpectedly; terminated\n";
                    if (sock_open) marks_send_frame(sock_fd, MARKS_FRAME_STDERR, stop_msg, sizeof(stop_msg) - 1);
                    break;
                }
                child_reaped = true;
                child_status = wst;
            } else if (hostexec_mono_ms() - start_ms >= HOSTEXEC_PIPE_MAX_WALL_MS) {
                kill(-cpid, SIGKILL);
                kill(-cpid, SIGCONT);
                static const char tmo_msg[] = "asu: host-exec pipe timed out\n";
                if (sock_open) marks_send_frame(sock_fd, MARKS_FRAME_STDERR, tmo_msg, sizeof(tmo_msg) - 1);
                break;
            }
        }

        size_t queued = in_q_len - in_q_off;
        struct pollfd pfds[4] = {
            { .fd = out_fd, .events = POLLIN, .revents = 0 },
            { .fd = err_fd, .events = POLLIN, .revents = 0 },
            { .fd = sock_open ? sock_fd : -1,
              .events = (queued < HOSTEXEC_INQ_HIGH_WATER) ? POLLIN : 0,
              .revents = 0 },
            { .fd = (in_fd >= 0 && queued > 0) ? in_fd : -1, .events = POLLOUT, .revents = 0 }
        };
        int prc = poll(pfds, 4, 500);
        if (prc < 0) { if (errno == EINTR) continue; break; }
        if (prc == 0) continue;

        if (pfds[3].revents & (POLLOUT | POLLERR | POLLHUP)) {
            ssize_t w = write(in_fd, in_q + in_q_off, queued);
            if (w > 0) {
                in_q_off += (size_t)w;
                if (in_q_off >= in_q_len) {
                    in_q_len = in_q_off = 0;
                    if (in_q_cap > 256u * 1024u) {
                        free(in_q); in_q = NULL; in_q_cap = 0;
                    }
                    if (in_eof_pending) { close(in_fd); in_fd = -1; }
                }
            } else if (w < 0 && errno != EAGAIN && errno != EINTR) {
                free(in_q); in_q = NULL; in_q_len = in_q_off = in_q_cap = 0;
                close(in_fd); in_fd = -1;
            }
        }
        if (out_fd >= 0 && (pfds[0].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = read(out_fd, buf, sizeof(buf));
            if (n > 0) {
                if (marks_send_frame(sock_fd, MARKS_FRAME_STDOUT, buf, (uint32_t)n) < 0) {
                    sock_open = false;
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
                    sock_open = false;
                    kill(-cpid, SIGHUP); kill(-cpid, SIGKILL); break;
                }
            } else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                close(err_fd); err_fd = -1;
            }
        }
        if (sock_open && (pfds[2].revents & POLLIN)) {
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
                    if (fl2 > HOSTEXEC_INQ_HARD_CAP || rem > HOSTEXEC_INQ_HARD_CAP - fl2) {
                        free(fb);
                        sock_open = false;
                        static const char q_msg[] = "asu: stdin queue cap exceeded\n";
                        marks_send_frame(sock_fd, MARKS_FRAME_STDERR, q_msg, sizeof(q_msg) - 1);
                        kill(-cpid, SIGKILL); kill(-cpid, SIGCONT);
                        break;
                    }
                    if (in_q_off > 0 && rem > 0) {
                        memmove(in_q, in_q + in_q_off, rem);
                    }
                    in_q_len = rem;
                    in_q_off = 0;
                    if (rem + fl2 > in_q_cap) {
                        size_t new_cap = in_q_cap ? in_q_cap : 65536u;
                        while (new_cap < rem + fl2) {
                            if (new_cap > HOSTEXEC_INQ_HARD_CAP / 2u) {
                                new_cap = HOSTEXEC_INQ_HARD_CAP;
                                break;
                            }
                            new_cap *= 2u;
                        }
                        if (new_cap < rem + fl2) new_cap = rem + fl2;
                        uint8_t *nq = realloc(in_q, new_cap);
                        if (!nq) {
                            free(fb);
                            sock_open = false;
                            kill(-cpid, SIGKILL); kill(-cpid, SIGCONT);
                            break;
                        }
                        in_q = nq;
                        in_q_cap = new_cap;
                    }
                    memcpy(in_q + in_q_len, fb, fl2);
                    in_q_len += fl2;
                }
            } else if (ft == MARKS_FRAME_SIGNAL && fl2 >= 4) {
                int32_t nsig = 0;
                memcpy(&nsig, fb, 4);
                int sig = (int)ntohl((uint32_t)nsig);
                if (sig > 0 && sig < 32) kill(-cpid, sig);
            }
            free(fb);
        } else if (sock_open && (pfds[2].revents & (POLLHUP | POLLERR | POLLNVAL))) {
            sock_open = false;
            kill(-cpid, SIGHUP);
            kill(-cpid, SIGKILL);
            break;
        }
    }
    free(in_q);
    if (in_fd >= 0) close(in_fd);
    if (out_fd >= 0) close(out_fd);
    if (err_fd >= 0) close(err_fd);
    if (!child_reaped) {
        reap_child_bounded(cpid, &child_status, 500);
    }
    if (sock_open) send_host_exit(sock_fd, child_status);
}

void rootd_handle_host_exec_worker(int sock_fd, pid_t peer_pid) {
    rootd_set_socket_timeouts(sock_fd, HOSTEXEC_FRAME_IO_TIMEOUT_MS, HOSTEXEC_FRAME_IO_TIMEOUT_MS);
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
    if (argc == 0 || argc > MARKS_HOSTEXEC_MAX_ARGC) {
        static const char msg[] = "asu: invalid or too many arguments (max 256)\n";
        marks_send_frame(sock_fd, MARKS_FRAME_STDERR, msg, sizeof(msg) - 1);
        send_host_exit_code(sock_fd, 126);
        _exit(0);
    }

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
    if (rootd_is_destructive_command(argc, argv)) {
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
