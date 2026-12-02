// Zero-dependency C CLI client for MarkS app-bridge.sock (`libmarks_bridge.so`).
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "marks_proto.h"

#include <errno.h>
#include <fcntl.h>
#include <libgen.h>
#include <limits.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

typedef struct { char *data; size_t len, cap; } buf_t;

static bool buf_append(buf_t *b, const void *src, size_t n) {
    if (b->len + n + 1 > b->cap) {
        size_t nc = b->cap ? b->cap * 2 : 1024;
        while (nc < b->len + n + 1) nc *= 2;
        if (nc > MARKS_BRIDGE_MAX_BINARY + 65536u) return false;
        char *p = realloc(b->data, nc);
        if (!p) return false;
        b->data = p; b->cap = nc;
    }
    memcpy(b->data + b->len, src, n);
    b->len += n;
    b->data[b->len] = '\0';
    return true;
}

static bool buf_appends(buf_t *b, const char *s) { return buf_append(b, s, strlen(s)); }

static bool buf_append_json_str(buf_t *b, const char *s) {
    if (!buf_appends(b, "\"")) return false;
    for (const unsigned char *p = (const unsigned char *)s; *p; p++) {
        if (*p == '"' || *p == '\\') {
            char esc[2] = { '\\', (char)*p };
            if (!buf_append(b, esc, 2)) return false;
        } else if (*p < 0x20) {
            char esc[8];
            int n = snprintf(esc, sizeof(esc), "\\u%04x", *p);
            if (!buf_append(b, esc, (size_t)n)) return false;
        } else if (!buf_append(b, p, 1)) return false;
    }
    return buf_appends(b, "\"");
}

static bool read_fd_bounded(int fd, buf_t *b, size_t max_bytes) {
    char tmp[16384];
    while (1) {
        ssize_t n = read(fd, tmp, sizeof(tmp));
        if (n < 0) { if (errno == EINTR) continue; return false; }
        if (n == 0) return true;
        if (b->len + (size_t)n > max_bytes) { errno = EFBIG; return false; }
        if (!buf_append(b, tmp, (size_t)n)) return false;
    }
}

static int connect_bridge(void) {
    const char *sp = getenv("MARKS_BRIDGE_SOCK");
    if (!sp || !*sp) sp = MARKS_BRIDGE_SOCK_CONTAINER;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(sp) >= sizeof(addr.sun_path)) { close(fd); errno = ENAMETOOLONG; return -1; }
    strcpy(addr.sun_path, sp);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) { close(fd); return -1; }
    return fd;
}

static void extract_json_field(const char *json, const char *key, char *out, size_t cap) {
    out[0] = '\0';
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\":\"", key);
    const char *p = strstr(json, pat);
    if (!p) return;
    p += strlen(pat);
    size_t i = 0;
    while (*p && *p != '"' && i + 1 < cap) {
        if (*p == '\\' && p[1]) p++;
        out[i++] = *p++;
    }
    out[i] = '\0';
}

static bool is_local_private_file(const char *arg, char *resolved_out, size_t cap) {
    (void)cap;
    if (!arg || !*arg || strstr(arg, "://") || strncmp(arg, "mailto:", 7) == 0 || strncmp(arg, "tel:", 4) == 0) return false;
    if (!realpath(arg, resolved_out)) return false;
    struct stat st;
    if (stat(resolved_out, &st) != 0 || !S_ISREG(st.st_mode)) return false;
    return st.st_size >= 0 && (uint64_t)st.st_size <= (uint64_t)MARKS_BRIDGE_MAX_BINARY;
}

static const char *resolve_op(const char *prog, int *argc, char ***argv, bool *is_clip_set, bool *is_clip_img) {
    *is_clip_set = false; *is_clip_img = false;
    if (strcmp(prog, "marks-bridge") == 0 && *argc >= 2 && (*argv)[1][0] != '-') {
        prog = (*argv)[1]; (*argv)++; (*argc)--;
    }
    if (strcmp(prog, "pbcopy") == 0 || strcmp(prog, "wl-copy") == 0 || strcmp(prog, "termux-clipboard-set") == 0) {
        *is_clip_set = true; return "clip_set";
    }
    if (strcmp(prog, "pbpaste") == 0 || strcmp(prog, "wl-paste") == 0 || strcmp(prog, "termux-clipboard-get") == 0) {
        return "clip_get";
    }
    if (strcmp(prog, "marks-clip") == 0 || strcmp(prog, "xclip") == 0 || strcmp(prog, "xsel") == 0) {
        int mode = -1;
        for (int i = 1; i < *argc; i++) {
            const char *a = (*argv)[i];
            if (!strcmp(a, "-o") || !strcmp(a, "--out") || !strcmp(a, "--output") || !strcmp(a, "get")) mode = 0;
            else if (!strcmp(a, "-i") || !strcmp(a, "--in") || !strcmp(a, "--input") || !strcmp(a, "set")) mode = 1;
            else if (!strcmp(a, "--image")) *is_clip_img = true;
            else if ((!strcmp(a, "-t") || !strcmp(a, "--type")) && i + 1 < *argc && strncmp((*argv)[i + 1], "image/", 6) == 0) *is_clip_img = true;
        }
        if (mode < 0) mode = isatty(STDIN_FILENO) ? 0 : 1;
        *is_clip_set = (mode == 1);
        return (mode == 1) ? "clip_set" : "clip_get";
    }
    if (!strcmp(prog, "marks-open") || !strcmp(prog, "xdg-open") || !strcmp(prog, "open") ||
        !strcmp(prog, "sensible-browser") || !strcmp(prog, "termux-open-url")) return "open";
    if (!strcmp(prog, "marks-share") || !strcmp(prog, "termux-share")) return "share";
    if (!strcmp(prog, "marks-media-scan") || !strcmp(prog, "termux-media-scan")) return "media_scan";
    if (!strcmp(prog, "marks-notify") || !strcmp(prog, "notify-send") || !strcmp(prog, "termux-notification")) return "notify";
    if (!strcmp(prog, "marks-file-pick")) return "file_pick";
    if (!strcmp(prog, "marks-file-copy")) return "file_copy";
    if (!strcmp(prog, "marks-file-info")) return "file_info";
    if (!strcmp(prog, "marks-device-info")) return "device_info";
    if (!strcmp(prog, "marks-net-diag")) return "net_diag";
    if (!strcmp(prog, "marks-vibrate")) return "vibrate";
    if (!strcmp(prog, "marks-proxy")) return "proxy";
    if (!strcmp(prog, "marks-doctor")) return "doctor";
    if (!strcmp(prog, "marks-logs")) return "logs";
    return prog;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    char argv0_copy[PATH_MAX];
    snprintf(argv0_copy, sizeof(argv0_copy), "%s", argc > 0 ? argv[0] : "marks-bridge");
    const char *prog = basename(argv0_copy);
    if (argc >= 2 && (!strcmp(argv[1], "--version") || !strcmp(argv[1], "-V"))) {
        printf("marks-bridge proto=%u\n", MARKS_PROTO_VERSION);
        return 0;
    }

    bool is_clip_set = false, is_clip_img = false;
    const char *op = resolve_op(prog, &argc, &argv, &is_clip_set, &is_clip_img);
    if (!strcmp(op, "marks-bridge")) {
        fprintf(stderr, "Usage: marks-bridge <operation> [args...]\n");
        return 2;
    }
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--image")) is_clip_img = true;
    }

    buf_t bin = {0};
    const char *ptype = "none";
    char staged_name[256] = {0};
    if (is_clip_set) {
        ptype = is_clip_img ? "image/png" : "text/plain";
        size_t cap = is_clip_img ? MARKS_BRIDGE_MAX_BINARY : MARKS_MAX_FRAME_PAYLOAD;
        if (!read_fd_bounded(STDIN_FILENO, &bin, cap)) {
            fprintf(stderr, "marks-bridge: stdin read failed (%s)\n", strerror(errno));
            free(bin.data); return 1;
        }
    } else if (!strcmp(op, "open") || !strcmp(op, "share")) {
        for (int i = 1; i < argc; i++) {
            char rp[PATH_MAX];
            if (argv[i][0] != '-' && is_local_private_file(argv[i], rp, sizeof(rp))) {
                int ffd = open(rp, O_RDONLY | O_CLOEXEC);
                if (ffd >= 0) {
                    bool ok = read_fd_bounded(ffd, &bin, MARKS_BRIDGE_MAX_BINARY);
                    close(ffd);
                    if (!ok) { fprintf(stderr, "marks-bridge: file too large (>16 MiB)\n"); free(bin.data); return 1; }
                    ptype = "application/octet-stream";
                    snprintf(staged_name, sizeof(staged_name), "%s", basename(rp));
                    break;
                }
            }
        }
    }

    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    char req_id[64];
    snprintf(req_id, sizeof(req_id), "%d-%lld-%ld", (int)getpid(), (long long)ts.tv_sec, ts.tv_nsec);
    int timeout_ms = (!strcmp(op, "file_pick") || !strcmp(op, "file_copy")) ? 120000 : 10000;

    buf_t json = {0};
    bool json_ok = true;
    json_ok = json_ok && buf_appends(&json, "{\"protocol_version\":2,\"request_id\":");
    json_ok = json_ok && buf_append_json_str(&json, req_id);
    json_ok = json_ok && buf_appends(&json, ",\"operation\":");
    json_ok = json_ok && buf_append_json_str(&json, op);
    json_ok = json_ok && buf_appends(&json, ",\"payload_type\":");
    json_ok = json_ok && buf_append_json_str(&json, ptype);
    char tbuf[64];
    snprintf(tbuf, sizeof(tbuf), ",\"timeout_ms\":%d,\"args\":[", timeout_ms);
    json_ok = json_ok && buf_appends(&json, tbuf);
    for (int i = 1; i < argc && json_ok; i++) {
        if (i > 1) json_ok = json_ok && buf_appends(&json, ",");
        json_ok = json_ok && buf_append_json_str(&json, argv[i]);
    }
    json_ok = json_ok && buf_appends(&json, "],\"meta\":{");
    char cwd[PATH_MAX];
    bool has_meta = false;
    if (json_ok && getcwd(cwd, sizeof(cwd))) {
        json_ok = json_ok && buf_appends(&json, "\"cwd\":") && buf_append_json_str(&json, cwd);
        has_meta = true;
    }
    const char *sid = getenv("MARKS_SESSION_ID");
    if (json_ok && sid && *sid) {
        if (has_meta) json_ok = json_ok && buf_appends(&json, ",");
        json_ok = json_ok && buf_appends(&json, "\"session_id\":") && buf_append_json_str(&json, sid);
        has_meta = true;
    }
    if (json_ok && staged_name[0]) {
        if (has_meta) json_ok = json_ok && buf_appends(&json, ",");
        json_ok = json_ok && buf_appends(&json, "\"staged_filename\":") && buf_append_json_str(&json, staged_name);
    }
    json_ok = json_ok && buf_appends(&json, "}}");
    if (!json_ok || !json.data || json.len > MARKS_BRIDGE_MAX_JSON) {
        fprintf(stderr, "marks-bridge: request metadata invalid or exceeds %u bytes\n", MARKS_BRIDGE_MAX_JSON);
        free(json.data); free(bin.data); return 1;
    }

    int fd = connect_bridge();
    if (fd < 0) {
        fprintf(stderr, "marks-bridge: cannot connect to app-bridge.sock (%s)\n", strerror(errno));
        free(json.data); free(bin.data); return 1;
    }

    marks_bridge_hdr_t req_hdr = {
        .magic_be = htonl(MARKS_BRIDGE_MAGIC),
        .version_be = htons((uint16_t)MARKS_PROTO_VERSION),
        .flags_be = 0,
        .json_len_be = htonl((uint32_t)json.len),
        .bin_len_be = htonl((uint32_t)bin.len),
    };
    if (marks_write_all(fd, &req_hdr, sizeof(req_hdr)) < 0 ||
        marks_write_all(fd, json.data, json.len) < 0 ||
        (bin.len > 0 && marks_write_all(fd, bin.data, bin.len) < 0)) {
        fprintf(stderr, "marks-bridge: write failed\n");
        close(fd); free(json.data); free(bin.data); return 1;
    }
    free(json.data); free(bin.data);

    marks_bridge_hdr_t rh = {0};
    if (marks_read_all(fd, &rh, sizeof(rh)) != 0 || ntohl(rh.magic_be) != MARKS_BRIDGE_MAGIC) {
        fprintf(stderr, "marks-bridge: invalid response header\n"); close(fd); return 1;
    }
    uint32_t rj = ntohl(rh.json_len_be), rb = ntohl(rh.bin_len_be);
    uint16_t rflags = ntohs(rh.flags_be);
    if (rj > MARKS_BRIDGE_MAX_JSON || rb > MARKS_BRIDGE_MAX_BINARY) {
        fprintf(stderr, "marks-bridge: response exceeds cap\n"); close(fd); return 1;
    }
    char *rjson = malloc(rj + 1);
    uint8_t *rbin = rb > 0 ? malloc(rb) : NULL;
    if (!rjson || (rb > 0 && !rbin) ||
        (rj > 0 && marks_read_all(fd, rjson, rj) != 0) ||
        (rb > 0 && marks_read_all(fd, rbin, rb) != 0)) {
        fprintf(stderr, "marks-bridge: truncated response\n");
        free(rjson); free(rbin); close(fd); return 1;
    }
    rjson[rj] = '\0';
    close(fd);

    if (rflags & 1u) {
        if (rb > 0) marks_write_all(STDOUT_FILENO, rbin, rb);
        free(rjson); free(rbin);
        return 0;
    }
    char ecode[64], emsg[512];
    extract_json_field(rjson, "error_code", ecode, sizeof(ecode));
    extract_json_field(rjson, "message", emsg, sizeof(emsg));
    fprintf(stderr, "%s: %s\n", ecode[0] ? ecode : "ERR", emsg[0] ? emsg : rjson);
    free(rjson); free(rbin);
    return 1;
}
