// Lock-free PTY I/O metrics and toggleable 2 MiB rotating raw I/O frame logger.
#include "marks_vt_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define DEFAULT_PTY_IO_LOG_MAX_BYTES (2ULL * 1024ULL * 1024ULL)
#define SLOW_PTY_WRITE_US            50000ULL

static void write_raw_fd(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        off += (size_t)n;
    }
}

static uint64_t realtime_epoch_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

void vt_iolog_init(marks_vt_session_t *s) {
    if (!s) return;
    pthread_mutex_init(&s->io_log_lock, NULL);
    atomic_store_explicit(&s->io_log_enabled, false, memory_order_relaxed);
    s->io_log_fd = -1;
    s->io_log_path[0] = '\0';
    s->io_log_written = 0;
    s->io_log_max_bytes = DEFAULT_PTY_IO_LOG_MAX_BYTES;
}

void vt_iolog_destroy(marks_vt_session_t *s) {
    if (!s) return;
    pthread_mutex_lock(&s->io_log_lock);
    atomic_store_explicit(&s->io_log_enabled, false, memory_order_release);
    if (s->io_log_fd >= 0) {
        close(s->io_log_fd);
        s->io_log_fd = -1;
    }
    s->io_log_path[0] = '\0';
    s->io_log_written = 0;
    pthread_mutex_unlock(&s->io_log_lock);
    pthread_mutex_destroy(&s->io_log_lock);
}

void vt_iolog_record(marks_vt_session_t *s, bool is_tx, const uint8_t *data, size_t len) {
    if (!s || !data || len == 0) return;
    if (!atomic_load_explicit(&s->io_log_enabled, memory_order_relaxed)) return;

    pthread_mutex_lock(&s->io_log_lock);
    if (!atomic_load_explicit(&s->io_log_enabled, memory_order_acquire) || s->io_log_fd < 0) {
        pthread_mutex_unlock(&s->io_log_lock);
        return;
    }

    char hdr[64];
    int hlen = snprintf(
        hdr,
        sizeof(hdr),
        "[%llu %s %zu]\n",
        (unsigned long long)realtime_epoch_ms(),
        is_tx ? "TX" : "RX",
        len
    );
    if (hlen > 0) {
        uint64_t add_bytes = (uint64_t)hlen + (uint64_t)len + 1ULL;
        if (s->io_log_max_bytes > 0 && s->io_log_written > 0 &&
            s->io_log_written + add_bytes > s->io_log_max_bytes && s->io_log_path[0] != '\0') {
            close(s->io_log_fd);
            s->io_log_fd = -1;
            char rot[520];
            snprintf(rot, sizeof(rot), "%s.1", s->io_log_path);
            unlink(rot);
            rename(s->io_log_path, rot);
            int fd = open(s->io_log_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
            if (fd >= 0) {
                fchmod(fd, 0600);
                s->io_log_fd = fd;
                s->io_log_written = 0;
            } else {
                atomic_store_explicit(&s->io_log_enabled, false, memory_order_release);
                pthread_mutex_unlock(&s->io_log_lock);
                return;
            }
        }
        write_raw_fd(s->io_log_fd, hdr, (size_t)hlen);
        write_raw_fd(s->io_log_fd, data, len);
        write_raw_fd(s->io_log_fd, "\n", 1);
        s->io_log_written += add_bytes;
    }
    pthread_mutex_unlock(&s->io_log_lock);
}

int vt_write_session(marks_vt_session_t *s, const uint8_t *data, size_t len) {
    if (!s || s->sock_fd < 0 || !data || len == 0) return -1;
    uint64_t t0 = vt_monotonic_ns();
    int rc = vt_write_all_fd(s->sock_fd, data, len);
    uint64_t t1 = vt_monotonic_ns();
    uint64_t elapsed_us = (t1 >= t0) ? ((t1 - t0) / 1000ULL) : 0ULL;

    if (rc == 0) {
        atomic_fetch_add_explicit(&s->io_tx_bytes, (uint64_t)len, memory_order_relaxed);
        atomic_fetch_add_explicit(&s->io_tx_chunks, 1ULL, memory_order_relaxed);
        uint64_t prev_max = atomic_load_explicit(&s->io_max_write_us, memory_order_relaxed);
        while (elapsed_us > prev_max &&
               !atomic_compare_exchange_weak_explicit(
                   &s->io_max_write_us,
                   &prev_max,
                   elapsed_us,
                   memory_order_relaxed,
                   memory_order_relaxed)) {
        }
        if (elapsed_us >= SLOW_PTY_WRITE_US) {
            atomic_fetch_add_explicit(&s->io_slow_writes, 1ULL, memory_order_relaxed);
        }
        vt_iolog_record(s, true, data, len);
    } else {
        int err = errno;
        if (err == 0) err = EIO;
        atomic_fetch_add_explicit(&s->io_write_errors, 1ULL, memory_order_relaxed);
        atomic_store_explicit(&s->io_last_errno, err, memory_order_relaxed);
    }
    return rc;
}

JNIEXPORT jlongArray JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeGetIoStats(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return NULL;

    jlong vals[9];
    vals[0] = (jlong)atomic_load_explicit(&s->io_rx_bytes, memory_order_relaxed);
    vals[1] = (jlong)atomic_load_explicit(&s->io_tx_bytes, memory_order_relaxed);
    vals[2] = (jlong)atomic_load_explicit(&s->io_rx_chunks, memory_order_relaxed);
    vals[3] = (jlong)atomic_load_explicit(&s->io_tx_chunks, memory_order_relaxed);
    vals[4] = (jlong)atomic_load_explicit(&s->io_read_errors, memory_order_relaxed);
    vals[5] = (jlong)atomic_load_explicit(&s->io_write_errors, memory_order_relaxed);
    vals[6] = (jlong)atomic_load_explicit(&s->io_slow_writes, memory_order_relaxed);
    vals[7] = (jlong)atomic_load_explicit(&s->io_max_write_us, memory_order_relaxed);
    vals[8] = (jlong)atomic_load_explicit(&s->io_last_errno, memory_order_relaxed);

    jlongArray out = (*env)->NewLongArray(env, 9);
    if (out) (*env)->SetLongArrayRegion(env, out, 0, 9, vals);
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSetIoLogConfig(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jstring jpath,
    jlong max_bytes) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;

    const char *path = jpath ? (*env)->GetStringUTFChars(env, jpath, NULL) : NULL;
    bool enable = (path && path[0] != '\0');

    pthread_mutex_lock(&s->io_log_lock);
    atomic_store_explicit(&s->io_log_enabled, false, memory_order_release);
    if (s->io_log_fd >= 0) {
        close(s->io_log_fd);
        s->io_log_fd = -1;
    }
    s->io_log_path[0] = '\0';
    s->io_log_written = 0;

    jboolean result = JNI_TRUE;
    if (enable) {
        size_t plen = strlen(path);
        if (plen >= sizeof(s->io_log_path) - 4) {
            result = JNI_FALSE;
        } else {
            int fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
            if (fd < 0) {
                result = JNI_FALSE;
            } else {
                fchmod(fd, 0600);
                struct stat st;
                uint64_t existing = (fstat(fd, &st) == 0 && st.st_size > 0) ? (uint64_t)st.st_size : 0ULL;
                uint64_t cap = (max_bytes > 0) ? (uint64_t)max_bytes : DEFAULT_PTY_IO_LOG_MAX_BYTES;
                if (existing >= cap) {
                    close(fd);
                    char rot[520];
                    snprintf(rot, sizeof(rot), "%s.1", path);
                    unlink(rot);
                    rename(path, rot);
                    fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
                    existing = 0ULL;
                }
                if (fd < 0) {
                    result = JNI_FALSE;
                } else {
                    fchmod(fd, 0600);
                    memcpy(s->io_log_path, path, plen + 1);
                    s->io_log_fd = fd;
                    s->io_log_written = existing;
                    s->io_log_max_bytes = cap;
                    atomic_store_explicit(&s->io_log_enabled, true, memory_order_release);
                }
            }
        }
    }
    pthread_mutex_unlock(&s->io_log_lock);

    if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
    return result;
}
