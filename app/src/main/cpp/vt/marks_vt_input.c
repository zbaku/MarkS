// Keyboard, mouse, MIME/text paste, viewport scroll, and selection gesture JNI methods.
#include "marks_vt_internal.h"

#include <stdlib.h>
#include <string.h>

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

JNIEXPORT jbyteArray JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeEncodeKey(
    JNIEnv *env, jclass clazz, jlong handle, jint action, jint key_code,
    jint mods, jint unshifted_cp, jstring utf8_text, jboolean write_to_pty) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return NULL;
    size_t utf_len = 0;
    uint8_t *utf = vt_jstring_to_utf8(env, utf8_text, &utf_len);

    pthread_mutex_lock(&s->lock);
    ghostty_key_encoder_set_from_terminal(s->key_encoder, s->terminal);
    ghostty_key_event_set_action(s->key_event, (GhosttyKeyAction)action);
    ghostty_key_event_set_key(s->key_event, (GhosttyKey)key_code);
    ghostty_key_event_set_mods(s->key_event, (GhosttyMods)mods);
    ghostty_key_event_set_unshifted_codepoint(s->key_event, (uint32_t)unshifted_cp);
    GhosttyString ks = { .ptr = (utf && utf_len > 0) ? utf : NULL, .len = (utf && utf_len > 0) ? utf_len : 0 };
    ghostty_key_event_set_utf8(s->key_event, ks);

    uint8_t buf[2048];
    size_t written = 0;
    GhosttyResult res = ghostty_key_encoder_encode(s->key_encoder, s->key_event, buf, sizeof(buf), &written);
    pthread_mutex_unlock(&s->lock);

    free(utf);
    if (res != GHOSTTY_SUCCESS || written == 0) return NULL;

    if (write_to_pty) {
        bool had_sock = false;
        int wrc = 0;
        pthread_mutex_lock(&s->write_lock);
        if (s->sock_fd >= 0) {
            had_sock = true;
            wrc = vt_write_session(s, buf, written);
        }
        pthread_mutex_unlock(&s->write_lock);
        if (had_sock && wrc < 0) {
            vt_mark_socket_closed_and_notify(s, env);
            return NULL;
        }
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
    uint32_t cw = s->cell_w > 0 ? s->cell_w : 1;
    uint32_t ch = s->cell_h > 0 ? s->cell_h : 1;
    GhosttyMouseEncoderSize sz = {
        .size = sizeof(GhosttyMouseEncoderSize),
        .screen_width = (uint32_t)(screen_w > 0 ? (uint32_t)screen_w : (uint32_t)s->cols * cw),
        .screen_height = (uint32_t)(screen_h > 0 ? (uint32_t)screen_h : (uint32_t)s->rows * ch),
        .cell_width = cw,
        .cell_height = ch,
    };
    ghostty_mouse_encoder_set(s->mouse_encoder, GHOSTTY_MOUSE_ENCODER_OPT_SIZE, &sz);
    ghostty_mouse_event_set_action(s->mouse_event, (GhosttyMouseAction)action);
    if (button > 0) ghostty_mouse_event_set_button(s->mouse_event, (GhosttyMouseButton)button);
    else ghostty_mouse_event_clear_button(s->mouse_event);
    ghostty_mouse_event_set_mods(s->mouse_event, (GhosttyMods)mods);
    ghostty_mouse_event_set_position(s->mouse_event, (GhosttyMousePosition){ .x = x_px, .y = y_px });

    uint8_t buf[2048];
    size_t written = 0;
    GhosttyResult res = ghostty_mouse_encoder_encode(s->mouse_encoder, s->mouse_event, buf, sizeof(buf), &written);
    pthread_mutex_unlock(&s->lock);

    if (res != GHOSTTY_SUCCESS || written == 0) return NULL;
    if (write_to_pty) {
        bool had_sock = false;
        int wrc = 0;
        pthread_mutex_lock(&s->write_lock);
        if (s->sock_fd >= 0) {
            had_sock = true;
            wrc = vt_write_session(s, buf, written);
        }
        pthread_mutex_unlock(&s->write_lock);
        if (had_sock && wrc < 0) {
            vt_mark_socket_closed_and_notify(s, env);
            return NULL;
        }
    }
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)written);
    if (arr) (*env)->SetByteArrayRegion(env, arr, 0, (jsize)written, (const jbyte *)buf);
    return arr;
}

static jboolean paste_mime_impl(marks_vt_session_t *s, const char *mime_str, size_t mime_len,
                                const uint8_t *data, size_t data_len, bool is_clipboard) {
    GhosttyString mime = { .ptr = (const uint8_t *)mime_str, .len = mime_len };
    paste_buf_ctx_t ctx = { .ptr = data, .len = data_len };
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
    return (rc == GHOSTTY_SUCCESS && pasted) ? JNI_TRUE : JNI_FALSE;
}

static bool is_plain_single_line_utf8(const uint8_t *data, size_t len) {
    if (!data || len == 0) return false;
    for (size_t i = 0; i < len; i++) {
        if (data[i] < 0x20 || data[i] == 0x7F) return false;
    }
    return true;
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativePasteText(
    JNIEnv *env, jclass clazz, jlong handle, jstring text, jboolean is_clipboard) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !text) return JNI_FALSE;
    size_t utf_len = 0;
    uint8_t *utf = vt_jstring_to_utf8(env, text, &utf_len);
    if (!utf) return JNI_FALSE;

    if (is_clipboard == JNI_FALSE && is_plain_single_line_utf8(utf, utf_len)) {
        bool direct_plain = false;
        pthread_mutex_lock(&s->lock);
        GhosttyTerminalScreen screen = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
        GhosttyTerminalModeConfig paste_evt_mode = {
            .mode = GHOSTTY_MODE_KITTY_PASTE_EVENTS,
            .value = false,
        };
        ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &screen);
        ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_MODE, &paste_evt_mode);
        if (screen == GHOSTTY_TERMINAL_SCREEN_PRIMARY && !paste_evt_mode.value) {
            direct_plain = true;
        }
        pthread_mutex_unlock(&s->lock);

        if (direct_plain) {
            bool had_sock = false;
            int rc = -1;
            pthread_mutex_lock(&s->write_lock);
            if (s->sock_fd >= 0) {
                had_sock = true;
                rc = vt_write_session(s, utf, utf_len);
            }
            pthread_mutex_unlock(&s->write_lock);
            if (rc == 0) {
                free(utf);
                return JNI_TRUE;
            }
            if (had_sock && rc < 0) {
                vt_mark_socket_closed_and_notify(s, env);
                free(utf);
                return JNI_FALSE;
            }
        }
    }

    jboolean ok = paste_mime_impl(s, "text/plain", 10, utf, utf_len, is_clipboard == JNI_TRUE);
    free(utf);
    return ok;
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativePasteMime(
    JNIEnv *env, jclass clazz, jlong handle, jstring jmime, jbyteArray jdata, jboolean is_clipboard) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !jmime || !jdata) return JNI_FALSE;
    const char *mime = (*env)->GetStringUTFChars(env, jmime, NULL);
    jsize mime_len = (*env)->GetStringUTFLength(env, jmime);
    jsize data_len = (*env)->GetArrayLength(env, jdata);
    jbyte *bytes = (*env)->GetByteArrayElements(env, jdata, NULL);
    if (!mime || !bytes) {
        if (mime) (*env)->ReleaseStringUTFChars(env, jmime, mime);
        if (bytes) (*env)->ReleaseByteArrayElements(env, jdata, bytes, JNI_ABORT);
        return JNI_FALSE;
    }
    jboolean ok = paste_mime_impl(s, mime, (size_t)mime_len, (const uint8_t *)bytes, (size_t)data_len, is_clipboard == JNI_TRUE);
    (*env)->ReleaseStringUTFChars(env, jmime, mime);
    (*env)->ReleaseByteArrayElements(env, jdata, bytes, JNI_ABORT);
    return ok;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeScrollViewport(
    JNIEnv *env, jclass clazz, jlong handle, jint behavior_tag, jint delta_or_row) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return;
    GhosttyTerminalScrollViewport sv = {0};
    sv.tag = (GhosttyTerminalScrollViewportTag)behavior_tag;
    if (sv.tag == GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA) sv.value.delta = (intptr_t)delta_or_row;
    else if (sv.tag == GHOSTTY_TERMINAL_SCROLL_VIEWPORT_ROW) sv.value.row = (size_t)(delta_or_row < 0 ? 0 : delta_or_row);
    pthread_mutex_lock(&s->lock);
    ghostty_terminal_scroll_viewport(s->terminal, sv);
    pthread_mutex_unlock(&s->lock);
    vt_notify_frame_dirty(s);
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSelectionGesture(
    JNIEnv *env, jclass clazz, jlong handle, jint event_type,
    jint col, jint row, jfloat x_px, jfloat y_px, jint screen_h) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    if (s->cols == 0 || s->rows == 0) {
        pthread_mutex_unlock(&s->lock);
        return JNI_FALSE;
    }
    GhosttySelectionGestureEvent ev = NULL;
    switch (event_type) {
        case GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_PRESS:      ev = s->sel_press; break;
        case GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DRAG:       ev = s->sel_drag; break;
        case GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_RELEASE:    ev = s->sel_release; break;
        case GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DEEP_PRESS: ev = s->sel_deep_press; break;
        default: break;
    }
    if (!ev) { pthread_mutex_unlock(&s->lock); return JNI_FALSE; }

    if (event_type != GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DEEP_PRESS) {
        uint16_t cx = (uint16_t)(col < 0 ? 0 : (col >= s->cols ? s->cols - 1 : col));
        uint32_t cy = (uint32_t)(row < 0 ? 0 : (row >= s->rows ? s->rows - 1 : row));
        GhosttyGridRef ref = {0};
        GhosttyPoint pt = { .tag = GHOSTTY_POINT_TAG_VIEWPORT, .value = { .coordinate = { .x = cx, .y = cy } } };
        if (ghostty_terminal_grid_ref(s->terminal, pt, &ref) == GHOSTTY_SUCCESS) {
            ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_REF, &ref);
        }
    }
    if (event_type == GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_PRESS ||
        event_type == GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DRAG) {
        GhosttySurfacePosition pos = { .x = x_px, .y = y_px };
        ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_POSITION, &pos);
    }
    if (event_type == GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DRAG) {
        GhosttySelectionGestureGeometry geom = {
            .columns = s->cols, .cell_width = s->cell_w ? s->cell_w : 10,
            .padding_left = 0, .screen_height = (uint32_t)(screen_h > 0 ? screen_h : 1),
        };
        ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_GEOMETRY, &geom);
    }
    GhosttySelection sel = {0};
    GhosttyResult rc = ghostty_selection_gesture_event(s->sel_gesture, s->terminal, ev, &sel);
    if (rc == GHOSTTY_SUCCESS) ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &sel);
    pthread_mutex_unlock(&s->lock);
    if (rc == GHOSTTY_SUCCESS) { vt_notify_frame_dirty(s); return JNI_TRUE; }
    return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeGetSelectedText(JNIEnv *env, jclass clazz, jlong handle) {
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
    jstring js = vt_new_jstring_utf8_len(env, buf, len);
    ghostty_free(NULL, buf, len);
    return js;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeClearSelection(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return;
    pthread_mutex_lock(&s->lock);
    ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, NULL);
    ghostty_selection_gesture_reset(s->sel_gesture, s->terminal);
    pthread_mutex_unlock(&s->lock);
    vt_notify_frame_dirty(s);
}

static bool resolve_viewport_ref(marks_vt_session_t *s, jint col, jint row, GhosttyGridRef *out_ref) {
    if (s->cols == 0 || s->rows == 0) return false;
    uint16_t cx = (uint16_t)(col < 0 ? 0 : (col >= s->cols ? s->cols - 1 : col));
    uint32_t cy = (uint32_t)(row < 0 ? 0 : (row >= s->rows ? s->rows - 1 : row));
    GhosttyPoint pt = { .tag = GHOSTTY_POINT_TAG_VIEWPORT, .value = { .coordinate = { .x = cx, .y = cy } } };
    return ghostty_terminal_grid_ref(s->terminal, pt, out_ref) == GHOSTTY_SUCCESS;
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSelectWordAt(
    JNIEnv *env, jclass clazz, jlong handle, jint col, jint row) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    GhosttyGridRef ref = {0};
    if (!resolve_viewport_ref(s, col, row, &ref)) { pthread_mutex_unlock(&s->lock); return JNI_FALSE; }
    GhosttyTerminalSelectWordOptions opts = GHOSTTY_INIT_SIZED(GhosttyTerminalSelectWordOptions);
    opts.ref = ref;
    GhosttySelection sel = {0};
    if (ghostty_terminal_select_word(s->terminal, &opts, &sel) != GHOSTTY_SUCCESS) {
        sel = (GhosttySelection){ .start = ref, .end = ref, .rectangle = false };
    }
    GhosttyResult rc = ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &sel);
    pthread_mutex_unlock(&s->lock);
    if (rc == GHOSTTY_SUCCESS) { vt_notify_frame_dirty(s); return JNI_TRUE; }
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSelectRange(
    JNIEnv *env, jclass clazz, jlong handle, jint start_col, jint start_row, jint end_col, jint end_row) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    GhosttyGridRef start_ref = {0}, end_ref = {0};
    if (!resolve_viewport_ref(s, start_col, start_row, &start_ref) ||
        !resolve_viewport_ref(s, end_col, end_row, &end_ref)) {
        pthread_mutex_unlock(&s->lock);
        return JNI_FALSE;
    }
    GhosttySelection sel = { .start = start_ref, .end = end_ref, .rectangle = false };
    GhosttySelection ordered = sel;
    if (ghostty_terminal_selection_ordered(s->terminal, &sel, GHOSTTY_SELECTION_ORDER_FORWARD, &ordered) != GHOSTTY_SUCCESS) {
        ordered = sel;
    }
    GhosttyResult rc = ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &ordered);
    pthread_mutex_unlock(&s->lock);
    if (rc == GHOSTTY_SUCCESS) { vt_notify_frame_dirty(s); return JNI_TRUE; }
    return JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeMoveSelectionHandle(
    JNIEnv *env, jclass clazz, jlong handle, jboolean move_start, jint col, jint row) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return 0;
    pthread_mutex_lock(&s->lock);
    GhosttyGridRef target = {0};
    if (!resolve_viewport_ref(s, col, row, &target)) { pthread_mutex_unlock(&s->lock); return 0; }
    GhosttySelection cur = {0}, ord = {0};
    if (ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_SELECTION, &cur) != GHOSTTY_SUCCESS) {
        cur = (GhosttySelection){ .start = target, .end = target, .rectangle = false };
    }
    if (ghostty_terminal_selection_ordered(s->terminal, &cur, GHOSTTY_SELECTION_ORDER_FORWARD, &ord) != GHOSTTY_SUCCESS) {
        ord = cur;
    }
    GhosttySelection next = { .start = move_start ? target : ord.start, .end = move_start ? ord.end : target, .rectangle = false };
    GhosttySelectionOrder order = GHOSTTY_SELECTION_ORDER_FORWARD;
    ghostty_terminal_selection_order(s->terminal, &next, &order);
    GhosttySelection final_sel = next;
    jint active_handle = move_start ? 1 : 2;
    if (order == GHOSTTY_SELECTION_ORDER_REVERSE || order == GHOSTTY_SELECTION_ORDER_MIRRORED_REVERSE) {
        if (ghostty_terminal_selection_ordered(s->terminal, &next, GHOSTTY_SELECTION_ORDER_FORWARD, &final_sel) != GHOSTTY_SUCCESS) {
            final_sel = (GhosttySelection){ .start = next.end, .end = next.start, .rectangle = false };
        }
        active_handle = move_start ? 2 : 1;
    }
    GhosttyResult rc = ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &final_sel);
    pthread_mutex_unlock(&s->lock);
    if (rc == GHOSTTY_SUCCESS) { vt_notify_frame_dirty(s); return active_handle; }
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSelectAll(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    GhosttySelection sel = {0};
    GhosttyResult rc = ghostty_terminal_select_all(s->terminal, &sel);
    if (rc == GHOSTTY_SUCCESS) rc = ghostty_terminal_set(s->terminal, GHOSTTY_TERMINAL_OPT_SELECTION, &sel);
    pthread_mutex_unlock(&s->lock);
    if (rc == GHOSTTY_SUCCESS) { vt_notify_frame_dirty(s); return JNI_TRUE; }
    return JNI_FALSE;
}
