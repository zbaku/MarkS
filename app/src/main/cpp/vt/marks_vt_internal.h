#ifndef MARKS_VT_INTERNAL_H
#define MARKS_VT_INTERNAL_H

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "marks_vt_utf8.h"

#include <android/log.h>
#include <ghostty/vt.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>

#define VT_LOG_TAG              "marks_vt"
#define VT_LOGE(...)            __android_log_print(ANDROID_LOG_ERROR, VT_LOG_TAG, __VA_ARGS__)

#define RENDER_HOLD_WATCHDOG_NS (40ULL * 1000ULL * 1000ULL)
#define SNAPSHOT_HEADER_INTS    16
#define VT_SCROLLBACK_MAX_BYTES (32u * 1024u * 1024u)
#define VT_SCROLLBACK_MAX_LINES 20000u
#define VT_CONTINUATION_MAX     (64u * 1024u)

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
    GhosttySearch search;
    char *search_needle;
    size_t search_needle_len;
    bool search_case_sensitive;

    pthread_mutex_t lock;
    pthread_mutex_t write_lock;

    uint16_t cols;
    uint16_t rows;
    uint32_t cell_w;
    uint32_t cell_h;

    int sock_fd;
    pthread_t reader_thread;
    bool reader_started;
    _Atomic bool stop_requested;
    _Atomic bool socket_alive;
    _Atomic bool closed_notified;

    _Atomic bool render_hold;
    _Atomic uint64_t hold_start_ns;
    _Atomic bool frame_dirty_notified;
    bool has_packed_snapshot;

    JavaVM *jvm;
    jobject listener_ref;
    jmethodID mid_onFrameDirty;
    jmethodID mid_onTitleChanged;
    jmethodID mid_onPwdChanged;
    jmethodID mid_onClipboardWrite;
    jmethodID mid_onClipboardRead;
    jmethodID mid_onClipboardWriteMime;
    jmethodID mid_onClipboardReadMime;
    jmethodID mid_onNotification;
    jmethodID mid_onProgramStatus;
    jmethodID mid_onBell;
    jmethodID mid_onSessionClosed;
} marks_vt_session_t;

// Shared helpers (marks_vt_session.c)
uint64_t vt_monotonic_ns(void);
int vt_write_all_fd(int fd, const uint8_t *data, size_t len);
JNIEnv *vt_get_jni_env(marks_vt_session_t *s, bool *did_attach);
void vt_release_jni_env(marks_vt_session_t *s, bool did_attach);
jstring vt_new_jstring_utf8_len(JNIEnv *env, const uint8_t *ptr, size_t len);
uint8_t *vt_jstring_to_utf8(JNIEnv *env, jstring jstr, size_t *out_len);
void vt_notify_frame_dirty(marks_vt_session_t *s);
void vt_mark_socket_closed_and_notify(marks_vt_session_t *s, JNIEnv *existing_env);
void vt_configure_terminal(marks_vt_session_t *s);

// Callbacks registration (marks_vt_callbacks.c)
void vt_register_callbacks(marks_vt_session_t *s);

#endif // MARKS_VT_INTERNAL_H
