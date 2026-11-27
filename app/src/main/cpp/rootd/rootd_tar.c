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

#define ROOTD_TAR_MAX_META_BYTES (1024u * 1024u)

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
    if (!raw || !out || cap < 2) return false;
    while (*raw == '/') raw++;
    while (raw[0] == '.' && raw[1] == '/') {
        raw += 2;
        while (*raw == '/') raw++;
    }

    size_t out_len = 0;
    const char *p = raw;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *slash = strchr(p, '/');
        size_t slen = slash ? (size_t)(slash - p) : strlen(p);

        if (slen == 1 && p[0] == '.') {
            p += slen;
            continue;
        }
        if (slen == 2 && p[0] == '.' && p[1] == '.') {
            return false;
        }
        size_t need = (out_len > 0 ? 1u : 0u) + slen;
        if (out_len + need >= cap) return false;
        if (out_len > 0) out[out_len++] = '/';
        memcpy(out + out_len, p, slen);
        out_len += slen;
        p += slen;
    }

    if (out_len == 0) {
        out[0] = '.';
        out[1] = '\0';
        return true;
    }
    out[out_len] = '\0';
    return true;
}

static bool validate_symlink_target(const char *rel_entry, const char *link_target) {
    if (!rel_entry || !link_target || !*link_target) return false;
    if (strcmp(rel_entry, ".") == 0) return false;
    // Allow in-chroot absolute symlinks (never traversed during extraction).
    if (link_target[0] == '/') return true;

    int depth = 0;
    for (const char *q = rel_entry; *q; q++) {
        if (*q == '/') depth++;
    }

    const char *p = link_target;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *slash = strchr(p, '/');
        size_t slen = slash ? (size_t)(slash - p) : strlen(p);
        if (slen == 1 && p[0] == '.') {
            // stays at current depth
        } else if (slen == 2 && p[0] == '.' && p[1] == '.') {
            depth--;
            if (depth < 0) return false;
        } else {
            depth++;
        }
        p += slen;
    }
    return true;
}

static int open_parent_dir_nosym(int dest_fd, const char *rel, bool create_missing,
                                 char *leaf_out, size_t leaf_cap) {
    if (dest_fd < 0 || !rel || !*rel || strcmp(rel, ".") == 0 || !leaf_out || leaf_cap < 2) {
        return -1;
    }

    int cur_fd = dest_fd;
    const char *p = rel;
    while (1) {
        const char *slash = strchr(p, '/');
        if (!slash) {
            size_t llen = strlen(p);
            if (llen == 0 || llen >= leaf_cap || strcmp(p, ".") == 0 || strcmp(p, "..") == 0) {
                if (cur_fd != dest_fd) close(cur_fd);
                return -1;
            }
            memcpy(leaf_out, p, llen + 1);
            return cur_fd;
        }
        size_t clen = (size_t)(slash - p);
        if (clen == 0 || clen >= PATH_MAX) {
            if (cur_fd != dest_fd) close(cur_fd);
            return -1;
        }
        char comp[PATH_MAX];
        memcpy(comp, p, clen);
        comp[clen] = '\0';
        if (strcmp(comp, ".") == 0 || strcmp(comp, "..") == 0) {
            if (cur_fd != dest_fd) close(cur_fd);
            return -1;
        }
        if (create_missing) {
            if (mkdirat(cur_fd, comp, 0755) < 0 && errno != EEXIST) {
                if (cur_fd != dest_fd) close(cur_fd);
                return -1;
            }
        }
        int next_fd = openat(cur_fd, comp, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (cur_fd != dest_fd) close(cur_fd);
        if (next_fd < 0) return -1;
        cur_fd = next_fd;
        p = slash + 1;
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

static int extract_regular_file(int in_fd, int dest_fd, const char *rel, uint64_t size,
                                uid_t uid, gid_t gid, mode_t mode) {
    char leaf[PATH_MAX];
    int pfd = open_parent_dir_nosym(dest_fd, rel, true, leaf, sizeof(leaf));
    if (pfd < 0) return -1;

    (void)unlinkat(pfd, leaf, 0);
    int ofd = openat(pfd, leaf, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (pfd != dest_fd) close(pfd);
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
    int dest_fd = open(dest_dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dest_fd < 0) {
        fprintf(stderr, "extract-tar: opendir %s: %s\n", dest_dir, strerror(errno));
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
            if (size > ROOTD_TAR_MAX_META_BYTES) {
                fprintf(stderr, "extract-tar: extended header too large (%llu bytes)\n",
                        (unsigned long long)size);
                rc = 1;
                break;
            }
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
        int nret = 0, lret = 0;
        if (pax_path) nret = snprintf(name_buf, sizeof(name_buf), "%s", pax_path);
        else if (gnu_name) nret = snprintf(name_buf, sizeof(name_buf), "%s", gnu_name);
        else {
            char npart[101], ppart[156];
            memcpy(npart, blk, 100); npart[100] = '\0';
            memcpy(ppart, blk + 345, 155); ppart[155] = '\0';
            if (ppart[0]) nret = snprintf(name_buf, sizeof(name_buf), "%s/%s", ppart, npart);
            else nret = snprintf(name_buf, sizeof(name_buf), "%s", npart);
        }
        if (pax_link) lret = snprintf(link_buf, sizeof(link_buf), "%s", pax_link);
        else if (gnu_link) lret = snprintf(link_buf, sizeof(link_buf), "%s", gnu_link);
        else { memcpy(link_buf, blk + 157, 100); link_buf[100] = '\0'; lret = (int)strlen(link_buf); }

        free(pax_path); pax_path = NULL;
        free(pax_link); pax_link = NULL;
        free(gnu_name); gnu_name = NULL;
        free(gnu_link); gnu_link = NULL;

        if (nret < 0 || (size_t)nret >= sizeof(name_buf) ||
            lret < 0 || (size_t)lret >= sizeof(link_buf)) {
            fprintf(stderr, "extract-tar: path or linkname exceeds PATH_MAX\n");
            rc = 1;
            break;
        }

        char rel[PATH_MAX];
        if (!sanitize_rel_path(name_buf, rel, sizeof(rel))) {
            fprintf(stderr, "extract-tar: invalid path '%s'\n", name_buf);
            rc = 1;
            break;
        }

        if (type == '5') {
            if (strcmp(rel, ".") == 0) {
                (void)fchown(dest_fd, uid, gid);
                (void)fchmod(dest_fd, mode);
            } else {
                char leaf[PATH_MAX];
                int pfd = open_parent_dir_nosym(dest_fd, rel, true, leaf, sizeof(leaf));
                if (pfd < 0) { rc = 1; break; }
                if (mkdirat(pfd, leaf, 0755) < 0 && errno != EEXIST) {
                    if (pfd != dest_fd) close(pfd);
                    rc = 1;
                    break;
                }
                int dfd = openat(pfd, leaf, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
                if (pfd != dest_fd) close(pfd);
                if (dfd < 0) {
                    fprintf(stderr, "extract-tar: refuse non-dir/symlink '%s'\n", rel);
                    rc = 1;
                    break;
                }
                (void)fchown(dfd, uid, gid);
                (void)fchmod(dfd, mode);
                close(dfd);
            }
        } else if (type == '2') {
            if (!validate_symlink_target(rel, link_buf)) {
                fprintf(stderr, "extract-tar: unsafe symlink '%s' -> '%s'\n", rel, link_buf);
                rc = 1;
                break;
            }
            char leaf[PATH_MAX];
            int pfd = open_parent_dir_nosym(dest_fd, rel, true, leaf, sizeof(leaf));
            if (pfd < 0) { rc = 1; break; }
            (void)unlinkat(pfd, leaf, 0);
            if (symlinkat(link_buf, pfd, leaf) < 0) {
                if (pfd != dest_fd) close(pfd);
                rc = 1;
                break;
            }
            (void)fchownat(pfd, leaf, uid, gid, AT_SYMLINK_NOFOLLOW);
            if (pfd != dest_fd) close(pfd);
        } else if (type == '1') {
            char lrel[PATH_MAX];
            if (!sanitize_rel_path(link_buf, lrel, sizeof(lrel)) || strcmp(lrel, ".") == 0) {
                fprintf(stderr, "extract-tar: invalid hardlink target '%s'\n", link_buf);
                rc = 1;
                break;
            }
            char src_leaf[PATH_MAX], dst_leaf[PATH_MAX];
            int src_pfd = open_parent_dir_nosym(dest_fd, lrel, false, src_leaf, sizeof(src_leaf));
            if (src_pfd < 0) {
                fprintf(stderr, "extract-tar: unsafe/missing hardlink source '%s'\n", lrel);
                rc = 1;
                break;
            }
            struct stat st;
            if (fstatat(src_pfd, src_leaf, &st, AT_SYMLINK_NOFOLLOW) < 0 ||
                S_ISLNK(st.st_mode) || S_ISDIR(st.st_mode)) {
                if (src_pfd != dest_fd) close(src_pfd);
                fprintf(stderr, "extract-tar: refuse hardlink to symlink/dir '%s'\n", lrel);
                rc = 1;
                break;
            }
            int dst_pfd = open_parent_dir_nosym(dest_fd, rel, true, dst_leaf, sizeof(dst_leaf));
            if (dst_pfd < 0) {
                if (src_pfd != dest_fd) close(src_pfd);
                rc = 1;
                break;
            }
            (void)unlinkat(dst_pfd, dst_leaf, 0);
            int lrc = linkat(src_pfd, src_leaf, dst_pfd, dst_leaf, 0);
            if (src_pfd != dest_fd) close(src_pfd);
            if (dst_pfd != dest_fd) close(dst_pfd);
            if (lrc < 0) { rc = 1; break; }
        } else if (type == '0' || type == '\0') {
            if (extract_regular_file(in_fd, dest_fd, rel, size, uid, gid, mode) < 0) {
                rc = 1;
                break;
            }
        } else if (size > 0) {
            if (skip_bytes(in_fd, size) < 0) { rc = 1; break; }
        }
        if (pad > 0 && skip_bytes(in_fd, pad) < 0) { rc = 1; break; }
    }

    free(pax_path); free(pax_link); free(gnu_name); free(gnu_link);
    close(dest_fd);
    if (in_fd != STDIN_FILENO) close(in_fd);
    return rc;
}
