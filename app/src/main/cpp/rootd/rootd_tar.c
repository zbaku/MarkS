// Native C tar extractor bypassing Android toybox symlink/permission limitations.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "rootd_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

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
        rootd_mkdir_p(tmp, 0755);
    }
}

static int skip_bytes(int fd, uint64_t rem) {
    uint8_t buf[4096];
    while (rem > 0) {
        size_t chunk = rem > sizeof(buf) ? sizeof(buf) : (size_t)rem;
        if (marks_read_all(fd, buf, chunk) != 0) return -1;
        rem -= chunk;
    }
    return 0;
}

static void parse_pax_records(char *meta, char **pax_path, char **pax_link) {
    char *p = meta;
    while (*p) {
        char *nl = strchr(p, '\n');
        if (nl) *nl = '\0';
        char *eq = strchr(p, '=');
        if (eq) {
            *eq = '\0';
            char *sp = strchr(p, ' ');
            const char *k = sp ? sp + 1 : p;
            if (strcmp(k, "path") == 0) {
                free(*pax_path);
                *pax_path = strdup(eq + 1);
            } else if (strcmp(k, "linkpath") == 0) {
                free(*pax_link);
                *pax_link = strdup(eq + 1);
            }
        }
        if (!nl) break;
        p = nl + 1;
    }
}

static int extract_regular_file(int in_fd, const char *full, uint64_t size,
                                uid_t uid, gid_t gid, mode_t mode) {
    ensure_parent_dir(full);
    unlink(full);
    int ofd = open(full, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (ofd < 0) return -1;
    uint64_t rem = size;
    uint8_t fbuf[32768];
    int rc = 0;
    while (rem > 0) {
        size_t chunk = rem > sizeof(fbuf) ? sizeof(fbuf) : (size_t)rem;
        if (marks_read_all(in_fd, fbuf, chunk) != 0 || marks_write_all(ofd, fbuf, chunk) < 0) {
            rc = -1;
            break;
        }
        rem -= chunk;
    }
    if (rc == 0) {
        (void)fchown(ofd, uid, gid);
        (void)fchmod(ofd, mode);
    }
    close(ofd);
    return rc;
}

int rootd_extract_tar_cmd(const char *tar_src, const char *dest_dir) {
    int in_fd = (strcmp(tar_src, "-") == 0) ? STDIN_FILENO : open(tar_src, O_RDONLY | O_CLOEXEC);
    if (in_fd < 0) {
        fprintf(stderr, "extract-tar: open %s: %s\n", tar_src, strerror(errno));
        return 1;
    }
    if (rootd_mkdir_p(dest_dir, 0755) < 0) {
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
        size_t pad = (512u - (size_t)(size % 512u)) % 512u;

        if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
            char *meta = malloc((size_t)size + 1u);
            if (!meta || (size > 0 && marks_read_all(in_fd, meta, (size_t)size) != 0) ||
                (pad > 0 && skip_bytes(in_fd, pad) != 0)) {
                free(meta);
                rc = 1;
                break;
            }
            meta[size] = '\0';
            if (type == 'L') { free(gnu_name); gnu_name = meta; }
            else if (type == 'K') { free(gnu_link); gnu_link = meta; }
            else if (type == 'x') { parse_pax_records(meta, &pax_path, &pax_link); free(meta); }
            else free(meta);
            continue;
        }

        char name_buf[PATH_MAX], link_buf[PATH_MAX];
        if (pax_path) snprintf(name_buf, sizeof(name_buf), "%s", pax_path);
        else if (gnu_name) snprintf(name_buf, sizeof(name_buf), "%s", gnu_name);
        else {
            char npart[101], ppart[156];
            memcpy(npart, blk, 100); npart[100] = '\0';
            memcpy(ppart, blk + 345, 155); ppart[155] = '\0';
            if (ppart[0]) snprintf(name_buf, sizeof(name_buf), "%s/%s", ppart, npart);
            else snprintf(name_buf, sizeof(name_buf), "%s", npart);
        }
        if (pax_link) snprintf(link_buf, sizeof(link_buf), "%s", pax_link);
        else if (gnu_link) snprintf(link_buf, sizeof(link_buf), "%s", gnu_link);
        else { memcpy(link_buf, blk + 157, 100); link_buf[100] = '\0'; }

        free(pax_path); pax_path = NULL;
        free(pax_link); pax_link = NULL;
        free(gnu_name); gnu_name = NULL;
        free(gnu_link); gnu_link = NULL;

        char rel[PATH_MAX], full[PATH_MAX];
        if (!sanitize_rel_path(name_buf, rel, sizeof(rel))) { rc = 1; break; }
        if (strcmp(rel, ".") == 0) snprintf(full, sizeof(full), "%s", dest_dir);
        else snprintf(full, sizeof(full), "%s/%s", dest_dir, rel);

        if (type == '5') {
            rootd_mkdir_p(full, 0755);
            (void)lchown(full, uid, gid);
            (void)chmod(full, mode);
        } else if (type == '2') {
            ensure_parent_dir(full);
            unlink(full);
            if (symlink(link_buf, full) == 0) (void)lchown(full, uid, gid);
        } else if (type == '1') {
            char lrel[PATH_MAX], lfull[PATH_MAX];
            if (sanitize_rel_path(link_buf, lrel, sizeof(lrel))) {
                snprintf(lfull, sizeof(lfull), "%s/%s", dest_dir, lrel);
                ensure_parent_dir(full);
                unlink(full);
                (void)link(lfull, full);
            }
        } else if (type == '0' || type == '\0') {
            if (extract_regular_file(in_fd, full, size, uid, gid, mode) < 0) { rc = 1; break; }
        } else if (size > 0) {
            if (skip_bytes(in_fd, size) < 0) { rc = 1; break; }
        }
        if (pad > 0 && skip_bytes(in_fd, pad) < 0) { rc = 1; break; }
    }

    free(pax_path); free(pax_link); free(gnu_name); free(gnu_link);
    if (in_fd != STDIN_FILENO) close(in_fd);
    return rc;
}
