// LD_PRELOAD shim mapping /dev/{,hw,vnd}binder -> /dev/binderfs/{,hw,vnd}binder
// and reporting servicemanager.ready=true when /dev/__properties__ is unavailable.
#ifdef _FORTIFY_SOURCE
#undef _FORTIFY_SOURCE
#endif
#define _FORTIFY_SOURCE 0
#define _GNU_SOURCE

#include <dlfcn.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/types.h>
#include <unistd.h>

static const char *fix_binder_path(const char *path) {
    if (path == NULL) return NULL;
    if (strcmp(path, "/dev/binder") == 0) return "/dev/binderfs/binder";
    if (strcmp(path, "/dev/hwbinder") == 0) return "/dev/binderfs/hwbinder";
    if (strcmp(path, "/dev/vndbinder") == 0) return "/dev/binderfs/vndbinder";
    return path;
}

static mode_t extract_mode_arg(int flags, va_list ap) {
    return (flags & (O_CREAT | O_TMPFILE)) ? (mode_t)va_arg(ap, int) : 0;
}

int open(const char *path, int flags, ...) {
    static int (*real_open)(const char *, int, ...) = NULL;
    if (!real_open) real_open = dlsym(RTLD_NEXT, "open");
    va_list ap;
    va_start(ap, flags);
    mode_t mode = extract_mode_arg(flags, ap);
    va_end(ap);
    return real_open(fix_binder_path(path), flags, mode);
}

int openat(int dirfd, const char *path, int flags, ...) {
    static int (*real_openat)(int, const char *, int, ...) = NULL;
    if (!real_openat) real_openat = dlsym(RTLD_NEXT, "openat");
    va_list ap;
    va_start(ap, flags);
    mode_t mode = extract_mode_arg(flags, ap);
    va_end(ap);
    return real_openat(dirfd, fix_binder_path(path), flags, mode);
}

int __open_2(const char *path, int flags) {
    static int (*real_open2)(const char *, int) = NULL;
    if (!real_open2) real_open2 = dlsym(RTLD_NEXT, "__open_2");
    return real_open2(fix_binder_path(path), flags);
}

int __openat_2(int dirfd, const char *path, int flags) {
    static int (*real_openat2)(int, const char *, int) = NULL;
    if (!real_openat2) real_openat2 = dlsym(RTLD_NEXT, "__openat_2");
    return real_openat2(dirfd, fix_binder_path(path), flags);
}

int access(const char *path, int mode) {
    static int (*real_access)(const char *, int) = NULL;
    if (!real_access) real_access = dlsym(RTLD_NEXT, "access");
    return real_access(fix_binder_path(path), mode);
}

int faccessat(int dirfd, const char *path, int mode, int flags) {
    static int (*real_faccessat)(int, const char *, int, int) = NULL;
    if (!real_faccessat) real_faccessat = dlsym(RTLD_NEXT, "faccessat");
    return real_faccessat(dirfd, fix_binder_path(path), mode, flags);
}

int stat(const char *path, struct stat *st) {
    static int (*real_stat)(const char *, struct stat *) = NULL;
    if (!real_stat) real_stat = dlsym(RTLD_NEXT, "stat");
    return real_stat(fix_binder_path(path), st);
}

int lstat(const char *path, struct stat *st) {
    static int (*real_lstat)(const char *, struct stat *) = NULL;
    if (!real_lstat) real_lstat = dlsym(RTLD_NEXT, "lstat");
    return real_lstat(fix_binder_path(path), st);
}

int fstatat(int dirfd, const char *path, struct stat *st, int flags) {
    static int (*real_fstatat)(int, const char *, struct stat *, int) = NULL;
    if (!real_fstatat) real_fstatat = dlsym(RTLD_NEXT, "fstatat");
    return real_fstatat(dirfd, fix_binder_path(path), st, flags);
}

static const char READY_NAME[] = "servicemanager.ready";
static char ready_tag;
#define FAKE_READY ((const prop_info *)&ready_tag)

const prop_info *__system_property_find(const char *name) {
    static const prop_info *(*real_find)(const char *) = NULL;
    if (!real_find) real_find = dlsym(RTLD_NEXT, "__system_property_find");
    if (name && strcmp(name, READY_NAME) == 0) return FAKE_READY;
    return real_find ? real_find(name) : NULL;
}

void __system_property_read_callback(
    const prop_info *pi,
    void (*callback)(void *, const char *, const char *, uint32_t),
    void *cookie) {
    static void (*real_cb)(const prop_info *,
                           void (*)(void *, const char *, const char *, uint32_t),
                           void *) = NULL;
    if (!real_cb) real_cb = dlsym(RTLD_NEXT, "__system_property_read_callback");
    if (pi == FAKE_READY) {
        callback(cookie, READY_NAME, "true", 1);
        return;
    }
    if (real_cb) real_cb(pi, callback, cookie);
}

bool __system_property_wait(const prop_info *pi, uint32_t old_serial,
                            uint32_t *new_serial, const struct timespec *timeout) {
    static bool (*real_wait)(const prop_info *, uint32_t, uint32_t *,
                             const struct timespec *) = NULL;
    if (!real_wait) real_wait = dlsym(RTLD_NEXT, "__system_property_wait");
    if (pi == FAKE_READY) {
        if (new_serial) *new_serial = old_serial + 1;
        return true;
    }
    return real_wait ? real_wait(pi, old_serial, new_serial, timeout) : false;
}

uint32_t __system_property_serial(const prop_info *pi) {
    static uint32_t (*real_serial)(const prop_info *) = NULL;
    if (!real_serial) real_serial = dlsym(RTLD_NEXT, "__system_property_serial");
    if (pi == FAKE_READY) return 1;
    return real_serial ? real_serial(pi) : 0;
}

int __system_property_get(const char *name, char *value) {
    static int (*real_get)(const char *, char *) = NULL;
    if (!real_get) real_get = dlsym(RTLD_NEXT, "__system_property_get");
    if (name && strcmp(name, READY_NAME) == 0) {
        strcpy(value, "true");
        return 4;
    }
    return real_get ? real_get(name, value) : 0;
}
