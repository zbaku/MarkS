// Mount namespace holder, layered persistence bind-mounts, and directory socket mounts.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "rootd_internal.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/wait.h>
#include <unistd.h>

static void bind_if_exists(const char *src, const char *dst_rel, bool readonly) {
    struct stat st;
    if (lstat(src, &st) != 0) return;

    char dst[PATH_MAX];
    snprintf(dst, sizeof(dst), "%s%s", g_rootfs, dst_rel);
    if (S_ISDIR(st.st_mode)) {
        rootd_mkdir_p(dst, 0755);
    } else {
        char parent[PATH_MAX];
        snprintf(parent, sizeof(parent), "%s", dst);
        char *slash = strrchr(parent, '/');
        if (slash && slash != parent) {
            *slash = '\0';
            rootd_mkdir_p(parent, 0755);
        }
        int fd = open(dst, O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
        if (fd >= 0) close(fd);
    }
    if (mount(src, dst, NULL, MS_BIND | MS_REC, NULL) != 0) {
        fprintf(stderr, "rootd_mount: bind %s -> %s failed: %s\n", src, dst_rel, strerror(errno));
        return;
    }
    if (readonly) {
        if (mount(NULL, dst, NULL, MS_REMOUNT | MS_BIND | MS_RDONLY, NULL) != 0) {
            fprintf(stderr, "rootd_mount: remount ro %s failed: %s\n", dst_rel, strerror(errno));
        }
    }
}

static int copy_file_preserve(const char *src, const char *dst, mode_t mode, uid_t uid, gid_t gid) {
    int ifd = open(src, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (ifd < 0) return -1;
    int ofd = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, mode & 07777);
    if (ofd < 0) {
        close(ifd);
        return -1;
    }
    uint8_t buf[16384];
    ssize_t n;
    int rc = 0;
    while ((n = read(ifd, buf, sizeof(buf))) > 0) {
        if (marks_write_all(ofd, buf, (size_t)n) < 0) {
            rc = -1;
            break;
        }
    }
    if (n < 0) rc = -1;
    if (rc == 0) {
        (void)fchown(ofd, uid, gid);
        (void)fchmod(ofd, mode & 07777);
    }
    if (close(ofd) < 0) rc = -1;
    close(ifd);
    return rc;
}

static int copy_dir_tree(const char *src_dir, const char *dst_dir, int depth) {
    if (depth > 16) return -1;
    DIR *d = opendir(src_dir);
    if (!d) return -1;
    if (rootd_mkdir_p(dst_dir, 0755) < 0) {
        closedir(d);
        return -1;
    }
    struct dirent *de;
    int rc = 0;
    while ((de = readdir(d)) != NULL) {
        if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
        char sp[PATH_MAX], dp[PATH_MAX];
        int sn = snprintf(sp, sizeof(sp), "%s/%s", src_dir, de->d_name);
        int dn = snprintf(dp, sizeof(dp), "%s/%s", dst_dir, de->d_name);
        if (sn < 0 || (size_t)sn >= sizeof(sp) || dn < 0 || (size_t)dn >= sizeof(dp)) {
            rc = -1;
            break;
        }
        struct stat st;
        if (lstat(sp, &st) != 0) {
            rc = -1;
            break;
        }
        if (S_ISDIR(st.st_mode)) {
            if (rootd_mkdir_p(dp, st.st_mode & 07777) < 0) {
                rc = -1;
                break;
            }
            (void)lchown(dp, st.st_uid, st.st_gid);
            if (copy_dir_tree(sp, dp, depth + 1) < 0) {
                rc = -1;
                break;
            }
        } else if (S_ISLNK(st.st_mode)) {
            char target[PATH_MAX];
            ssize_t ln = readlink(sp, target, sizeof(target) - 1);
            if (ln <= 0) {
                rc = -1;
                break;
            }
            target[ln] = '\0';
            unlink(dp);
            if (symlink(target, dp) != 0) {
                rc = -1;
                break;
            }
            (void)lchown(dp, st.st_uid, st.st_gid);
        } else if (S_ISREG(st.st_mode)) {
            if (copy_file_preserve(sp, dp, st.st_mode, st.st_uid, st.st_gid) < 0) {
                rc = -1;
                break;
            }
        }
    }
    closedir(d);
    return rc;
}

static int remove_dir_tree(const char *path, int depth) {
    if (depth > 32) return -1;
    struct stat st;
    if (lstat(path, &st) != 0) return (errno == ENOENT) ? 0 : -1;
    if (!S_ISDIR(st.st_mode)) return unlink(path);
    DIR *d = opendir(path);
    if (!d) return -1;
    struct dirent *de;
    int rc = 0;
    while ((de = readdir(d)) != NULL) {
        if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
        char child[PATH_MAX];
        int cn = snprintf(child, sizeof(child), "%s/%s", path, de->d_name);
        if (cn < 0 || (size_t)cn >= sizeof(child) || remove_dir_tree(child, depth + 1) != 0) {
            rc = -1;
        }
    }
    closedir(d);
    if (rc == 0 && rmdir(path) != 0 && errno != ENOENT) rc = -1;
    return rc;
}

static void recover_interrupted_persist(void) {
    char prev_path[PATH_MAX], journal_path[PATH_MAX];
    int pn = snprintf(prev_path, sizeof(prev_path), "%s/persist.prev", g_files_dir);
    int jn = snprintf(journal_path, sizeof(journal_path), "%s/persist.restore-in-progress", g_files_dir);
    if (pn < 0 || (size_t)pn >= sizeof(prev_path) ||
        jn < 0 || (size_t)jn >= sizeof(journal_path)) {
        return;
    }
    struct stat prev_st, persist_st;
    bool has_prev = (lstat(prev_path, &prev_st) == 0);
    bool has_persist = (lstat(g_persist_dir, &persist_st) == 0);
    bool has_journal = (access(journal_path, F_OK) == 0);
    if (has_prev && (!has_persist || has_journal)) {
        fprintf(stderr, "rootd_mount: recovering interrupted persist swap from %s\n", prev_path);
        if (has_persist && remove_dir_tree(g_persist_dir, 0) != 0) {
            fprintf(stderr, "rootd_mount: failed removing partial %s during recovery\n", g_persist_dir);
            return;
        }
        if (rename(prev_path, g_persist_dir) == 0) {
            unlink(journal_path);
        } else {
            fprintf(stderr, "rootd_mount: rename %s -> %s failed: %s\n",
                    prev_path, g_persist_dir, strerror(errno));
        }
    } else if (has_journal && !has_prev) {
        unlink(journal_path);
    }
}

static void seed_and_bind_persist(const char *rel_in_rootfs, const char *persist_name, mode_t mode) {
    char persist_path[PATH_MAX], marker[PATH_MAX], rootfs_target[PATH_MAX];
    snprintf(persist_path, sizeof(persist_path), "%s/%s", g_persist_dir, persist_name);
    snprintf(marker, sizeof(marker), "%s/.marks-seeded", persist_path);
    snprintf(rootfs_target, sizeof(rootfs_target), "%s%s", g_rootfs, rel_in_rootfs);

    rootd_mkdir_p(persist_path, mode);
    rootd_mkdir_p(rootfs_target, mode);
    if (access(marker, F_OK) != 0) {
        if (copy_dir_tree(rootfs_target, persist_path, 0) == 0) {
            int fd = open(marker, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
            if (fd >= 0) close(fd);
            else fprintf(stderr, "rootd_mount: create marker %s failed: %s\n", marker, strerror(errno));
        } else {
            fprintf(stderr, "rootd_mount: seed %s -> %s failed; skipping .marks-seeded\n",
                    rootfs_target, persist_path);
            unlink(marker);
        }
    }
    if (mount(persist_path, rootfs_target, NULL, MS_BIND | MS_REC, NULL) != 0) {
        fprintf(stderr, "rootd_mount: bind persist %s failed: %s\n", rel_in_rootfs, strerror(errno));
    }
}

static void ensure_default_resolv_conf(void) {
    char resolv[PATH_MAX];
    snprintf(resolv, sizeof(resolv), "%s/resolv.conf", g_net_dir);
    struct stat st;
    if (stat(resolv, &st) == 0 && st.st_size > 0) return;
    int fd = open(resolv, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd >= 0) {
        static const char def[] =
            "options timeout:1 attempts:2\n"
            "nameserver 8.8.8.8\n"
            "nameserver 223.5.5.5\n";
        marks_write_all(fd, def, sizeof(def) - 1);
        if (g_app_uid != (uid_t)-1) (void)fchown(fd, g_app_uid, g_app_uid);
        close(fd);
    }
}

static int setup_container_mounts(void) {
    if (unshare(CLONE_NEWNS) < 0) return -1;
    if (mount(NULL, "/", NULL, MS_REC | MS_SLAVE, NULL) < 0) return -1;
    if (mount(g_rootfs, g_rootfs, NULL, MS_BIND, NULL) < 0) return -1;

    char path[PATH_MAX];
    mode_t old_mask = umask(0);

    snprintf(path, sizeof(path), "%s/proc", g_rootfs);
    rootd_mkdir_p(path, 0555);
    mount("proc", path, "proc", 0, NULL);

    snprintf(path, sizeof(path), "%s/sys", g_rootfs);
    rootd_mkdir_p(path, 0555);
    mount("sysfs", path, "sysfs", MS_RDONLY | MS_NOSUID | MS_NOEXEC | MS_NODEV, NULL);

    snprintf(path, sizeof(path), "%s/dev", g_rootfs);
    rootd_mkdir_p(path, 0755);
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
        {"/dev/fd", "/proc/self/fd"}, {"/dev/stdin", "/proc/self/fd/0"},
        {"/dev/stdout", "/proc/self/fd/1"}, {"/dev/stderr", "/proc/self/fd/2"}
    };
    for (size_t i = 0; i < sizeof(fd_links) / sizeof(fd_links[0]); i++) {
        snprintf(path, sizeof(path), "%s%s", g_rootfs, fd_links[i].link_name);
        unlink(path);
        symlink(fd_links[i].target, path);
    }

    snprintf(path, sizeof(path), "%s/dev/pts", g_rootfs);
    rootd_mkdir_p(path, 0755);
    mount("devpts", path, "devpts", 0, "newinstance,ptmxmode=0666,gid=5,mode=620");

    snprintf(path, sizeof(path), "%s/dev/ptmx", g_rootfs);
    unlink(path);
    symlink("pts/ptmx", path);

    snprintf(path, sizeof(path), "%s/dev/shm", g_rootfs);
    rootd_mkdir_p(path, 01777);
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

    // Layered user persistence directories (preserved across base rootfs rebuilds)
    recover_interrupted_persist();
    seed_and_bind_persist("/root", "root", 0700);
    seed_and_bind_persist("/home", "home", 0755);
    seed_and_bind_persist("/usr/local", "usr_local", 0755);

    snprintf(path, sizeof(path), "%s/run", g_rootfs);
    rootd_mkdir_p(path, 0755);
    mount("tmpfs", path, "tmpfs", MS_NOSUID | MS_NODEV, "size=64M,mode=0755");
    snprintf(path, sizeof(path), "%s/run/lock", g_rootfs);   rootd_mkdir_p(path, 01777); chmod(path, 01777);
    snprintf(path, sizeof(path), "%s/run/user/0", g_rootfs); rootd_mkdir_p(path, 0700);
    snprintf(path, sizeof(path), "%s/run/tmux", g_rootfs);   rootd_mkdir_p(path, 01777); chmod(path, 01777);

    // Directory-level mounts: /run/marks -> host-exec only; bridge & net are separate App-UID dirs
    ensure_default_resolv_conf();
    snprintf(path, sizeof(path), "%s/bridge", g_host_dir); rootd_mkdir_p(path, 0755);
    snprintf(path, sizeof(path), "%s/net", g_host_dir);    rootd_mkdir_p(path, 0755);
    snprintf(path, sizeof(path), "%s/run/marks", g_rootfs); rootd_mkdir_p(path, 0755);
    mount(g_host_dir, path, NULL, MS_BIND, NULL);
    snprintf(path, sizeof(path), "%s/run/marks/bridge", g_rootfs); rootd_mkdir_p(path, 0755);
    mount(g_bridge_dir, path, NULL, MS_BIND, NULL);
    snprintf(path, sizeof(path), "%s/run/marks/net", g_rootfs); rootd_mkdir_p(path, 0755);
    mount(g_net_dir, path, NULL, MS_BIND, NULL);

    snprintf(path, sizeof(path), "%s/tmp", g_rootfs);
    rootd_mkdir_p(path, 01777);
    chmod(path, 01777);
    snprintf(path, sizeof(path), "%s/tmp/marks-shared", g_rootfs);
    rootd_mkdir_p(path, 0755);
    mount(g_shared_dir, path, NULL, MS_BIND, NULL);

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

static int try_reuse_existing_namespace(void) {
    struct stat host_ns;
    if (stat("/proc/self/ns/mnt", &host_ns) != 0) return -1;
    DIR *d = opendir(g_sessions_dir);
    if (!d) return -1;
    int found_fd = -1;
    struct dirent *de;
    while ((de = readdir(d)) != NULL && found_fd < 0) {
        size_t nl = strlen(de->d_name);
        if (strncmp(de->d_name, "sess-", 5) != 0 || nl < 10 || strcmp(de->d_name + nl - 5, ".sock") != 0) continue;
        char sp[PATH_MAX], line[512];
        snprintf(sp, sizeof(sp), "%s/%s", g_sessions_dir, de->d_name);
        int fd = rootd_connect_unix(sp);
        if (fd < 0) continue;
        if (marks_write_all(fd, "STATUS\n", 7) == 0 && rootd_read_line_fd(fd, line, sizeof(line)) > 0) {
            int spid = 0, alive = 0;
            if (sscanf(line, "STATUS %*d %*39s %*d %d %*u %*u %d", &spid, &alive) == 2 && alive == 1 && spid > 1) {
                char ns_path[64];
                snprintf(ns_path, sizeof(ns_path), "/proc/%d/ns/mnt", spid);
                int nfd = open(ns_path, O_RDONLY | O_CLOEXEC);
                struct stat st;
                if (nfd >= 0 && fstat(nfd, &st) == 0 && (st.st_dev != host_ns.st_dev || st.st_ino != host_ns.st_ino)) {
                    found_fd = nfd;
                } else if (nfd >= 0) {
                    close(nfd);
                }
            }
        }
        close(fd);
    }
    closedir(d);
    return found_fd;
}

int rootd_init_namespace(void) {
    int reused = try_reuse_existing_namespace();
    if (reused >= 0) {
        g_mnt_ns_fd = reused;
        g_holder_pid = -1;
        return 0;
    }

    int sync_pipe[2];
    if (pipe2(sync_pipe, O_CLOEXEC) < 0) return -1;

    pid_t pid = fork();
    if (pid < 0) {
        close(sync_pipe[0]);
        close(sync_pipe[1]);
        return -1;
    }
    if (pid == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        prctl(PR_SET_NAME, "marks-ns-hold");
        if (getppid() == 1) _exit(1);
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

void rootd_stop_namespace_holder(void) {
    if (g_holder_pid > 0) {
        kill(g_holder_pid, SIGKILL);
        waitpid(g_holder_pid, NULL, 0);
        g_holder_pid = -1;
    }
    if (g_mnt_ns_fd >= 0) {
        close(g_mnt_ns_fd);
        g_mnt_ns_fd = -1;
    }
}
