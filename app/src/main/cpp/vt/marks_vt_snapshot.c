// Render snapshot packing, binary VT history snapshot encode/restore, compression & memory stats.
#include "marks_vt_internal.h"

#include <limits.h>
#include <stdlib.h>
#include <string.h>

static inline uint32_t rgb_to_argb(GhosttyColorRgb c) {
    return 0xFF000000u | ((uint32_t)c.r << 16) | ((uint32_t)c.g << 8) | (uint32_t)c.b;
}

static uint32_t resolve_style_color_argb(GhosttyStyleColor sc,
                                         const GhosttyRenderStateColors *colors,
                                         uint32_t fallback_argb) {
    switch (sc.tag) {
        case GHOSTTY_STYLE_COLOR_RGB:     return rgb_to_argb(sc.value.rgb);
        case GHOSTTY_STYLE_COLOR_PALETTE: return rgb_to_argb(colors->palette[sc.value.palette]);
        default:                          return fallback_argb;
    }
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

    int32_t new_cx = cursor.viewport_has_value ? (int32_t)cursor.viewport_x : -1;
    int32_t new_cy = cursor.viewport_has_value ? (int32_t)cursor.viewport_y : -1;
    int32_t new_cflags = (int32_t)cursor_flags;
    int32_t new_ccolor = colors.cursor_has_value ? (int32_t)rgb_to_argb(colors.cursor) : 0;
    int32_t new_sb_total = (int32_t)(sb.total > INT32_MAX ? INT32_MAX : sb.total);
    int32_t new_sb_offset = (int32_t)(sb.offset > INT32_MAX ? INT32_MAX : sb.offset);
    int32_t new_sb_len = (int32_t)(sb.len > INT32_MAX ? INT32_MAX : sb.len);

    size_t grid_bytes = (size_t)rows * (4u + (size_t)cols * 20u);
    size_t header_bytes = SNAPSHOT_HEADER_INTS * 4u;
    size_t utf8_start = header_bytes + grid_bytes;
    int32_t *hdr = (int32_t *)out;

    bool dims_match = s->has_packed_snapshot &&
        hdr[0] == (int32_t)cols &&
        hdr[1] == (int32_t)rows &&
        hdr[12] >= (int32_t)header_bytes &&
        hdr[13] >= 0 &&
        (size_t)hdr[12] + (size_t)hdr[13] <= (size_t)cap;
    bool sel_changed = !s->has_packed_snapshot ||
        ((hdr[7] & (1 << 14)) != (new_cflags & (1 << 14)));

    if (dirty == GHOSTTY_RENDER_STATE_DIRTY_FALSE && !force_full) {
        bool header_changed = !dims_match || sel_changed ||
            hdr[3] != (int32_t)default_bg ||
            hdr[4] != (int32_t)default_fg ||
            hdr[5] != new_cx ||
            hdr[6] != new_cy ||
            hdr[7] != new_cflags ||
            hdr[8] != new_ccolor ||
            hdr[9] != new_sb_total ||
            hdr[10] != new_sb_offset ||
            hdr[11] != new_sb_len;
        if (!header_changed) return 0;
        if (dims_match && !sel_changed) {
            hdr[2] = (int32_t)GHOSTTY_RENDER_STATE_DIRTY_PARTIAL;
            hdr[3] = (int32_t)default_bg;
            hdr[4] = (int32_t)default_fg;
            hdr[5] = new_cx;
            hdr[6] = new_cy;
            hdr[7] = new_cflags;
            hdr[8] = new_ccolor;
            hdr[9] = new_sb_total;
            hdr[10] = new_sb_offset;
            hdr[11] = new_sb_len;
            return (jint)(hdr[12] + hdr[13]);
        }
    }

    if ((size_t)cap < utf8_start + 4096u) return -(jint)(utf8_start + 65536u);

    size_t utf8_cap = (size_t)cap - utf8_start;
    bool partial_pack = !force_full &&
        dirty == GHOSTTY_RENDER_STATE_DIRTY_PARTIAL &&
        dims_match &&
        !sel_changed &&
        hdr[3] == (int32_t)default_bg &&
        hdr[4] == (int32_t)default_fg &&
        hdr[12] == (int32_t)utf8_start &&
        (size_t)hdr[13] <= (utf8_cap / 2u);
    size_t utf8_pos = partial_pack ? (size_t)hdr[13] : 0;

    hdr[0] = (int32_t)cols;
    hdr[1] = (int32_t)rows;
    hdr[2] = (int32_t)(force_full && dirty == GHOSTTY_RENDER_STATE_DIRTY_FALSE ? GHOSTTY_RENDER_STATE_DIRTY_FULL : dirty);
    hdr[3] = (int32_t)default_bg;
    hdr[4] = (int32_t)default_fg;
    hdr[5] = new_cx;
    hdr[6] = new_cy;
    hdr[7] = new_cflags;
    hdr[8] = new_ccolor;
    hdr[9] = new_sb_total;
    hdr[10] = new_sb_offset;
    hdr[11] = new_sb_len;
    hdr[12] = (int32_t)utf8_start;
    hdr[14] = 0;
    hdr[15] = 0;

    ghostty_render_state_get(s->render_state, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &s->row_iter);
    uint16_t y = 0;
    while (y < rows && ghostty_render_state_row_iterator_next(s->row_iter)) {
        bool row_dirty = false, row_wrap = false, row_wrap_cont = false;
        ghostty_render_state_row_get(s->row_iter, GHOSTTY_RENDER_STATE_ROW_DATA_DIRTY, &row_dirty);
        if (partial_pack && !row_dirty) {
            uint8_t *row_ptr = out + header_bytes + (size_t)y * (4u + (size_t)cols * 20u);
            int32_t old_meta = 0;
            memcpy(&old_meta, row_ptr, 4);
            old_meta &= ~1;
            memcpy(row_ptr, &old_meta, 4);
            y++;
            continue;
        }
        GhosttyRow raw_row = 0;
        if (ghostty_render_state_row_get(s->row_iter, GHOSTTY_RENDER_STATE_ROW_DATA_RAW, &raw_row) == GHOSTTY_SUCCESS) {
            ghostty_row_get(raw_row, GHOSTTY_ROW_DATA_WRAP, &row_wrap);
            ghostty_row_get(raw_row, GHOSTTY_ROW_DATA_WRAP_CONTINUATION, &row_wrap_cont);
        }
        uint8_t *row_ptr = out + header_bytes + (size_t)y * (4u + (size_t)cols * 20u);
        int32_t row_meta = (row_dirty ? 1 : 0) | (((int32_t)(y & 0x7FFF)) << 1)
            | (row_wrap ? (1 << 16) : 0) | (row_wrap_cont ? (1 << 17) : 0);
        memcpy(row_ptr, &row_meta, 4);
        int32_t *cell_out = (int32_t *)(row_ptr + 4);

        ghostty_render_state_row_get(s->row_iter, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &s->row_cells);
        uint16_t x = 0;
        while (x < cols && ghostty_render_state_row_cells_next(s->row_cells)) {
            uint32_t glen = 0;
            ghostty_render_state_row_cells_get(s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN, &glen);

            int32_t cp_or_pool = 0;
            if (glen == 1) {
                uint32_t cp = 0;
                GhosttyCodepointBuffer gbuf = { .ptr = &cp, .cap = 1 };
                if (ghostty_render_state_row_cells_get(s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF, &gbuf) == GHOSTTY_SUCCESS && gbuf.len >= 1) {
                    cp_or_pool = (int32_t)cp;
                }
            } else if (glen > 1) {
                char u8tmp[256];
                GhosttyBuffer u8buf = { .ptr = (uint8_t *)u8tmp, .cap = sizeof(u8tmp) };
                if (ghostty_render_state_row_cells_get(s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_UTF8, &u8buf) == GHOSTTY_SUCCESS &&
                    u8buf.len > 0 && u8buf.len <= 0xFFFFu) {
                    size_t need = 2u + u8buf.len;
                    if (utf8_pos + need > utf8_cap) {
                        s->has_packed_snapshot = false;
                        return -(jint)(utf8_start + utf8_pos + need + 65536u);
                    }
                    uint16_t blen = (uint16_t)u8buf.len;
                    memcpy(out + utf8_start + utf8_pos, &blen, 2);
                    memcpy(out + utf8_start + utf8_pos + 2, u8tmp, blen);
                    cp_or_pool = -(int32_t)(utf8_pos + 1);
                    utf8_pos += need;
                }
            }

            GhosttyStyle style = {0};
            bool has_styling = false, selected = false;
            ghostty_render_state_row_cells_get(s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_HAS_STYLING, &has_styling);
            if (has_styling) ghostty_render_state_row_cells_get(s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE, &style);
            ghostty_render_state_row_cells_get(s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_SELECTED, &selected);

            GhosttyColorRgb bg_rgb, fg_rgb;
            uint32_t bg_argb = default_bg, fg_argb = default_fg;
            if (ghostty_render_state_row_cells_get(s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &bg_rgb) == GHOSTTY_SUCCESS) bg_argb = rgb_to_argb(bg_rgb);
            if (ghostty_render_state_row_cells_get(s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR, &fg_rgb) == GHOSTTY_SUCCESS) fg_argb = rgb_to_argb(fg_rgb);
            if (has_styling &&
                (style.flags & GHOSTTY_STYLE_FLAG_BOLD) != 0 &&
                style.fg_color.tag == GHOSTTY_STYLE_COLOR_PALETTE &&
                style.fg_color.value.palette < 8u) {
                fg_argb = rgb_to_argb(colors.palette[style.fg_color.value.palette + 8u]);
            }

            GhosttyCell raw_cell = 0;
            GhosttyCellWide wide = GHOSTTY_CELL_WIDE_NARROW;
            if (ghostty_render_state_row_cells_get(s->row_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw_cell) == GHOSTTY_SUCCESS) {
                ghostty_cell_get(raw_cell, GHOSTTY_CELL_DATA_WIDE, &wide);
            }

            uint32_t flags = (uint32_t)(style.flags & 0xFFu);
            if (selected) flags |= SNAP_FLAG_SELECTED;
            flags |= (((uint32_t)wide & 0x3u) << SNAP_FLAG_WIDE_SHIFT);
            uint32_t ul_style = (uint32_t)GHOSTTY_STYLE_UNDERLINE(style);
            flags |= ((ul_style & 0x7u) << SNAP_FLAG_UL_SHIFT);
            uint32_t ul_argb = (ul_style != 0 && style.underline_color.tag != GHOSTTY_STYLE_COLOR_NONE)
                ? resolve_style_color_argb(style.underline_color, &colors, fg_argb) : 0;

            cell_out[0] = cp_or_pool; cell_out[1] = (int32_t)fg_argb; cell_out[2] = (int32_t)bg_argb;
            cell_out[3] = (int32_t)flags; cell_out[4] = (int32_t)ul_argb;
            cell_out += 5;
            x++;
        }
        while (x < cols) {
            cell_out[0] = 0; cell_out[1] = (int32_t)default_fg; cell_out[2] = (int32_t)default_bg;
            cell_out[3] = 0; cell_out[4] = 0;
            cell_out += 5;
            x++;
        }
        y++;
    }

    hdr[13] = (int32_t)utf8_pos;
    s->has_packed_snapshot = true;
    if (dirty != GHOSTTY_RENDER_STATE_DIRTY_FALSE) ghostty_render_state_clean(s->render_state);
    return (jint)(utf8_start + utf8_pos);
}

JNIEXPORT jbyteArray JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeEncodeSnapshot(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return NULL;
    uint8_t *buf = NULL;
    size_t len = 0;
    pthread_mutex_lock(&s->lock);
    GhosttyResult rc = ghostty_snapshot_encode_alloc(s->terminal, NULL, &buf, &len);
    pthread_mutex_unlock(&s->lock);
    if (rc != GHOSTTY_SUCCESS || !buf || len == 0) {
        if (buf) ghostty_free(NULL, buf, len);
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize)len);
    if (out) (*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (const jbyte *)buf);
    ghostty_free(NULL, buf, len);
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeRestoreSnapshot(JNIEnv *env, jclass clazz, jlong handle, jbyteArray data) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !data) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0) return JNI_FALSE;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return JNI_FALSE;

    GhosttySnapshotDecoder dec = NULL;
    GhosttyTerminal restored = NULL;
    GhosttyResult rc = ghostty_snapshot_decoder_new_buf(NULL, &dec, (const uint8_t *)bytes, (size_t)len);
    if (rc == GHOSTTY_SUCCESS) {
        bool compress_hist = true;
        ghostty_snapshot_decoder_set(dec, GHOSTTY_SNAPSHOT_DECODER_OPT_COMPRESS_HISTORY, &compress_hist);
        rc = ghostty_snapshot_decoder_decode(dec, &restored);
        ghostty_snapshot_decoder_free(dec);
    }
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    if (rc != GHOSTTY_SUCCESS || !restored) return JNI_FALSE;

    pthread_mutex_lock(&s->lock);
    ghostty_selection_gesture_reset(s->sel_gesture, s->terminal);
    ghostty_terminal_free(s->terminal);
    s->terminal = restored;
    uint16_t rcols = 0, rrows = 0;
    if (ghostty_terminal_get(restored, GHOSTTY_TERMINAL_DATA_COLS, &rcols) == GHOSTTY_SUCCESS && rcols > 0) {
        s->cols = rcols;
    }
    if (ghostty_terminal_get(restored, GHOSTTY_TERMINAL_DATA_ROWS, &rrows) == GHOSTTY_SUCCESS && rrows > 0) {
        s->rows = rrows;
    }
    s->has_packed_snapshot = false;
    vt_configure_terminal(s);
    pthread_mutex_unlock(&s->lock);
    vt_notify_frame_dirty(s);
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeCompressScrollback(JNIEnv *env, jclass clazz, jlong handle, jboolean full) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return GHOSTTY_TERMINAL_COMPRESSION_RESULT_UNSUPPORTED;
    GhosttyTerminalCompressionResult res = GHOSTTY_TERMINAL_COMPRESSION_RESULT_UNSUPPORTED;
    pthread_mutex_lock(&s->lock);
    ghostty_terminal_compress(s->terminal,
        full ? GHOSTTY_TERMINAL_COMPRESSION_MODE_FULL : GHOSTTY_TERMINAL_COMPRESSION_MODE_INCREMENTAL,
        &res);
    pthread_mutex_unlock(&s->lock);
    return (jint)res;
}

JNIEXPORT jlongArray JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeGetMemoryUsage(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return NULL;
    GhosttyTerminalMemoryUsage mu = GHOSTTY_INIT_SIZED(GhosttyTerminalMemoryUsage);
    pthread_mutex_lock(&s->lock);
    GhosttyResult rc = ghostty_terminal_get(s->terminal, GHOSTTY_TERMINAL_DATA_MEMORY_USAGE, &mu);
    pthread_mutex_unlock(&s->lock);
    if (rc != GHOSTTY_SUCCESS) return NULL;
    jlong vals[6] = {
        mu.compression_supported ? 1L : 0L,
        (jlong)mu.primary_pages,
        (jlong)mu.primary_resident_bytes,
        (jlong)mu.primary_compressed_bytes,
        (jlong)mu.alternate_resident_bytes,
        (jlong)(mu.primary_image_bytes + mu.alternate_image_bytes),
    };
    jlongArray arr = (*env)->NewLongArray(env, 6);
    if (arr) (*env)->SetLongArrayRegion(env, arr, 0, 6, vals);
    return arr;
}
