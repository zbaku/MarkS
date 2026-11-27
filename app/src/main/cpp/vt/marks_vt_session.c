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
    uint64_t deadline_ns = vt_monotonic_ns() + 2000ULL * 1000ULL * 1000ULL;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                uint64_t now_ns = vt_monotonic_ns();
                if (now_ns >= deadline_ns) return -1;
                int rem_ms = (int)((deadline_ns - now_ns + 999999ULL) / 1000000ULL);
                if (rem_ms > 200) rem_ms = 200;
                struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
                int prc = poll(&pfd, 1, rem_ms);
                if (prc > 0 && !(pfd.revents & (POLLERR | POLLHUP | POLLNVAL))) continue;
                if (prc < 0 && errno == EINTR) continue;
                if (prc == 0) continue;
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

uint8_t *vt_jstring_to_utf8(JNIEnv *env, jstring jstr, size_t *out_len) {
    if (out_len) *out_len = 0;
    if (!jstr) return NULL;
    jsize len = (*env)->GetStringLength(env, jstr);
    if (len <= 0) {
        uint8_t *empty = malloc(1u);
        if (empty) empty[0] = '\0';
        return empty;
    }
    const jchar *chars = (*env)->GetStringChars(env, jstr, NULL);
    if (!chars) return NULL;
    uint8_t *utf8 = vt_utf16_to_utf8((const uint16_t *)chars, (size_t)len, out_len);
    (*env)->ReleaseStringChars(env, jstr, chars);
    return utf8;
}

jstring vt_new_jstring_utf8_len(JNIEnv *env, const uint8_t *ptr, size_t len) {
    if (!ptr || len == 0) return (*env)->NewStringUTF(env, "");
    size_t u16_len = 0;
    uint16_t *u16 = vt_utf8_to_utf16(ptr, len, &u16_len);
    if (!u16) return (*env)->NewStringUTF(env, "");
    jstring js = (*env)->NewString(env, (const jchar *)u16, (jsize)u16_len);
    free(u16);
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

void vt_mark_socket_closed_and_notify(marks_vt_session_t *s, JNIEnv *existing_env) {
    if (!s) return;
    atomic_store_explicit(&s->socket_alive, false, memory_order_release);
    if (atomic_load_explicit(&s->stop_requested, memory_order_acquire)) return;
    if (atomic_exchange_explicit(&s->closed_notified, true, memory_order_acq_rel)) return;
    if (!s->listener_ref || !s->mid_onSessionClosed) return;
    if (existing_env) {
        (*existing_env)->CallVoidMethod(existing_env, s->listener_ref, s->mid_onSessionClosed);
        if ((*existing_env)->ExceptionCheck(existing_env)) (*existing_env)->ExceptionClear(existing_env);
        return;
    }
    bool attached = false;
    JNIEnv *env = vt_get_jni_env(s, &attached);
    if (env) {
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onSessionClosed);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    vt_release_jni_env(s, attached);
}

void vt_configure_terminal(marks_vt_session_t *s) {
    bool pull_sb = true;
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_RESIZE_PULL_SCROLLBACK, &pull_sb);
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

    GhosttyColorRgb palette[256];
    ghostty_color_palette_default(palette);
    static const GhosttyColorRgb base16[16] = {
        { 0x00, 0x00, 0x00 }, // 0  black (crisp black text on colored bars like apt Progress)
        { 0xEF, 0x44, 0x44 }, // 1  red
        { 0x22, 0xC5, 0x5E }, // 2  green (vivid emerald, 9.24:1 contrast with #000000)
        { 0xEA, 0xB3, 0x08 }, // 3  yellow
        { 0x3B, 0x82, 0xF6 }, // 4  blue
        { 0xC0, 0x84, 0xFC }, // 5  magenta
        { 0x22, 0xD3, 0xEE }, // 6  cyan
        { 0xE2, 0xE6, 0xED }, // 7  white
        { 0x64, 0x74, 0x8B }, // 8  bright black
        { 0xF8, 0x71, 0x71 }, // 9  bright red
        { 0x4A, 0xDE, 0x80 }, // 10 bright green
        { 0xFA, 0xCC, 0x15 }, // 11 bright yellow
        { 0x60, 0xA5, 0xFA }, // 12 bright blue
        { 0xE8, 0x79, 0xF9 }, // 13 bright magenta
        { 0x67, 0xE8, 0xF9 }, // 14 bright cyan
        { 0xFF, 0xFF, 0xFF }, // 15 bright white
    };
    memcpy(palette, base16, sizeof(base16));
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, palette);

    GhosttyTerminalModeConfig modes[] = {
        { .mode = GHOSTTY_MODE_GRAPHEME_CLUSTER, .value = true },
        { .mode = GHOSTTY_MODE_MOUSE_ALTERNATE_SCROLL, .value = true },
    };
    for (size_t i = 0; i < sizeof(modes) / sizeof(modes[0]); i++) {
        ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_MODE_DEFAULT, &modes[i]);
    }
    vt_register_callbacks(s);
}

static bool vt_check_render_hold(marks_vt_session_t *s, uint64_t *out_rem_ns) {
    if (!atomic_load_explicit(&s->render_hold, memory_order_acquire)) return false;
    uint64_t start = atomic_load_explicit(&s->hold_start_ns, memory_order_acquire);
    uint64_t now = vt_monotonic_ns();
    uint64_t elapsed = (now >= start) ? (now - start) : 0ULL;
    if (elapsed >= RENDER_HOLD_WATCHDOG_NS) {
        bool expected = true;
        if (atomic_compare_exchange_strong(&s->render_hold, &expected, false)) {
            atomic_store_explicit(&s->frame_dirty_notified, false, memory_order_release);
            vt_notify_frame_dirty(s);
        }
        return false;
    }
    if (out_rem_ns) *out_rem_ns = RENDER_HOLD_WATCHDOG_NS - elapsed;
    return true;
}

static void *reader_thread_fn(void *arg) {
    marks_vt_session_t *s = (marks_vt_session_t *)arg;
    uint8_t buf[32768];
    pthread_setname_np(pthread_self(), "MarksVtReader");
    JNIEnv *reader_env = NULL;
    bool reader_attached = false;
    if (s->jvm && s->listener_ref) {
        JavaVMAttachArgs args = {
            .version = JNI_VERSION_1_6,
            .name = "MarksVtReader",
            .group = NULL,
        };
        if ((*s->jvm)->AttachCurrentThread(s->jvm, &reader_env, &args) == JNI_OK) {
            reader_attached = true;
        }
    }

    while (!atomic_load_explicit(&s->stop_requested, memory_order_acquire) && s->sock_fd >= 0) {
        int timeout_ms = 250;
        uint64_t rem_ns = 0;
        if (vt_check_render_hold(s, &rem_ns)) {
            uint64_t rem_ms = (rem_ns + 999999ULL) / 1000000ULL;
            timeout_ms = (int)(rem_ms < 1 ? 1 : rem_ms);
        }
        struct pollfd pfd = { .fd = s->sock_fd, .events = POLLIN, .revents = 0 };
        int prc = poll(&pfd, 1, timeout_ms);
        if (prc < 0) { if (errno == EINTR) continue; break; }
        if (prc == 0) {
            (void)vt_check_render_hold(s, NULL);
            continue;
        }
        if (pfd.revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(s->sock_fd, buf, sizeof(buf));
            if (n > 0) {
                pthread_mutex_lock(&s->lock);
                ghostty_terminal_vt_write(s->terminal, buf, (size_t)n);
                pthread_mutex_unlock(&s->lock);
                if (!vt_check_render_hold(s, NULL)) {
                    vt_notify_frame_dirty(s);
                }
            } else if (n == 0 || (n < 0 && errno != EINTR && errno != EAGAIN)) {
                break;
            }
        }
    }

    {
        bool expected = true;
        if (atomic_compare_exchange_strong(&s->render_hold, &expected, false)) {
            atomic_store_explicit(&s->frame_dirty_notified, false, memory_order_release);
            vt_notify_frame_dirty(s);
        }
    }
    vt_mark_socket_closed_and_notify(s, reader_env);
    vt_release_jni_env(s, reader_attached);
    return NULL;
}

static jmethodID opt_method(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    jmethodID mid = (*env)->GetMethodID(env, cls, name, sig);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return NULL; }
    return mid;
}

static uint16_t clamp_vt_dim(jint v, uint16_t fallback) {
    if (v <= 0) return fallback;
    if (v > UINT16_MAX) return UINT16_MAX;
    return (uint16_t)v;
}

JNIEXPORT jlong JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeCreate(
    JNIEnv *env, jclass clazz, jint cols, jint rows, jint cell_w, jint cell_h, jobject listener) {
    (void)clazz;
    marks_vt_session_t *s = calloc(1, sizeof(marks_vt_session_t));
    if (!s) return 0;

    s->sock_fd = -1;
    s->cols = clamp_vt_dim(cols, 80);
    s->rows = clamp_vt_dim(rows, 24);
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

    atomic_store_explicit(&s->stop_requested, true, memory_order_release);
    atomic_store_explicit(&s->socket_alive, false, memory_order_release);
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
    pthread_mutex_lock(&s->write_lock);
    if (s->reader_started || s->sock_fd >= 0 ||
        atomic_load_explicit(&s->stop_requested, memory_order_acquire)) {
        pthread_mutex_unlock(&s->write_lock);
        return JNI_FALSE;
    }
    int buf_sz = 512 * 1024;
    setsockopt(sock_fd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));
    setsockopt(sock_fd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
    atomic_store(&s->frame_dirty_notified, false);
    atomic_store_explicit(&s->stop_requested, false, memory_order_release);
    atomic_store_explicit(&s->socket_alive, true, memory_order_release);
    atomic_store_explicit(&s->closed_notified, false, memory_order_release);
    s->sock_fd = sock_fd;
    if (pthread_create(&s->reader_thread, NULL, reader_thread_fn, s) != 0) {
        s->sock_fd = -1;
        atomic_store_explicit(&s->socket_alive, false, memory_order_release);
        pthread_mutex_unlock(&s->write_lock);
        return JNI_FALSE;
    }
    s->reader_started = true;
    pthread_mutex_unlock(&s->write_lock);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeIsSocketAlive(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;
    return (atomic_load_explicit(&s->socket_alive, memory_order_acquire) &&
            !atomic_load_explicit(&s->stop_requested, memory_order_acquire))
        ? JNI_TRUE : JNI_FALSE;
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
    if (!vt_check_render_hold(s, NULL)) vt_notify_frame_dirty(s);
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
    bool had_sock = false;
    int rc = -1;
    pthread_mutex_lock(&s->write_lock);
    if (s->sock_fd >= 0) {
        had_sock = true;
        rc = vt_write_all_fd(s->sock_fd, (const uint8_t *)bytes, (size_t)len);
    }
    pthread_mutex_unlock(&s->write_lock);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    if (had_sock && rc != 0) {
        vt_mark_socket_closed_and_notify(s, env);
    }
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeResize(JNIEnv *env, jclass clazz, jlong handle, jint cols, jint rows, jint cell_w, jint cell_h) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || cols <= 0 || rows <= 0) return;
    uint16_t want_cols = clamp_vt_dim(cols, 1);
    uint16_t want_rows = clamp_vt_dim(rows, 1);
    uint32_t want_cw = (uint32_t)(cell_w > 0 ? cell_w : 10);
    uint32_t want_ch = (uint32_t)(cell_h > 0 ? cell_h : 20);
    pthread_mutex_lock(&s->lock);
    uint16_t cur_cols = 0, cur_rows = 0;
    ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_COLS, &cur_cols);
    ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_ROWS, &cur_rows);
    uint32_t old_cw = s->cell_w;
    uint32_t old_ch = s->cell_h;
    s->cols = want_cols;
    s->rows = want_rows;
    s->cell_w = want_cw;
    s->cell_h = want_ch;
    s->has_packed_snapshot = false;
    if (cur_cols != want_cols || cur_rows != want_rows || old_cw != want_cw || old_ch != want_ch) {
        ghostty_terminal_resize(s->terminal, want_cols, want_rows, want_cw, want_ch);
    }
    pthread_mutex_unlock(&s->lock);
    vt_notify_frame_dirty(s);
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeIsRenderHeld(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;
    if (vt_check_render_hold(s, NULL)) {
        atomic_store_explicit(&s->frame_dirty_notified, false, memory_order_release);
        return JNI_TRUE;
    }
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
