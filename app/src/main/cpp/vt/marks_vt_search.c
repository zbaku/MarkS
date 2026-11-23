// Incremental scrollback search JNI (ghostty_search_* + exact-case formatter verification).
#include "marks_vt_internal.h"

#include <stdlib.h>
#include <string.h>

static bool selection_matches_exact_case(marks_vt_session_t *s, const GhosttySelection *sel) {
    if (!s->search_case_sensitive || !s->search_needle || !*s->search_needle) return true;
    GhosttyFormatter fmt = NULL;
    if (ghostty_formatter_terminal_new(NULL, &fmt, s->terminal) != GHOSTTY_SUCCESS) return false;
    GhosttyFormatterFormat emit = GHOSTTY_FORMATTER_FORMAT_PLAIN;
    bool unwrap = true, trim = false;
    ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_EMIT, &emit);
    ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_UNWRAP, &unwrap);
    ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_TRIM, &trim);
    ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_SELECTION, sel);
    uint8_t *buf = NULL;
    size_t len = 0;
    GhosttyResult rc = ghostty_formatter_format_alloc(fmt, NULL, &buf, &len);
    ghostty_formatter_free(fmt);
    if (rc != GHOSTTY_SUCCESS || !buf) return false;
    size_t nlen = strlen(s->search_needle);
    bool exact = (len == nlen && memcmp(buf, s->search_needle, nlen) == 0);
    ghostty_free(NULL, buf, len);
    return exact;
}

static size_t count_filtered_matches(marks_vt_session_t *s) {
    size_t raw_total = 0;
    if (ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_TOTAL_MATCHES, &raw_total) != GHOSTTY_SUCCESS) {
        return 0;
    }
    if (!s->search_case_sensitive || raw_total == 0) return raw_total;
    GhosttySelectionBuffer sb = { .ptr = NULL, .cap = 0, .len = 0 };
    if (ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_MATCHES, &sb) != GHOSTTY_OUT_OF_SPACE || sb.len == 0) {
        return 0;
    }
    sb.ptr = calloc(sb.len, sizeof(GhosttySelection));
    if (!sb.ptr) return 0;
    sb.cap = sb.len;
    size_t matched = 0;
    if (ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_MATCHES, &sb) == GHOSTTY_SUCCESS) {
        for (size_t i = 0; i < sb.len; i++) {
            if (selection_matches_exact_case(s, &sb.ptr[i])) matched++;
        }
    }
    free(sb.ptr);
    return matched;
}

static bool selections_equal(const GhosttySelection *a, const GhosttySelection *b) {
    return a->start.node == b->start.node && a->start.x == b->start.x && a->start.y == b->start.y &&
           a->end.node == b->end.node && a->end.x == b->end.x && a->end.y == b->end.y;
}

JNIEXPORT jboolean JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSearchStart(
    JNIEnv *env, jclass clazz, jlong handle, jstring jquery, jboolean case_sensitive) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return JNI_FALSE;

    const char *q = jquery ? (*env)->GetStringUTFChars(env, jquery, NULL) : NULL;
    jsize qlen = jquery ? (*env)->GetStringUTFLength(env, jquery) : 0;

    pthread_mutex_lock(&s->lock);
    if (!s->search && ghostty_search_new(NULL, &s->search, s->terminal) != GHOSTTY_SUCCESS) {
        pthread_mutex_unlock(&s->lock);
        if (q) (*env)->ReleaseStringUTFChars(env, jquery, q);
        return JNI_FALSE;
    }
    free(s->search_needle);
    s->search_needle = (q && qlen > 0) ? strndup(q, (size_t)qlen) : NULL;
    s->search_case_sensitive = (case_sensitive == JNI_TRUE);

    GhosttySearchScroll scroll_mode = GHOSTTY_SEARCH_SCROLL_IF_NEEDED;
    ghostty_search_set(s->search, GHOSTTY_SEARCH_OPT_SELECT_SCROLL, &scroll_mode);
    GhosttyResult rc;
    if (q && qlen > 0) {
        GhosttyString needle = { .ptr = (const uint8_t *)q, .len = (size_t)qlen };
        rc = ghostty_search_set(s->search, GHOSTTY_SEARCH_OPT_NEEDLE, &needle);
        if (rc == GHOSTTY_SUCCESS) ghostty_search_feed(s->search);
    } else {
        rc = ghostty_search_set(s->search, GHOSTTY_SEARCH_OPT_NEEDLE, NULL);
    }
    pthread_mutex_unlock(&s->lock);
    if (q) (*env)->ReleaseStringUTFChars(env, jquery, q);
    return (rc == GHOSTTY_SUCCESS) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jintArray JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSearchStep(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !s->search) return NULL;

    GhosttySearchStatus status = GHOSTTY_SEARCH_STATUS_COMPLETE;
    size_t total = 0;
    jint sel_idx = -1;

    pthread_mutex_lock(&s->lock);
    for (int step = 0; step < 8; step++) {
        ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_STATUS, &status);
        if (status == GHOSTTY_SEARCH_STATUS_COMPLETE) break;
        if (status == GHOSTTY_SEARCH_STATUS_FEED_REQUIRED) {
            ghostty_search_feed(s->search);
        } else {
            ghostty_search_tick(s->search, &status);
        }
    }
    ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_STATUS, &status);
    total = (status == GHOSTTY_SEARCH_STATUS_COMPLETE) ? count_filtered_matches(s) : 0;
    if (status != GHOSTTY_SEARCH_STATUS_COMPLETE) {
        ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_TOTAL_MATCHES, &total);
    }
    size_t raw_idx = 0;
    if (ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_SELECTED_INDEX, &raw_idx) == GHOSTTY_SUCCESS) {
        sel_idx = (jint)raw_idx;
    }
    pthread_mutex_unlock(&s->lock);

    jint vals[3] = { (jint)status, (jint)total, sel_idx };
    jintArray arr = (*env)->NewIntArray(env, 3);
    if (arr) (*env)->SetIntArrayRegion(env, arr, 0, 3, vals);
    return arr;
}

JNIEXPORT jintArray JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSearchSelect(
    JNIEnv *env, jclass clazz, jlong handle, jboolean next_older) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !s->search) return NULL;

    jint total = 0;
    jint sel_idx = -1;
    pthread_mutex_lock(&s->lock);
    ghostty_search_run(s->search);
    size_t raw_total = 0;
    ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_TOTAL_MATCHES, &raw_total);
    bool found = false;
    for (size_t tries = 0; tries < raw_total; tries++) {
        GhosttyResult rc = next_older ? ghostty_search_select_next(s->search)
                                      : ghostty_search_select_prev(s->search);
        if (rc != GHOSTTY_SUCCESS) break;
        GhosttySelection m = {0};
        if (ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_SELECTED_MATCH, &m) == GHOSTTY_SUCCESS &&
            selection_matches_exact_case(s, &m)) {
            found = true;
            break;
        }
    }
    total = (jint)count_filtered_matches(s);
    if (found) {
        size_t idx = 0;
        if (ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_SELECTED_INDEX, &idx) == GHOSTTY_SUCCESS) {
            sel_idx = (jint)idx;
        }
    }
    pthread_mutex_unlock(&s->lock);
    if (found) vt_notify_frame_dirty(s);

    jint vals[2] = { total, sel_idx };
    jintArray arr = (*env)->NewIntArray(env, 2);
    if (arr) (*env)->SetIntArrayRegion(env, arr, 0, 2, vals);
    return arr;
}

JNIEXPORT jintArray JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSearchGetViewportMatches(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s || !s->search) return NULL;

    jint *flat = NULL;
    size_t out_ints = 0;
    pthread_mutex_lock(&s->lock);
    GhosttySelectionBuffer sb = { .ptr = NULL, .cap = 0, .len = 0 };
    GhosttyResult rc = ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_VIEWPORT_MATCHES, &sb);
    if (rc == GHOSTTY_OUT_OF_SPACE && sb.len > 0) {
        sb.ptr = calloc(sb.len, sizeof(GhosttySelection));
        sb.cap = sb.len;
        if (sb.ptr && ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_VIEWPORT_MATCHES, &sb) == GHOSTTY_SUCCESS) {
            GhosttySelection cur = {0};
            bool has_cur = (ghostty_search_get(s->search, GHOSTTY_SEARCH_DATA_SELECTED_MATCH, &cur) == GHOSTTY_SUCCESS);
            flat = calloc(sb.len * 5u, sizeof(jint));
            if (flat) {
                for (size_t i = 0; i < sb.len; i++) {
                    if (!selection_matches_exact_case(s, &sb.ptr[i])) continue;
                    GhosttyPointCoordinate p0 = {0}, p1 = {0};
                    if (ghostty_terminal_point_from_grid_ref(s->terminal, &sb.ptr[i].start, GHOSTTY_POINT_TAG_VIEWPORT, &p0) != GHOSTTY_SUCCESS ||
                        ghostty_terminal_point_from_grid_ref(s->terminal, &sb.ptr[i].end, GHOSTTY_POINT_TAG_VIEWPORT, &p1) != GHOSTTY_SUCCESS) {
                        continue;
                    }
                    if (p0.y >= s->rows && p1.y >= s->rows) continue;
                    flat[out_ints++] = (jint)p0.x;
                    flat[out_ints++] = (jint)p0.y;
                    flat[out_ints++] = (jint)p1.x;
                    flat[out_ints++] = (jint)p1.y;
                    flat[out_ints++] = (has_cur && selections_equal(&cur, &sb.ptr[i])) ? 1 : 0;
                }
            }
        }
        free(sb.ptr);
    }
    pthread_mutex_unlock(&s->lock);

    jintArray arr = (*env)->NewIntArray(env, (jsize)out_ints);
    if (arr && out_ints > 0) (*env)->SetIntArrayRegion(env, arr, 0, (jsize)out_ints, flat);
    free(flat);
    return arr;
}

JNIEXPORT void JNICALL
Java_com_marks_terminal_vt_GhosttyNative_nativeSearchClear(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    marks_vt_session_t *s = (marks_vt_session_t *)(intptr_t)handle;
    if (!s) return;
    pthread_mutex_lock(&s->lock);
    free(s->search_needle);
    s->search_needle = NULL;
    s->search_case_sensitive = false;
    if (s->search) ghostty_search_set(s->search, GHOSTTY_SEARCH_OPT_NEEDLE, NULL);
    pthread_mutex_unlock(&s->lock);
    vt_notify_frame_dirty(s);
}
