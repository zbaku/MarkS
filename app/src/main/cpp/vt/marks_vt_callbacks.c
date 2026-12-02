// libghostty-vt effect & query callbacks (MIME clipboard, title, pwd, OSC 9/777/7501, DA/DSR).
#include "marks_vt_internal.h"

#include <stdlib.h>
#include <string.h>

static void on_write_pty(GhosttyTerminal terminal, void *userdata,
                         const uint8_t *data, size_t len) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !data || len == 0) return;
    bool had_sock = false;
    int wrc = 0;
    pthread_mutex_lock(&s->write_lock);
    if (s->sock_fd >= 0) {
        had_sock = true;
        wrc = vt_write_session(s, data, len);
    }
    pthread_mutex_unlock(&s->write_lock);
    if (had_sock && wrc < 0) {
        vt_mark_socket_closed_and_notify(s, NULL);
    }
}

static void on_render_hold(GhosttyTerminal terminal, void *userdata, bool held) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s) return;
    if (held) {
        atomic_store_explicit(&s->hold_start_ns, vt_monotonic_ns(), memory_order_release);
        atomic_store_explicit(&s->render_hold, true, memory_order_release);
    } else {
        atomic_store_explicit(&s->render_hold, false, memory_order_release);
        atomic_store_explicit(&s->frame_dirty_notified, false, memory_order_release);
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
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!out_scheme) return false;
    if (s && s->has_theme) {
        int luma = 299 * (int)s->theme_bg.r + 587 * (int)s->theme_bg.g + 114 * (int)s->theme_bg.b;
        *out_scheme = (luma > 127500) ? GHOSTTY_COLOR_SCHEME_LIGHT : GHOSTTY_COLOR_SCHEME_DARK;
    } else {
        *out_scheme = GHOSTTY_COLOR_SCHEME_DARK;
    }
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
    out_attrs->secondary.firmware_version = 200;
    return true;
}

static GhosttyString on_xtversion(GhosttyTerminal terminal, void *userdata) {
    (void)terminal; (void)userdata;
    static const char ver[] = "MarkS 2.0.0";
    return (GhosttyString){ .ptr = (const uint8_t *)ver, .len = sizeof(ver) - 1 };
}

static void on_title_changed(GhosttyTerminal terminal, void *userdata) {
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !s->listener_ref || !s->mid_onTitleChanged) return;
    GhosttyString str = {0};
    if (ghostty_terminal_get(terminal, GHOSTTY_TERMINAL_DATA_TITLE, &str) != GHOSTTY_SUCCESS) return;
    bool attached = false;
    JNIEnv *env = vt_get_jni_env(s, &attached);
    if (env) {
        jstring js = vt_new_jstring_utf8_len(env, str.ptr, str.len);
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onTitleChanged, js);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, js);
    }
    vt_release_jni_env(s, attached);
}

static void on_pwd_changed(GhosttyTerminal terminal, void *userdata) {
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !s->listener_ref || !s->mid_onPwdChanged) return;
    GhosttyString str = {0};
    if (ghostty_terminal_get(terminal, GHOSTTY_TERMINAL_DATA_PWD, &str) != GHOSTTY_SUCCESS) return;
    bool attached = false;
    JNIEnv *env = vt_get_jni_env(s, &attached);
    if (env) {
        jstring js = vt_new_jstring_utf8_len(env, str.ptr, str.len);
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onPwdChanged, js);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, js);
    }
    vt_release_jni_env(s, attached);
}

static void on_bell(GhosttyTerminal terminal, void *userdata) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !s->listener_ref || !s->mid_onBell) return;
    bool attached = false;
    JNIEnv *env = vt_get_jni_env(s, &attached);
    if (env) {
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onBell);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    vt_release_jni_env(s, attached);
}

static void on_desktop_notification(GhosttyTerminal terminal, void *userdata,
                                    const GhosttyTerminalDesktopNotification *notif) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !notif || !s->listener_ref || !s->mid_onNotification) return;
    bool attached = false;
    JNIEnv *env = vt_get_jni_env(s, &attached);
    if (env) {
        jstring jt = vt_new_jstring_utf8_len(env, notif->title.ptr, notif->title.len);
        jstring jb = vt_new_jstring_utf8_len(env, notif->body.ptr, notif->body.len);
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onNotification, jt, jb);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, jt);
        (*env)->DeleteLocalRef(env, jb);
    }
    vt_release_jni_env(s, attached);
}

static void on_program_status(GhosttyTerminal terminal, void *userdata,
                              const GhosttyTerminalProgramStatus *report) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!s || !report || !s->listener_ref || !s->mid_onProgramStatus) return;
    bool attached = false;
    JNIEnv *env = vt_get_jni_env(s, &attached);
    if (env) {
        jstring jid = vt_new_jstring_utf8_len(env, report->id.ptr, report->id.len);
        jstring japp = vt_new_jstring_utf8_len(env, report->app.ptr, report->app.len);
        jstring jt = vt_new_jstring_utf8_len(env, report->title.ptr, report->title.len);
        jstring jm = vt_new_jstring_utf8_len(env, report->message.ptr, report->message.len);
        (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onProgramStatus,
                               (jint)report->state, (jint)report->kind, (jint)report->progress,
                               jid, japp, jt, jm);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, jid); (*env)->DeleteLocalRef(env, japp);
        (*env)->DeleteLocalRef(env, jt);  (*env)->DeleteLocalRef(env, jm);
    }
    vt_release_jni_env(s, attached);
}

static void on_clipboard_write(GhosttyTerminal terminal, void *userdata,
                               const GhosttyClipboardWrite *req) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!req) return;
    GhosttyClipboardWriteReply reply = GHOSTTY_INIT_SIZED(GhosttyClipboardWriteReply);
    reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_SUCCESS;

    if (s && s->listener_ref) {
        bool attached = false;
        JNIEnv *env = vt_get_jni_env(s, &attached);
        if (env) {
            for (size_t i = 0; i < req->contents_len; i++) {
                const GhosttyClipboardContent *c = &req->contents[i];
                if (s->mid_onClipboardWriteMime) {
                    jstring jmime = vt_new_jstring_utf8_len(env, c->mime.ptr, c->mime.len);
                    jbyteArray jbytes = (*env)->NewByteArray(env, (jsize)c->data.len);
                    if (jbytes && c->data.len > 0) {
                        (*env)->SetByteArrayRegion(env, jbytes, 0, (jsize)c->data.len, (const jbyte *)c->data.ptr);
                    }
                    (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onClipboardWriteMime, jmime, jbytes);
                    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                    if (jbytes) (*env)->DeleteLocalRef(env, jbytes);
                    (*env)->DeleteLocalRef(env, jmime);
                    break;
                }
                if (s->mid_onClipboardWrite && c->mime.len >= 10 &&
                    memcmp(c->mime.ptr, "text/plain", 10) == 0) {
                    jstring jt = vt_new_jstring_utf8_len(env, c->data.ptr, c->data.len);
                    (*env)->CallVoidMethod(env, s->listener_ref, s->mid_onClipboardWrite, jt);
                    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                    (*env)->DeleteLocalRef(env, jt);
                    break;
                }
            }
        }
        vt_release_jni_env(s, attached);
    }
    req->reply(req, &reply);
}

static void on_clipboard_read(GhosttyTerminal terminal, void *userdata,
                              const GhosttyClipboardRead *req) {
    (void)terminal;
    marks_vt_session_t *s = (marks_vt_session_t *)userdata;
    if (!req) return;
    GhosttyClipboardReadReply reply = GHOSTTY_INIT_SIZED(GhosttyClipboardReadReply);

    if (!s || !s->listener_ref || (!s->mid_onClipboardRead && !s->mid_onClipboardReadMime)) {
        reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_UNSUPPORTED;
        req->reply(req, &reply);
        return;
    }

    bool attached = false;
    JNIEnv *env = vt_get_jni_env(s, &attached);
    if (!env) {
        reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_IO_ERROR;
        req->reply(req, &reply);
        return;
    }

    // Prefer MIME-aware callback returning [u16 mimeLen BE][mime UTF-8][payload bytes]
    if (s->mid_onClipboardReadMime) {
        jclass str_cls = (*env)->FindClass(env, "java/lang/String");
        jobjectArray jm = str_cls ? (*env)->NewObjectArray(env, (jsize)req->mimes_len, str_cls, NULL) : NULL;
        if (jm) {
            for (size_t i = 0; i < req->mimes_len; i++) {
                jstring js = vt_new_jstring_utf8_len(env, req->mimes[i].ptr, req->mimes[i].len);
                (*env)->SetObjectArrayElement(env, jm, (jsize)i, js);
                (*env)->DeleteLocalRef(env, js);
            }
            jbyteArray packed = (jbyteArray)(*env)->CallObjectMethod(env, s->listener_ref, s->mid_onClipboardReadMime, jm);
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); packed = NULL; }
            (*env)->DeleteLocalRef(env, jm);
            if (packed) {
                jsize plen = (*env)->GetArrayLength(env, packed);
                jbyte *pb = (*env)->GetByteArrayElements(env, packed, NULL);
                if (pb && plen >= 2) {
                    size_t mlen = ((size_t)(uint8_t)pb[0] << 8) | (size_t)(uint8_t)pb[1];
                    if (2u + mlen <= (size_t)plen) {
                        GhosttyClipboardContent content = {
                            .mime = { .ptr = (const uint8_t *)(pb + 2), .len = mlen },
                            .data = { .ptr = (const uint8_t *)(pb + 2 + mlen), .len = (size_t)plen - 2u - mlen },
                        };
                        reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_SUCCESS;
                        reply.contents = &content;
                        reply.contents_len = 1;
                        req->reply(req, &reply);
                        (*env)->ReleaseByteArrayElements(env, packed, pb, JNI_ABORT);
                        (*env)->DeleteLocalRef(env, packed);
                        if (str_cls) (*env)->DeleteLocalRef(env, str_cls);
                        vt_release_jni_env(s, attached);
                        return;
                    }
                }
                if (pb) (*env)->ReleaseByteArrayElements(env, packed, pb, JNI_ABORT);
                (*env)->DeleteLocalRef(env, packed);
            }
        }
        if (str_cls) (*env)->DeleteLocalRef(env, str_cls);
    }

    jstring jtext = s->mid_onClipboardRead
        ? (jstring)(*env)->CallObjectMethod(env, s->listener_ref, s->mid_onClipboardRead)
        : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); jtext = NULL; }
    if (!jtext) {
        reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_DENIED;
        req->reply(req, &reply);
        vt_release_jni_env(s, attached);
        return;
    }

    size_t utf_len = 0;
    uint8_t *utf = vt_jstring_to_utf8(env, jtext, &utf_len);
    static const char mime_str[] = "text/plain";
    GhosttyClipboardContent content = {
        .mime = { .ptr = (const uint8_t *)mime_str, .len = sizeof(mime_str) - 1 },
        .data = { .ptr = utf ? utf : (const uint8_t *)"", .len = utf ? utf_len : 0 },
    };
    reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_SUCCESS;
    reply.contents = &content;
    reply.contents_len = 1;
    req->reply(req, &reply);
    free(utf);
    (*env)->DeleteLocalRef(env, jtext);
    vt_release_jni_env(s, attached);
}

void vt_register_callbacks(marks_vt_session_t *s) {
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
}
