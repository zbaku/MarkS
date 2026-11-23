// VT session lifecycle, PTY reader thread with Mode 2026 watchdog, and Unix socket bind JNI.
#include "marks_vt_internal.h"

#include <errno.h>
#include <poll.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

uint64_t vt_monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

int vt_write_all_fd(int fd, const uint8_t *data, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
                if (poll(&pfd, 1, 50) > 0) continue;
            }
            return -1;
        }
        off += (size_t)n;
    }
    return 0;
}

JNIEnv *vt_get_jni_env(marks_vt_session_t *s, bool *did_attach) {
    *did_attach = false;
    if (!s->jvm || !s->listener_ref) return NULL;
    JNIEnv *env = NULL;
    jint rc = (*s->jvm)->GetEnv(s->jvm, (void **)&env, JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        if ((*s->jvm)->AttachCurrentThread(s->jvm, &env, NULL) == JNI_OK) {
            *did_attach = true;
            return env;
        }
        return NULL;
    }
    return (rc == JNI_OK) ? env : NULL;
}

void vt_release_jni_env(marks_vt_session_t *s, bool did_attach) {
    if (did_attach && s->jvm) (*s->jvm)->DetachCurrentThread(s->jvm);
}

jstring vt_new_jstring_utf8_len(JNIEnv *env, const uint8_t *ptr, size_t len) {
    if (!ptr || len == 0) return (*env)->NewStringUTF(env, "");
    char *tmp = malloc(len + 1);
    if (!tmp) return (*env)->NewStringUTF(env, "");
    memcpy(tmp, ptr, len);
    tmp[len] = '\0';
    for (size_t i = 0; i < len; i++) {
        if (tmp[i] == '\0') tmp[i] = ' ';
    }
    jstring js = (*env)->NewStringUTF(env, tmp);
    free(tmp);
    return js;
}

void vt_notify_frame_dirty(marks_vt_session_t *s) {
    if (!s || !s->listener_ref || !s->mid_onFrameDirty) return;
    if (atomic_exchange(&s->frame_dirty_notified, true)) return;
    bool attached = false;
    JNIEnv *env = vt_get_jni_env(s, &attached);
    if (env) {
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onFrameDirty);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    } else {
        atomic_store(&s->frame_dirty_notified, false);
    }
    vt_release_jni_env(s, attached);
}

void vt_configure_terminal(marks_vt_session_t *s) {
    ghostty_terminal_resize(s->terminal, s->cols, s->rows, s->cell_w, s->cell_h);

    size_t max_bytes = VT_SCROLLBACK_MAX_BYTES;
    size_t max_lines = VT_SCROLLBACK_MAX_LINES;
    size_t cont_max = VT_CONTINUATION_MAX;
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES, &max_bytes);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_LINES, &max_lines);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_CONTINUATION_MAX_BYTES, &cont_max);

    static const char terminfo_name[] = "xterm-256color";
    GhosttyString ti = { .ptr = (const uint8_t *)terminfo_name, .len = sizeof(terminfo_name) - 1 };
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_TERMINFO_NAME, &ti);

    GhosttyColorRgb default_fg = { .r = 0xE2, .g = 0xE6, .b = 0xED };
    GhosttyColorRgb default_bg = { .r = 0x00, .g = 0x00, .b = 0x00 };
    GhosttyColorRgb default_cursor = { .r = 0xE2, .g = 0xE6, .b = 0xED };
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, &default_fg);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, &default_bg);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_COLOR_CURSOR, &default_cursor);

    bool pull_sb = false;
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_RESIZE_PULL_SCROLLBACK, &pull_sb);

    GhosttyTerminalModeConfig modes[] = {
        { .mode = GHOSTTY_MODE_GRAPHEME_CLUSTER, .value = true },
        { .mode = GHOSTTY_MODE_MOUSE_ALTERNATE_SCROLL, .value = true },
    };
    for (size_t i = 0; i < sizeof(modes) / sizeof(modes[0]); i++) {
        ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_MODE_DEFAULT, &modes[i]);
    }
    vt_register_callbacks(s);
}

static void *reader_thread_fn(void *arg) {
    marks_vt_session_t *s = (marks_vt_session_t *)arg;
    uint8_t buf[32768];
    bool reader_attached = false;
    JNIEnv *reader_env = vt_get_jni_env(s, &reader_attached);

    while (!s->stop_requested && s->sock_fd >= 0) {
        int timeout_ms = 250;
        if (s->render_hold) {
            uint64_t elapsed = vt_monotonic_ns() - s->hold_start_ns;
            if (elapsed >= RENDER_HOLD_WATCHDOG_NS) {
                s->render_hold = false;
                vt_notify_frame_dirty(s);
            } else {
                uint64_t rem_ms = (RENDER_HOLD_WATCHDOG_NS - elapsed + 999999ULL) / 1000000ULL;
                timeout_ms = (int)(rem_ms < 1 ? 1 : rem_ms);
            }
        }
        struct pollfd pfd = { .fd = s->sock_fd, .events = POLLIN, .revents = 0 };
        int prc = poll(&pfd, 1, timeout_ms);
        if (prc < 0) { if (errno == EINTR) continue; break; }
        if (prc == 0) {
            if (s->render_hold && (vt_monotonic_ns() - s->hold_start_ns >= RENDER_HOLD_WATCHDOG_NS)) {
                s->render_hold = false;
                vt_notify_frame_dirty(s);
            }
            continue;
        }
        if (pfd.revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(s->sock_fd, buf, sizeof(buf));
            if (n > 0) {
                pthread_mutex_lock(&s->lock);
                ghostty_terminal_vt_write(s->terminal, buf, (size_t)n);
                pthread_mutex_unlock(&s->lock);
                if (!s->render_hold) {
                    vt_notify_frame_dirty(s);
                } else if (vt_monotonic_ns() - s->hold_start_ns >= RENDER_HOLD_WATCHDOG_NS) {
                    s->render_hold = false;
                    vt_notify_frame_dirty(s);
                }
            } else if (n == 0 || (n < 0 && errno != EINTR && errno != EAGAIN)) {
                break;
            }
        }
    }

    if (s->render_hold) { s->render_hold = false; vt_notify_frame_dirty(s); }
    if (reader_env && s->listener_ref && s->mid_onSessionClosed) {
        (*reader_env)->CallVoidMethod(reader_env, s->listener_ref, s->mid_onSessionClosed);
        if ((*reader_env)->ExceptionCheck(reader_env)) (*reader_env)->ExceptionClear(reader_env);
    }
    vt_release_jni_env(s, reader_attached);
    return NULL;
}

static jmethodID opt_method(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    jmethodID mid = (*env)->GetMethodID(env, cls, name, sig);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return NULL; }
    return mid;
}

JNIEXPORT jlong JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeCreate(
    JNIEnv *env, jclass clazz, jint cols, jint rows, jint cell_w, jint cell_h, jobject listener) {
    (void)clazz;
    marks_vt_session_t *s = calloc(1, sizeof(marks_vt_session_t));
    if (!s) return 0;

    s->sock_fd = -1;
    s->cols = (uint16_t)(cols > 0 ? cols : 80);
    s->rows = (uint16_t)(rows > 0 ? rows : 24);
    s->cell_w = (uint32_t)(cell_w > 0 ? cell_w : 10);
    s->cell_h = (uint32_t)(cell_h > 0 ? cell_h : 20);
    pthread_mutex_init(&s->lock, NULL);
    pthread_mutex_init(&s->write_lock, NULL);
    (*env)->GetJavaVM(env, &s->jvm);

    if (listener) {
        s->listener_ref = (*env)->NewGlobalRef(env, listener);
        jclass lcls = (*env)->GetObjectClass(env, listener);
        s->mid_onFrameDirty = opt_method(env, lcls, "onFrameDirty", "()V");
        s->mid_onTitleChanged = opt_method(env, lcls, "onTitleChanged", "(Ljava/lang/String;)V");
        s->mid_onPwdChanged = opt_method(env, lcls, "onPwdChanged", "(Ljava/lang/String;)V");
        s->mid_onClipboardWrite = opt_method(env, lcls, "onClipboardWrite", "(Ljava/lang/String;)V");
        s->mid_onClipboardRead = opt_method(env, lcls, "onClipboardRead", "()Ljava/lang/String;");
        s->mid_onClipboardWriteMime = opt_method(env, lcls, "onClipboardWriteMime", "(Ljava/lang/String;[B)V");
        s->mid_onClipboardReadMime = opt_method(env, lcls, "onClipboardReadMime", "([Ljava/lang/String;)[B");
        s->mid_onNotification = opt_method(env, lcls, "onNotification", "(Ljava/lang/String;Ljava/lang/String;)V");
        s->mid_onProgramStatus = opt_method(env, lcls, "onProgramStatus", "(IIILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
        s->mid_onBell = opt_method(env, lcls, "onBell", "()V");
        s->mid_onSessionClosed = opt_method(env, lcls, "onSessionClosed", "()V");
        (*env)->DeleteLocalRef(env, lcls);
    }

    if (ghostty_terminal_new(NULL, &s->terminal, s->cols, s->rows) != GHOSTTY_SUCCESS ||
        ghostty_render_state_new(NULL, &s->render_state) != GHOSTTY_SUCCESS ||
        ghostty_render_state_row_iterator_new(NULL, &s->row_iter) != GHOSTTY_SUCCESS ||
        ghostty_render_state_row_cells_new(NULL, &s->row_cells) != GHOSTTY_SUCCESS ||
        ghostty_key_encoder_new(NULL, &s->key_encoder) != GHOSTTY_SUCCESS ||
        ghostty_key_event_new(NULL, &s->key_event) != GHOSTTY_SUCCESS ||
        ghostty_mouse_encoder_new(NULL, &s->mouse_encoder) != GHOSTTY_SUCCESS ||
        ghostty_mouse_event_new(NULL, &s->mouse_event) != GHOSTTY_SUCCESS ||
        ghostty_selection_gesture_new(NULL, &s->sel_gesture) != GHOSTTY_SUCCESS ||
        ghostty_selection_gesture_event_new(NULL, &s->sel_press, GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_PRESS) != GHOSTTY_SUCCESS ||
        ghostty_selection_gesture_event_new(NULL, &s->sel_drag, GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DRAG) != GHOSTTY_SUCCESS ||
        ghostty_selection_gesture_event_new(NULL, &s->sel_release, GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_RELEASE) != GHOSTTY_SUCCESS ||
        ghostty_selection_gesture_event_new(NULL, &s->sel_deep_press, GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DEEP_PRESS) != GHOSTTY_SUCCESS) {
        VT_LOGE("Failed to initialize libghostty-vt objects");
        if (s->listener_ref) (*env)->DeleteGlobalRef(env, s->listener_ref);
        free(s);
        return 0;
    }

    vt_configure_terminal(s);
    return (jlong)(intptr_t)s;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return;

    s->stop_requested = true;
    pthread_mutex_lock(&s->write_lock);
    int fd = s->sock_fd;
    s->sock_fd = -1;
    if (fd >= 0) { shutdown(fd, SHUT_RDWR); close(fd); }
    pthread_mutex_unlock(&s->write_lock);

    if (s->reader_started) { pthread_join(s->reader_thread, NULL); s->reader_started = false; }
    if (s->listener_ref) { (*env)->DeleteGlobalRef(env, s->listener_ref); s->listener_ref = NULL; }

    free(s->search_needle);
    if (s->search) ghostty_search_free(s->search);
    ghostty_selection_gesture_event_free(s->sel_deep_press);
    ghostty_selection_gesture_event_free(s->sel_release);
    ghostty_selection_gesture_event_free(s->sel_drag);
    ghostty_selection_gesture_event_free(s->sel_press);
    ghostty_selection_gesture_free(s->sel_gesture, s->terminal);
    ghostty_mouse_event_free(s->mouse_event);
    ghostty_mouse_encoder_free(s->mouse_encoder);
    ghostty_key_event_free(s->key_event);
    ghostty_key_encoder_free(s->key_encoder);
    ghostty_render_state_row_cells_free(s->row_cells);
    ghostty_render_state_row_iterator_free(s->row_iter);
    ghostty_render_state_free(s->render_state);
    ghostty_terminal_free(s->terminal);
    pthread_mutex_destroy(&s->lock);
    pthread_mutex_destroy(&s->write_lock);
    free(s);
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeAttachSocketFd(JNIEnv *env, jclass clazz, jlong handle, jint sock_fd) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || sock_fd < 0) return JNI_FALSE;
    int buf_sz = 512 * 1024;
    setsockopt(sock_fd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));
    setsockopt(sock_fd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
    atomic_store(&s->frame_dirty_notified, false);
    s->stop_requested = false;
    s->sock_fd = sock_fd;
    if (pthread_create(&s->reader_thread, NULL, reader_thread_fn, s) != 0) {
        s->sock_fd = -1;
        return JNI_FALSE;
    }
    s->reader_started = true;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeFeedBytes(JNIEnv *env, jclass clazz, jlong handle, jbyteArray data, jint offset, jint len) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !data || len <= 0) return;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return;
    pthread_mutex_lock(&s->lock);
    ghostty_terminal_vt_write(s->terminal, (const uint8_t *)(bytes + offset), (size_t)len);
    pthread_mutex_unlock(&s->lock);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    if (!s->render_hold) vt_notify_frame_dirty(s);
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeWriteBytes(JNIEnv *env, jclass clazz, jlong handle, jbyteArray data) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !data) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0) return JNI_TRUE;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return JNI_FALSE;
    pthread_mutex_lock(&s->write_lock);
    int rc = (s->sock_fd >= 0) ? vt_write_all_fd(s->sock_fd, (const uint8_t *)bytes, (size_t)len) : -1;
    pthread_mutex_unlock(&s->write_lock);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeResize(JNIEnv *env, jclass clazz, jlong handle, jint cols, jint rows, jint cell_w, jint cell_h) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || cols <= 0 || rows <= 0) return;
    pthread_mutex_lock(&s->lock);
    s->cols = (uint16_t)cols;
    s->rows = (uint16_t)rows;
    s->cell_w = (uint32_t)(cell_w > 0 ? cell_w : 10);
    s->cell_h = (uint32_t)(cell_h > 0 ? cell_h : 20);
    ghostty_terminal_resize(s->terminal, s->cols, s->rows, s->cell_w, s->cell_h);
    pthread_mutex_unlock(&s->lock);
    vt_notify_frame_dirty(s);
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeIsRenderHeld(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;
    if (s->render_hold && (vt_monotonic_ns() - s->hold_start_ns >= RENDER_HOLD_WATCHDOG_NS)) {
        s->render_hold = false;
    }
    if (s->render_hold) { atomic_store(&s->frame_dirty_notified, false); return JNI_TRUE; }
    return JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeBindUnixServerSocket(JNIEnv *env, jclass clazz, jstring jpath, jint mode) {
    (void)clazz;
    if (!jpath) return -1;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) return -1;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd >= 0) {
        struct sockaddr_un addr;
        memset(&addr, 0, sizeof(addr));
        addr.sun_family = AF_UNIX;
        if (strlen(path) >= sizeof(addr.sun_path)) {
            close(fd); fd = -1;
        } else {
            unlink(path);
            strcpy(addr.sun_path, path);
            if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0 || listen(fd, 16) < 0) {
                close(fd); fd = -1;
            } else {
                chmod(path, (mode_t)mode);
            }
        }
    }
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return (jint)fd;
}
