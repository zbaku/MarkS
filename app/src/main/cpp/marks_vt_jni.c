// JNI bridge between libghostty-vt 1.0.1 and MarkS Kotlin/Android View layer.
// Provides:
// - Synchronous <0.1ms PTY query responses (DSR CSI 6n, DECRQM, DA1/2, XTWINOPS, OSC 10/11)
// - Mode 2026 synchronized output (render_hold) with 40ms watchdog
// - Two-phase lock-minimized render state snapshot packing into direct ByteBuffer
// - Key, Mouse, Paste (clipboard/IME), Scrollback, Selection gesture & plain-text extraction
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <android/log.h>
#include <errno.h>
#include <ghostty/vt.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define LOG_TAG "marks_vt"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define RENDER_HOLD_WATCHDOG_NS (40ULL * 1000ULL * 1000ULL)
#define SNAPSHOT_HEADER_INTS    16

// Snapshot cell flags (bits 0..7 match GhosttyStyleFlags low bits, shifted cleanly)
#define SNAP_FLAG_BOLD          (1u << 0)
#define SNAP_FLAG_ITALIC        (1u << 1)
#define SNAP_FLAG_FAINT         (1u << 2)
#define SNAP_FLAG_BLINK         (1u << 3)
#define SNAP_FLAG_INVERSE       (1u << 4)
#define SNAP_FLAG_INVISIBLE     (1u << 5)
#define SNAP_FLAG_STRIKETHROUGH (1u << 6)
#define SNAP_FLAG_OVERLINE      (1u << 7)
#define SNAP_FLAG_SELECTED      (1u << 8)
#define SNAP_FLAG_WIDE_SHIFT    12
#define SNAP_FLAG_UL_SHIFT      16

typedef struct {
    GhosttyTerminal terminal;
    GhosttyRenderState render_state;
    GhosttyRenderStateRowIterator row_iter;
    GhosttyRenderStateRowCells row_cells;
    GhosttyKeyEncoder key_encoder;
    GhosttyKeyEvent key_event;
    GhosttyMouseEncoder mouse_encoder;
    GhosttyMouseEvent mouse_event;
    GhosttySelectionGesture sel_gesture;
    GhosttySelectionGestureEvent sel_press;
    GhosttySelectionGestureEvent sel_drag;
    GhosttySelectionGestureEvent sel_release;
    GhosttySelectionGestureEvent sel_deep_press;

    pthread_mutex_t lock;
    pthread_mutex_t write_lock;

    uint16_t cols;
    uint16_t rows;
    uint32_t cell_w;
    uint32_t cell_h;

    int sock_fd;
    pthread_t reader_thread;
    bool reader_started;
    volatile bool stop_requested;

    volatile bool render_hold;
    uint64_t hold_start_ns;
    _Atomic bool frame_dirty_notified;

    JavaVM *jvm;
    jobject listener_ref;
    jmethodID mid_onFrameDirty;
    jmethodID mid_onTitleChanged;
    jmethodID mid_onPwdChanged;
    jmethodID mid_onClipboardWrite;
    jmethodID mid_onClipboardRead;
    jmethodID mid_onNotification;
    jmethodID mid_onProgramStatus;
    jmethodID mid_onBell;
    jmethodID mid_onSessionClosed;
} marks_vt_session_t;

static uint64_t monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static int write_all_fd(int fd, const uint8_t *data, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLOUT };
                if (poll(&pfd, 1, 50) > 0) continue;
            }
            return -1;
        }
        off += (size_t)n;
    }
    return 0;
}

static JNIEnv *get_jni_env(marks_vt_session_t *s, bool *did_attach) {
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

static void release_jni_env(marks_vt_session_t *s, bool did_attach) {
    if (did_attach && s->jvm) (*s->jvm)->DetachCurrentThread(s->jvm);
}

static jstring new_jstring_utf8_len(JNIEnv *env, const uint8_t *ptr, size_t len) {
    if (!ptr || len == 0) return (*env)->NewStringUTF(env, "");
    char *tmp = malloc(len + 1);
    if (!tmp) return (*env)->NewStringUTF(env, "");
    memcpy(tmp, ptr, len);
    tmp[len] = '\0';
    // Replace embedded NULs if any so Modified UTF-8 doesn't truncate
    for (size_t i = 0; i < len; i++) {
        if (tmp[i] == '\0') tmp[i] = ' ';
    }
    jstring js = (*env)->NewStringUTF(env, tmp);
    free(tmp);
    return js;
}

static void notify_frame_dirty(marks_vt_session_t *s) {
    if (!s || !s->listener_ref || !s->mid_onFrameDirty) return;
    if (atomic_exchange(&s->frame_dirty_notified, true)) return;
    bool attached = false;
    JNIEnv *env = get_jni_env(s, &attached);
    if (env) {
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onFrameDirty);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    } else {
        atomic_store(&s->frame_dirty_notified, false);
    }
    release_jni_env(s, attached);
}

static void on_write_pty(GhosttyTerminal terminal, void *userdata,
                         const uint8_t *data, size_t len) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !data || len == 0) return;
    pthread_mutex_lock(&s->write_lock);
    if (s->sock_fd >= 0) {
        write_all_fd(s->sock_fd, data, len);
    }
    pthread_mutex_unlock(&s->write_lock);
}

static void on_render_hold(GhosttyTerminal terminal, void *userdata, bool held) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s) return;
    if (held) {
        s->hold_start_ns = monotonic_ns();
        s->render_hold = true;
    } else {
        s->render_hold = false;
        atomic_store(&s->frame_dirty_notified, false);
    }
}

static bool on_size_report(GhosttyTerminal terminal, void *userdata,
                           GhosttySizeReportSize *out_size) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !out_size) return false;
    out_size->rows = s->rows;
    out_size->columns = s->cols;
    out_size->cell_width = s->cell_w ? s->cell_w : 10;
    out_size->cell_height = s->cell_h ? s->cell_h : 20;
    return true;
}

static bool on_color_scheme(GhosttyTerminal terminal, void *userdata,
                            GhosttyColorScheme *out_scheme) {
    (void)terminal; (void)userdata;
    if (!out_scheme) return false;
    *out_scheme = GHOSTTY_COLOR_SCHEME_DARK;
    return true;
}

static bool on_device_attributes(GhosttyTerminal terminal, void *userdata,
                                 GhosttyDeviceAttributes *out_attrs) {
    (void)terminal; (void)userdata;
    if (!out_attrs) return false;
    out_attrs->primary.conformance_level = GHOSTTY_DA_CONFORMANCE_VT220;
    out_attrs->primary.features[0] = GHOSTTY_DA_FEATURE_ANSI_COLOR;
    out_attrs->primary.features[1] = GHOSTTY_DA_FEATURE_CLIPBOARD;
    out_attrs->primary.num_features = 2;
    out_attrs->secondary.device_type = GHOSTTY_DA_DEVICE_TYPE_VT220;
    out_attrs->secondary.firmware_version = 100;
    return true;
}

static GhosttyString on_xtversion(GhosttyTerminal terminal, void *userdata) {
    (void)terminal; (void)userdata;
    static const char ver[] = "MarkS 1.0.0";
    return (GhosttyString){ .ptr = (const uint8_t *)ver, .len = sizeof(ver) - 1 };
}

static void on_title_changed(GhosttyTerminal terminal, void *userdata) {
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !s->listener_ref || !s->mid_onTitleChanged) return;
    GhosttyString str = {0};
    if (ghostty_terminal_get(terminal, GHOSTTY_TERMINAL_DATA_TITLE, &str) != GHOSTTY_SUCCESS) return;
    bool attached = false;
    JNIEnv *env = get_jni_env(s, &attached);
    if (env) {
        jstring jtitle = new_jstring_utf8_len(env, str.ptr, str.len);
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onTitleChanged, jtitle);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, jtitle);
    }
    release_jni_env(s, attached);
}

static void on_pwd_changed(GhosttyTerminal terminal, void *userdata) {
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !s->listener_ref || !s->mid_onPwdChanged) return;
    GhosttyString str = {0};
    if (ghostty_terminal_get(terminal, GHOSTTY_TERMINAL_DATA_PWD, &str) != GHOSTTY_SUCCESS) return;
    bool attached = false;
    JNIEnv *env = get_jni_env(s, &attached);
    if (env) {
        jstring jpwd = new_jstring_utf8_len(env, str.ptr, str.len);
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onPwdChanged, jpwd);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, jpwd);
    }
    release_jni_env(s, attached);
}

static void on_bell(GhosttyTerminal terminal, void *userdata) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !s->listener_ref || !s->mid_onBell) return;
    bool attached = false;
    JNIEnv *env = get_jni_env(s, &attached);
    if (env) {
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onBell);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    release_jni_env(s, attached);
}

static void on_desktop_notification(GhosttyTerminal terminal, void *userdata,
                                    const GhosttyTerminalDesktopNotification *notif) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !notif || !s->listener_ref || !s->mid_onNotification) return;
    bool attached = false;
    JNIEnv *env = get_jni_env(s, &attached);
    if (env) {
        jstring jtitle = new_jstring_utf8_len(env, notif->title.ptr, notif->title.len);
        jstring jbody = new_jstring_utf8_len(env, notif->body.ptr, notif->body.len);
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onNotification, jtitle, jbody);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, jtitle);
        (*env)->DeleteLocalRef(env, jbody);
    }
    release_jni_env(s, attached);
}

static void on_program_status(GhosttyTerminal terminal, void *userdata,
                              const GhosttyTerminalProgramStatus *report) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !report || !s->listener_ref || !s->mid_onProgramStatus) return;
    bool attached = false;
    JNIEnv *env = get_jni_env(s, &attached);
    if (env) {
        jstring jid = new_jstring_utf8_len(env, report->id.ptr, report->id.len);
        jstring japp = new_jstring_utf8_len(env, report->app.ptr, report->app.len);
        jstring jtitle = new_jstring_utf8_len(env, report->title.ptr, report->title.len);
        jstring jmsg = new_jstring_utf8_len(env, report->message.ptr, report->message.len);
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onProgramStatus,
                               (jint)report->state, (jint)report->kind, (jint)report->progress,
                               jid, japp, jtitle, jmsg);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, jid);
        (*env)->DeleteLocalRef(env, japp);
        (*env)->DeleteLocalRef(env, jtitle);
        (*env)->DeleteLocalRef(env, jmsg);
    }
    release_jni_env(s, attached);
}

static void on_clipboard_write(GhosttyTerminal terminal, void *userdata,
                               const GhosttyClipboardWrite *req) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!req) return;
    GhosttyClipboardWriteReply reply = GHOSTTY_INIT_SIZED(GhosttyClipboardWriteReply);
    reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_SUCCESS;

    if (s && s->listener_ref && s->mid_onClipboardWrite) {
        const uint8_t *text_ptr = NULL;
        size_t text_len = 0;
        for (size_t i = 0; i < req->contents_len; i++) {
            if (req->contents[i].mime.len >= 10 &&
                memcmp(req->contents[i].mime.ptr, "text/plain", 10) == 0) {
                text_ptr = req->contents[i].data.ptr;
                text_len = req->contents[i].data.len;
                break;
            }
        }
        bool attached = false;
        JNIEnv *env = get_jni_env(s, &attached);
        if (env) {
            jstring jtext = new_jstring_utf8_len(env, text_ptr, text_len);
            (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onClipboardWrite, jtext);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            (*env)->DeleteLocalRef(env, jtext);
        }
        release_jni_env(s, attached);
    }
    req->reply(req, &reply);
}

static void on_clipboard_read(GhosttyTerminal terminal, void *userdata,
                              const GhosttyClipboardRead *req) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!req) return;
    GhosttyClipboardReadReply reply = GHOSTTY_INIT_SIZED(GhosttyClipboardReadReply);

    if (!s || !s->listener_ref || !s->mid_onClipboardRead) {
        reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_UNSUPPORTED;
        req->reply(req, &reply);
        return;
    }

    bool attached = false;
    JNIEnv *env = get_jni_env(s, &attached);
    if (!env) {
        reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_IO_ERROR;
        req->reply(req, &reply);
        return;
    }

    jstring jtext = (jstring)(*env)->CallObjectMethod(env, s->listener_ref, s->mid_onClipboardRead);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        jtext = NULL;
    }
    if (!jtext) {
        reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_DENIED;
        req->reply(req, &reply);
        release_jni_env(s, attached);
        return;
    }

    const char *utf = (*env)->GetStringUTFChars(env, jtext, NULL);
    jsize utf_len = (*env)->GetStringUTFLength(env, jtext);
    static const char mime_str[] = "text/plain";
    GhosttyClipboardContent content = {
        .mime = { .ptr = (const uint8_t *)mime_str, .len = sizeof(mime_str) - 1 },
        .data = { .ptr = (const uint8_t *)(utf ? utf : ""), .len = utf ? (size_t)utf_len : 0 },
    };
    reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_SUCCESS;
    reply.contents = &content;
    reply.contents_len = 1;
    req->reply(req, &reply);

    if (utf) (*env)->ReleaseStringUTFChars(env, jtext, utf);
    (*env)->DeleteLocalRef(env, jtext);
    release_jni_env(s, attached);
}

static void *reader_thread_fn(void *arg) {
    marks_vt_session_t *s = (marks_vt_session_t *)arg;
    uint8_t buf[32768];

    JNIEnv *reader_env = NULL;
    bool reader_attached = false;
    if (s->jvm) {
        jint rc = (*s->jvm)->GetEnv(s->jvm, (void **)&reader_env, JNI_VERSION_1_6);
        if (rc == JNI_EDETACHED) {
            if ((*s->jvm)->AttachCurrentThread(s->jvm, &reader_env, NULL) == JNI_OK) {
                reader_attached = true;
            } else {
                reader_env = NULL;
            }
        }
    }

    while (!s->stop_requested && s->sock_fd >= 0) {
        int timeout_ms = 250;
        if (s->render_hold) {
            uint64_t elapsed = monotonic_ns() - s->hold_start_ns;
            if (elapsed >= RENDER_HOLD_WATCHDOG_NS) {
                s->render_hold = false;
                notify_frame_dirty(s);
                timeout_ms = 250;
            } else {
                uint64_t rem_ms = (RENDER_HOLD_WATCHDOG_NS - elapsed + 999999ULL) / 1000000ULL;
                timeout_ms = (int)(rem_ms < 1 ? 1 : rem_ms);
            }
        }

        struct pollfd pfd = { .fd = s->sock_fd, .events = POLLIN, .revents = 0 };
        int prc = poll(&pfd, 1, timeout_ms);
        if (prc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (prc == 0) {
            if (s->render_hold && (monotonic_ns() - s->hold_start_ns >= RENDER_HOLD_WATCHDOG_NS)) {
                s->render_hold = false;
                notify_frame_dirty(s);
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
                    notify_frame_dirty(s);
                } else if (monotonic_ns() - s->hold_start_ns >= RENDER_HOLD_WATCHDOG_NS) {
                    s->render_hold = false;
                    notify_frame_dirty(s);
                }
            } else if (n == 0 || (n < 0 && errno != EINTR && errno != EAGAIN)) {
                break;
            }
        }
    }

    if (s->render_hold) {
        s->render_hold = false;
        notify_frame_dirty(s);
    }

    if (reader_env && s->listener_ref && s->mid_onSessionClosed) {
        (*reader_env)->CallVoidMethod(reader_env, s->listener_ref, s->mid_onSessionClosed);
        if ((*reader_env)->ExceptionCheck(reader_env)) (*reader_env)->ExceptionClear(reader_env);
    }
    if (reader_attached && s->jvm) {
        (*s->jvm)->DetachCurrentThread(s->jvm);
    }
    return NULL;
}

static inline uint32_t rgb_to_argb(GhosttyColorRgb c) {
    return 0xFF000000u | ((uint32_t)c.r << 16) | ((uint32_t)c.g << 8) | (uint32_t)c.b;
}

static uint32_t resolve_style_color_argb(GhosttyStyleColor sc,
                                         const GhosttyRenderStateColors *colors,
                                         uint32_t fallback_argb) {
    switch (sc.tag) {
        case GHOSTTY_STYLE_COLOR_RGB:
            return rgb_to_argb(sc.value.rgb);
        case GHOSTTY_STYLE_COLOR_PALETTE:
            return rgb_to_argb(colors->palette[sc.value.palette]);
        default:
            return fallback_argb;
    }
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
        s->mid_onFrameDirty = (*env)->GetMethodID(env, lcls, "onFrameDirty", "()V");
        s->mid_onTitleChanged = (*env)->GetMethodID(env, lcls, "onTitleChanged", "(Ljava/lang/String;)V");
        s->mid_onPwdChanged = (*env)->GetMethodID(env, lcls, "onPwdChanged", "(Ljava/lang/String;)V");
        s->mid_onClipboardWrite = (*env)->GetMethodID(env, lcls, "onClipboardWrite", "(Ljava/lang/String;)V");
        s->mid_onClipboardRead = (*env)->GetMethodID(env, lcls, "onClipboardRead", "()Ljava/lang/String;");
        s->mid_onNotification = (*env)->GetMethodID(env, lcls, "onNotification", "(Ljava/lang/String;Ljava/lang/String;)V");
        s->mid_onProgramStatus = (*env)->GetMethodID(env, lcls, "onProgramStatus", "(IIILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
        s->mid_onBell = (*env)->GetMethodID(env, lcls, "onBell", "()V");
        s->mid_onSessionClosed = (*env)->GetMethodID(env, lcls, "onSessionClosed", "()V");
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
        LOGE("Failed to initialize libghostty-vt objects");
        free(s);
        return 0;
    }

    ghostty_terminal_resize(s->terminal, s->cols, s->rows, s->cell_w, s->cell_h);

    size_t max_bytes = 16u * 1024u * 1024u;
    size_t max_lines = 10000u;
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES, &max_bytes);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_LINES, &max_lines);

    static const char terminfo_name[] = "xterm-256color";
    GhosttyString ti = { .ptr = (const uint8_t *)terminfo_name, .len = sizeof(terminfo_name) - 1 };
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_TERMINFO_NAME, &ti);

    GhosttyColorRgb default_fg = { .r = 0xE6, .g = 0xED, .b = 0xF3 };
    GhosttyColorRgb default_bg = { .r = 0x0D, .g = 0x11, .b = 0x17 };
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, &default_fg);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, &default_bg);

    GhosttyTerminalModeConfig modes[] = {
        { .mode = GHOSTTY_MODE_GRAPHEME_CLUSTER, .value = true },
        { .mode = GHOSTTY_MODE_MOUSE_ALTERNATE_SCROLL, .value = true },
    };
    for (size_t i = 0; i < sizeof(modes) / sizeof(modes[0]); i++) {
        ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_MODE_DEFAULT, &modes[i]);
    }

    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_USERDATA, s);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_WRITE_PTY, (const void *)on_write_pty);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_RENDER_HOLD, (const void *)on_render_hold);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SIZE, (const void *)on_size_report);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_COLOR_SCHEME, (const void *)on_color_scheme);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_DEVICE_ATTRIBUTES, (const void *)on_device_attributes);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_XTVERSION, (const void *)on_xtversion);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_TITLE_CHANGED, (const void *)on_title_changed);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_PWD_CHANGED, (const void *)on_pwd_changed);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_BELL, (const void *)on_bell);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_DESKTOP_NOTIFICATION, (const void *)on_desktop_notification);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_PROGRAM_STATUS, (const void *)on_program_status);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_CLIPBOARD_WRITE, (const void *)on_clipboard_write);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_CLIPBOARD_READ, (const void *)on_clipboard_read);

    return (jlong)(intptr_t)s;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeDestroy(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return;

    s->stop_requested = true;
    pthread_mutex_lock(&s->write_lock);
    int fd = s->sock_fd;
    s->sock_fd = -1;
    if (fd >= 0) {
        shutdown(fd, SHUT_RDWR);
        close(fd);
    }
    pthread_mutex_unlock(&s->write_lock);

    if (s->reader_started) {
        pthread_join(s->reader_thread, NULL);
        s->reader_started = false;
    }

    if (s->listener_ref) {
        (*env)->DeleteGlobalRef(env, s->listener_ref);
        s->listener_ref = NULL;
    }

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
Java_com_marks_terminal_vt_GhosttyNative_nativeAttachSocketFd(
    JNIEnv *env, jclass clazz, jlong handle, jint sock_fd) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || sock_fd < 0) return JNI_FALSE;

    int sndbuf = 512 * 1024;
    int rcvbuf = 512 * 1024;
    setsockopt(sock_fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    setsockopt(sock_fd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));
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
Java_com_marks_terminal_vt_GhosttyNative_nativeFeedBytes(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray data, jint offset, jint len) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !data || len <= 0) return;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return;
    pthread_mutex_lock(&s->lock);
    ghostty_terminal_vt_write(s->terminal, (const uint8_t *)(bytes + offset), (size_t)len);
    pthread_mutex_unlock(&s->lock);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    if (!s->render_hold) notify_frame_dirty(s);
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeWriteBytes(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray data) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !data) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0) return JNI_TRUE;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return JNI_FALSE;

    pthread_mutex_lock(&s->write_lock);
    int rc = (s->sock_fd >= 0) ? write_all_fd(s->sock_fd, (const uint8_t *)bytes, (size_t)len) : -1;
    pthread_mutex_unlock(&s->write_lock);

    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeResize(
    JNIEnv *env, jclass clazz, jlong handle, jint cols, jint rows, jint cell_w, jint cell_h) {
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
    notify_frame_dirty(s);
}

JNIEXPORT jint JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeUpdateAndPackSnapshot(
    JNIEnv *env, jclass clazz, jlong handle, jobject direct_buf, jboolean force_full) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !direct_buf) return -1;

    uint8_t *out = (uint8_t *)(*env)->GetDirectBufferAddress(env, direct_buf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, direct_buf);
    if (!out || cap < SNAPSHOT_HEADER_INTS * 4) return -1;

    GhosttyTerminalScrollbar sb = {0};
    GhosttyTerminalScreen active_screen = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
    bool mouse_tracking = false;
    bool has_selection = false;
    GhosttySelection active_sel = {0};

    atomic_store(&s->frame_dirty_notified, false);

    pthread_mutex_lock(&s->lock);
    GhosttyResult r_begin = ghostty_render_state_begin_update(s->render_state, s->terminal);
    if (r_begin == GHOSTTY_SUCCESS) {
        ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &sb);
        ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &active_screen);
        ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING, &mouse_tracking);
        if (ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_SELECTION, &active_sel) == GHOSTTY_SUCCESS) {
            has_selection = true;
        }
    }
    pthread_mutex_unlock(&s->lock);

    if (r_begin != GHOSTTY_SUCCESS) return -1;
    if (ghostty_render_state_end_update(s->render_state) != GHOSTTY_SUCCESS) return -1;

    uint16_t cols = 0, rows = 0;
    GhosttyRenderStateDirty dirty = GHOSTTY_RENDER_STATE_DIRTY_FALSE;
    ghostty_render_state_get(s->render_state, GHOSTTY_RENDER_STATE_DATA_COLS, &cols);
    ghostty_render_state_get(s->render_state, GHOSTTY_RENDER_STATE_DATA_ROWS, &rows);
    ghostty_render_state_get(s->render_state, GHOSTTY_RENDER_STATE_DATA_DIRTY, &dirty);

    if (dirty == GHOSTTY_RENDER_STATE_DIRTY_FALSE && !force_full) {
        return 0;
    }

    size_t grid_bytes = (size_t)rows * (4u + (size_t)cols * 20u);
    size_t header_bytes = SNAPSHOT_HEADER_INTS * 4u;
    size_t utf8_start = header_bytes + grid_bytes;
    if ((size_t)cap < utf8_start + 4096u) {
        return -(jint)(utf8_start + 65536u);
    }

    GhosttyRenderStateColors colors = GHOSTTY_INIT_SIZED(GhosttyRenderStateColors);
    ghostty_render_state_get(s->render_state, GHOSTTY_RENDER_STATE_DATA_COLORS, &colors);
    uint32_t default_bg = rgb_to_argb(colors.background);
    uint32_t default_fg = rgb_to_argb(colors.foreground);

    GhosttyRenderStateCursor cursor = GHOSTTY_INIT_SIZED(GhosttyRenderStateCursor);
    ghostty_render_state_get(s->render_state, GHOSTTY_RENDER_STATE_DATA_CURSOR, &cursor);

    uint32_t cursor_flags = 0;
    if (cursor.visible) cursor_flags |= (1u << 0);
    if (cursor.blinking) cursor_flags |= (1u << 1);
    if (cursor.wide_tail) cursor_flags |= (1u << 2);
    if (cursor.password_input) cursor_flags |= (1u << 3);
    cursor_flags |= (((uint32_t)cursor.visual_style & 0x7u) << 8);
    if (active_screen == GHOSTTY_TERMINAL_SCREEN_ALTERNATE) cursor_flags |= (1u << 12);
    if (mouse_tracking) cursor_flags |= (1u << 13);
    if (has_selection) cursor_flags |= (1u << 14);

    int32_t *hdr = (int32_t *)out;
    hdr[0] = (int32_t)cols;
    hdr[1] = (int32_t)rows;
    hdr[2] = (int32_t)(force_full && dirty == GHOSTTY_RENDER_STATE_DIRTY_FALSE ? GHOSTTY_RENDER_STATE_DIRTY_FULL : dirty);
    hdr[3] = (int32_t)default_bg;
    hdr[4] = (int32_t)default_fg;
    hdr[5] = cursor.viewport_has_value ? (int32_t)cursor.viewport_x : -1;
    hdr[6] = cursor.viewport_has_value ? (int32_t)cursor.viewport_y : -1;
    hdr[7] = (int32_t)cursor_flags;
    hdr[8] = colors.cursor_has_value ? (int32_t)rgb_to_argb(colors.cursor) : 0;
    hdr[9] = (int32_t)(sb.total > INT32_MAX ? INT32_MAX : sb.total);
    hdr[10] = (int32_t)(sb.offset > INT32_MAX ? INT32_MAX : sb.offset);
    hdr[11] = (int32_t)(sb.len > INT32_MAX ? INT32_MAX : sb.len);
    hdr[12] = (int32_t)utf8_start;
    hdr[14] = 0;
    hdr[15] = 0;

    size_t utf8_pos = 0;
    size_t utf8_cap = (size_t)cap - utf8_start;

    ghostty_render_state_get(s->render_state, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &s->row_iter);
    uint16_t y = 0;
    while (y < rows && ghostty_render_state_row_iterator_next(s->row_iter)) {
        bool row_dirty = false;
        ghostty_render_state_row_get(s->row_iter, GHOSTTY_RENDER_STATE_ROW_DATA_DIRTY, &row_dirty);

        uint8_t *row_ptr = out + header_bytes + (size_t)y * (4u + (size_t)cols * 20u);
        int32_t row_meta = (row_dirty ? 1 : 0) | (((int32_t)y) << 1);
        memcpy(row_ptr, &row_meta, 4);
        int32_t *cell_out = (int32_t *)(row_ptr + 4);

        ghostty_render_state_row_get(s->row_iter, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &s->row_cells);
        uint16_t x = 0;
        while (x < cols && ghostty_render_state_row_cells_next(s->row_cells)) {
            uint32_t glen = 0;
            ghostty_render_state_row_cells_get(
                s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN, &glen);

            int32_t cp_or_pool = 0;
            if (glen == 1) {
                uint32_t cp = 0;
                GhosttyCodepointBuffer gbuf = { .ptr = &cp, .cap = 1 };
                if (ghostty_render_state_row_cells_get(
                        s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF, &gbuf) == GHOSTTY_SUCCESS &&
                    gbuf.len >= 1) {
                    cp_or_pool = (int32_t)cp;
                }
            } else if (glen > 1) {
                char u8tmp[256];
                GhosttyBuffer u8buf = { .ptr = (uint8_t *)u8tmp, .cap = sizeof(u8tmp) };
                if (ghostty_render_state_row_cells_get(
                        s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_UTF8, &u8buf) == GHOSTTY_SUCCESS &&
                    u8buf.len > 0 && u8buf.len <= 0xFFFFu) {
                    size_t need = 2u + u8buf.len;
                    if (utf8_pos + need > utf8_cap) {
                        return -(jint)(utf8_start + utf8_pos + need + 65536u);
                    }
                    uint16_t blen = (uint16_t)u8buf.len;
                    memcpy(out + utf8_start + utf8_pos, &blen, 2);
                    memcpy(out + utf8_start + utf8_pos + 2, u8tmp, blen);
                    cp_or_pool = -(int32_t)(utf8_pos + 1);
                    utf8_pos += need;
                }
            }

            GhosttyColorRgb bg_rgb, fg_rgb;
            uint32_t bg_argb = default_bg;
            uint32_t fg_argb = default_fg;
            if (ghostty_render_state_row_cells_get(
                    s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &bg_rgb) == GHOSTTY_SUCCESS) {
                bg_argb = rgb_to_argb(bg_rgb);
            }
            if (ghostty_render_state_row_cells_get(
                    s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR, &fg_rgb) == GHOSTTY_SUCCESS) {
                fg_argb = rgb_to_argb(fg_rgb);
            }

            GhosttyStyle style = {0};
            bool has_styling = false;
            ghostty_render_state_row_cells_get(
                s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_HAS_STYLING, &has_styling);
            if (has_styling) {
                ghostty_render_state_row_cells_get(
                    s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE, &style);
            }

            bool selected = false;
            ghostty_render_state_row_cells_get(
                s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_SELECTED, &selected);

            GhosttyCell raw_cell = 0;
            GhosttyCellWide wide = GHOSTTY_CELL_WIDE_NARROW;
            if (ghostty_render_state_row_cells_get(
                    s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw_cell) == GHOSTTY_SUCCESS) {
                ghostty_cell_get(raw_cell, GHOSTTY_CELL_DATA_WIDE, &wide);
            }

            uint32_t flags = (uint32_t)(style.flags & 0xFFu);
            if (selected) flags |= SNAP_FLAG_SELECTED;
            flags |= (((uint32_t)wide & 0x3u) << SNAP_FLAG_WIDE_SHIFT);
            uint32_t ul_style = (uint32_t)GHOSTTY_STYLE_UNDERLINE(style);
            flags |= ((ul_style & 0x7u) << SNAP_FLAG_UL_SHIFT);

            uint32_t ul_argb = 0;
            if (ul_style != 0 && style.underline_color.tag != GHOSTTY_STYLE_COLOR_NONE) {
                ul_argb = resolve_style_color_argb(style.underline_color, &colors, fg_argb);
            }

            cell_out[0] = cp_or_pool;
            cell_out[1] = (int32_t)fg_argb;
            cell_out[2] = (int32_t)bg_argb;
            cell_out[3] = (int32_t)flags;
            cell_out[4] = (int32_t)ul_argb;
            cell_out += 5;
            x++;
        }
        while (x < cols) {
            cell_out[0] = 0;
            cell_out[1] = (int32_t)default_fg;
            cell_out[2] = (int32_t)default_bg;
            cell_out[3] = 0;
            cell_out[4] = 0;
            cell_out += 5;
            x++;
        }
        y++;
    }

    hdr[13] = (int32_t)utf8_pos;
    if (dirty != GHOSTTY_RENDER_STATE_DIRTY_FALSE) {
        ghostty_render_state_clean(s->render_state);
    }
    return (jint)(utf8_start + utf8_pos);
}

JNIEXPORT jbyteArray JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeEncodeKey(
    JNIEnv *env, jclass clazz, jlong handle, jint action, jint key_code,
    jint mods, jint unshifted_cp, jstring utf8_text, jboolean write_to_pty) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return NULL;

    const char *utf = utf8_text ? (*env)->GetStringUTFChars(env, utf8_text, NULL) : NULL;

    pthread_mutex_lock(&s->lock);
    ghostty_key_encoder_set_from_terminal(s->key_encoder, s->terminal);
    ghostty_key_event_set_action(s->key_event, (GhosttyKeyAction)action);
    ghostty_key_event_set_key(s->key_event, (GhosttyKey)key_code);
    ghostty_key_event_set_mods(s->key_event, (GhosttyMods)mods);
    ghostty_key_event_set_unshifted_codepoint(s->key_event, (uint32_t)unshifted_cp);
    if (utf && *utf) {
        GhosttyString ks = { .ptr = (const uint8_t *)utf, .len = strlen(utf) };
        ghostty_key_event_set_utf8(s->key_event, ks);
    } else {
        GhosttyString empty_ks = { .ptr = NULL, .len = 0 };
        ghostty_key_event_set_utf8(s->key_event, empty_ks);
    }

    uint8_t buf[128];
    size_t written = 0;
    GhosttyResult res = ghostty_key_encoder_encode(
        s->key_encoder, s->key_event, buf, sizeof(buf), &written);
    pthread_mutex_unlock(&s->lock);

    if (utf) (*env)->ReleaseStringUTFChars(env, utf8_text, utf);
    if (res != GHOSTTY_SUCCESS || written == 0) return NULL;

    if (write_to_pty) {
        pthread_mutex_lock(&s->write_lock);
        if (s->sock_fd >= 0) write_all_fd(s->sock_fd, buf, written);
        pthread_mutex_unlock(&s->write_lock);
    }

    jbyteArray arr = (*env)->NewByteArray(env, (jsize)written);
    if (arr) (*env)->SetByteArrayRegion(env, arr, 0, (jsize)written, (const jbyte *)buf);
    return arr;
}

JNIEXPORT jbyteArray JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeEncodeMouse(
    JNIEnv *env, jclass clazz, jlong handle, jint action, jint button,
    jint mods, jfloat x_px, jfloat y_px, jint screen_w, jint screen_h,
    jboolean write_to_pty) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return NULL;

    pthread_mutex_lock(&s->lock);
    ghostty_mouse_encoder_set_from_terminal(s->mouse_encoder, s->terminal);
    GhosttyMouseEncoderSize sz = {
        .size = sizeof(GhosttyMouseEncoderSize),
        .screen_width = (uint32_t)(screen_w > 0 ? screen_w : 1),
        .screen_height = (uint32_t)(screen_h > 0 ? screen_h : 1),
        .cell_width = s->cell_w ? s->cell_w : 10,
        .cell_height = s->cell_h ? s->cell_h : 20,
    };
    ghostty_mouse_encoder_set(s->mouse_encoder, GHOSTTY_MOUSE_ENCODER_OPT_SIZE, &sz);
    ghostty_mouse_event_set_action(s->mouse_event, (GhosttyMouseAction)action);
    if (button > 0) {
        ghostty_mouse_event_set_button(s->mouse_event, (GhosttyMouseButton)button);
    } else {
        ghostty_mouse_event_clear_button(s->mouse_event);
    }
    ghostty_mouse_event_set_mods(s->mouse_event, (GhosttyMods)mods);
    ghostty_mouse_event_set_position(s->mouse_event, (GhosttyMousePosition){ .x = x_px, .y = y_px });

    uint8_t buf[128];
    size_t written = 0;
    GhosttyResult res = ghostty_mouse_encoder_encode(
        s->mouse_encoder, s->mouse_event, buf, sizeof(buf), &written);
    pthread_mutex_unlock(&s->lock);

    if (res != GHOSTTY_SUCCESS || written == 0) return NULL;

    if (write_to_pty) {
        pthread_mutex_lock(&s->write_lock);
        if (s->sock_fd >= 0) write_all_fd(s->sock_fd, buf, written);
        pthread_mutex_unlock(&s->write_lock);
    }

    jbyteArray arr = (*env)->NewByteArray(env, (jsize)written);
    if (arr) (*env)->SetByteArrayRegion(env, arr, 0, (jsize)written, (const jbyte *)buf);
    return arr;
}

typedef struct {
    const uint8_t *ptr;
    size_t len;
} paste_buf_ctx_t;

static bool paste_read_cb(void *userdata, GhosttyString mime, GhosttyWriter writer) {
    (void)mime;
    paste_buf_ctx_t *ctx = (paste_buf_ctx_t *)userdata;
    if (!ctx || !ctx->ptr || ctx->len == 0) return true;
    return writer.write(writer.userdata, ctx->ptr, ctx->len);
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativePasteText(
    JNIEnv *env, jclass clazz, jlong handle, jstring text, jboolean is_clipboard) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !text) return JNI_FALSE;

    const char *utf = (*env)->GetStringUTFChars(env, text, NULL);
    jsize utf_len = (*env)->GetStringUTFLength(env, text);
    if (!utf) return JNI_FALSE;

    static const char mime_str[] = "text/plain";
    GhosttyString mime = { .ptr = (const uint8_t *)mime_str, .len = sizeof(mime_str) - 1 };
    paste_buf_ctx_t ctx = { .ptr = (const uint8_t *)utf, .len = (size_t)utf_len };

    GhosttyPaste paste = {
        .size = sizeof(GhosttyPaste),
        .location = GHOSTTY_CLIPBOARD_LOCATION_STANDARD,
        .source = is_clipboard ? GHOSTTY_PASTE_SOURCE_CLIPBOARD : GHOSTTY_PASTE_SOURCE_TEXT,
        .mimes = &mime,
        .mimes_len = 1,
        .reader = { .read = paste_read_cb, .userdata = &ctx },
        .allow_unsafe = true,
    };

    bool pasted = false;
    pthread_mutex_lock(&s->lock);
    GhosttyResult rc = ghostty_terminal_paste(s->terminal, &paste, &pasted);
    pthread_mutex_unlock(&s->lock);

    (*env)->ReleaseStringUTFChars(env, text, utf);
    return (rc == GHOSTTY_SUCCESS && pasted) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeScrollViewport(
    JNIEnv *env, jclass clazz, jlong handle, jint behavior_tag, jint delta_or_row) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return;

    GhosttyTerminalScrollViewport sv = {0};
    sv.tag = (GhosttyTerminalScrollViewportTag)behavior_tag;
    if (sv.tag == GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA) {
        sv.value.delta = (intptr_t)delta_or_row;
    } else if (sv.tag == GHOSTTY_TERMINAL_SCROLL_VIEWPORT_ROW) {
        sv.value.row = (size_t)(delta_or_row < 0 ? 0 : delta_or_row);
    }

    pthread_mutex_lock(&s->lock);
    ghostty_terminal_scroll_viewport(s->terminal, sv);
    pthread_mutex_unlock(&s->lock);
    notify_frame_dirty(s);
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSelectionGesture(
    JNIEnv *env, jclass clazz, jlong handle, jint event_type,
    jint col, jint row, jfloat x_px, jfloat y_px, jint screen_h) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;

    pthread_mutex_lock(&s->lock);
    GhosttySelectionGestureEvent ev = NULL;
    switch (event_type) {
        case GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_PRESS:      ev = s->sel_press; break;
        case GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DRAG:       ev = s->sel_drag; break;
        case GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_RELEASE:    ev = s->sel_release; break;
        case GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DEEP_PRESS: ev = s->sel_deep_press; break;
        default: break;
    }
    if (!ev) {
        pthread_mutex_unlock(&s->lock);
        return JNI_FALSE;
    }

    uint16_t cx = (uint16_t)(col < 0 ? 0 : (col >= s->cols ? s->cols - 1 : col));
    uint32_t cy = (uint32_t)(row < 0 ? 0 : (row >= s->rows ? s->rows - 1 : row));
    GhosttyGridRef ref = {0};
    GhosttyPoint pt = {
        .tag = GHOSTTY_POINT_TAG_VIEWPORT,
        .value = { .coordinate = { .x = cx, .y = cy } },
    };
    if (ghostty_terminal_grid_ref(s->terminal, pt, &ref) == GHOSTTY_SUCCESS) {
        ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_REF, &ref);
    }
    if (event_type == GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_PRESS ||
        event_type == GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DRAG) {
        GhosttySurfacePosition pos = { .x = x_px, .y = y_px };
        ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_POSITION, &pos);
    }
    if (event_type == GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DRAG) {
        GhosttySelectionGestureGeometry geom = {
            .columns = s->cols,
            .cell_width = s->cell_w ? s->cell_w : 10,
            .padding_left = 0,
            .screen_height = (uint32_t)(screen_h > 0 ? screen_h : 1),
        };
        ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_GEOMETRY, &geom);
    }

    GhosttySelection sel = {0};
    GhosttyResult rc = ghostty_selection_gesture_event(s->sel_gesture, s->terminal, ev, &sel);
    if (rc == GHOSTTY_SUCCESS) {
        ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &sel);
    }
    pthread_mutex_unlock(&s->lock);

    if (rc == GHOSTTY_SUCCESS) {
        notify_frame_dirty(s);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeGetSelectedText(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return NULL;

    pthread_mutex_lock(&s->lock);
    GhosttySelection sel = {0};
    if (ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_SELECTION, &sel) != GHOSTTY_SUCCESS) {
        pthread_mutex_unlock(&s->lock);
        return NULL;
    }
    GhosttyFormatter fmt = NULL;
    if (ghostty_formatter_terminal_new(NULL, &fmt, s->terminal) != GHOSTTY_SUCCESS) {
        pthread_mutex_unlock(&s->lock);
        return NULL;
    }
    GhosttyFormatterFormat emit = GHOSTTY_FORMATTER_FORMAT_PLAIN;
    bool trim = true;
    ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_EMIT, &emit);
    ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_TRIM, &trim);
    ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_SELECTION, &sel);

    uint8_t *buf = NULL;
    size_t len = 0;
    GhosttyResult frc = ghostty_formatter_format_alloc(fmt, NULL, &buf, &len);
    ghostty_formatter_free(fmt);
    pthread_mutex_unlock(&s->lock);

    if (frc != GHOSTTY_SUCCESS || !buf) return NULL;
    jstring js = new_jstring_utf8_len(env, buf, len);
    ghostty_free(NULL, buf, len);
    return js;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeClearSelection(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return;
    pthread_mutex_lock(&s->lock);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, NULL);
    ghostty_selection_gesture_reset(s->sel_gesture, s->terminal);
    pthread_mutex_unlock(&s->lock);
    notify_frame_dirty(s);
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeIsRenderHeld(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;
    if (s->render_hold && (monotonic_ns() - s->hold_start_ns >= RENDER_HOLD_WATCHDOG_NS)) {
        s->render_hold = false;
    }
    if (s->render_hold) {
        atomic_store(&s->frame_dirty_notified, false);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}
