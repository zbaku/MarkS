#include "marks_vt_utf8.h"

#include <limits.h>
#include <stdbool.h>
#include <stdlib.h>

static size_t append_utf8_cp(uint8_t *out, size_t pos, uint32_t cp) {
    if (cp <= 0x7Fu) {
        out[pos++] = (uint8_t)cp;
    } else if (cp <= 0x7FFu) {
        out[pos++] = (uint8_t)(0xC0u | (cp >> 6));
        out[pos++] = (uint8_t)(0x80u | (cp & 0x3Fu));
    } else if (cp <= 0xFFFFu) {
        out[pos++] = (uint8_t)(0xE0u | (cp >> 12));
        out[pos++] = (uint8_t)(0x80u | ((cp >> 6) & 0x3Fu));
        out[pos++] = (uint8_t)(0x80u | (cp & 0x3Fu));
    } else {
        out[pos++] = (uint8_t)(0xF0u | (cp >> 18));
        out[pos++] = (uint8_t)(0x80u | ((cp >> 12) & 0x3Fu));
        out[pos++] = (uint8_t)(0x80u | ((cp >> 6) & 0x3Fu));
        out[pos++] = (uint8_t)(0x80u | (cp & 0x3Fu));
    }
    return pos;
}

uint8_t *vt_utf16_to_utf8(const uint16_t *chars, size_t char_len, size_t *out_len) {
    if (out_len) *out_len = 0;
    if (!chars || char_len == 0) {
        uint8_t *empty = malloc(1u);
        if (empty) empty[0] = '\0';
        return empty;
    }
    if (char_len > (SIZE_MAX - 1u) / 3u) return NULL;
    uint8_t *out = malloc(char_len * 3u + 1u);
    if (!out) return NULL;

    size_t pos = 0;
    size_t i = 0;
    while (i < char_len) {
        uint16_t c = chars[i++];
        uint32_t cp;
        if (c >= 0xD800u && c <= 0xDBFFu) {
            if (i < char_len && chars[i] >= 0xDC00u && chars[i] <= 0xDFFFu) {
                uint16_t c2 = chars[i++];
                cp = 0x10000u + ((((uint32_t)c - 0xD800u) << 10) | ((uint32_t)c2 - 0xDC00u));
            } else {
                cp = 0xFFFDu;
            }
        } else if (c >= 0xDC00u && c <= 0xDFFFu) {
            cp = 0xFFFDu;
        } else {
            cp = (uint32_t)c;
        }
        pos = append_utf8_cp(out, pos, cp);
    }
    out[pos] = '\0';
    if (out_len) *out_len = pos;
    return out;
}

uint16_t *vt_utf8_to_utf16(const uint8_t *utf8, size_t byte_len, size_t *out_len) {
    if (out_len) *out_len = 0;
    if (!utf8 || byte_len == 0) {
        uint16_t *empty = malloc(sizeof(uint16_t));
        if (empty) empty[0] = 0;
        return empty;
    }
    if (byte_len > (SIZE_MAX / sizeof(uint16_t)) - 1u) return NULL;
    uint16_t *out = malloc((byte_len + 1u) * sizeof(uint16_t));
    if (!out) return NULL;

    size_t pos = 0;
    size_t i = 0;
    while (i < byte_len) {
        uint8_t b0 = utf8[i];
        uint32_t cp = 0xFFFDu;
        if (b0 < 0x80u) {
            cp = (b0 == 0u) ? 0x20u : (uint32_t)b0;
            i += 1u;
        } else if ((b0 & 0xE0u) == 0xC0u) {
            if (i + 1u < byte_len && b0 >= 0xC2u && (utf8[i + 1u] & 0xC0u) == 0x80u) {
                cp = ((uint32_t)(b0 & 0x1Fu) << 6) | (uint32_t)(utf8[i + 1u] & 0x3Fu);
                i += 2u;
            } else {
                i += 1u;
            }
        } else if ((b0 & 0xF0u) == 0xE0u) {
            if (i + 2u < byte_len &&
                (utf8[i + 1u] & 0xC0u) == 0x80u &&
                (utf8[i + 2u] & 0xC0u) == 0x80u) {
                uint32_t cand = ((uint32_t)(b0 & 0x0Fu) << 12) |
                                ((uint32_t)(utf8[i + 1u] & 0x3Fu) << 6) |
                                (uint32_t)(utf8[i + 2u] & 0x3Fu);
                if (cand >= 0x800u && !(cand >= 0xD800u && cand <= 0xDFFFu)) {
                    cp = cand;
                    i += 3u;
                } else {
                    i += 1u;
                }
            } else {
                i += 1u;
            }
        } else if ((b0 & 0xF8u) == 0xF0u) {
            if (i + 3u < byte_len &&
                (utf8[i + 1u] & 0xC0u) == 0x80u &&
                (utf8[i + 2u] & 0xC0u) == 0x80u &&
                (utf8[i + 3u] & 0xC0u) == 0x80u) {
                uint32_t cand = ((uint32_t)(b0 & 0x07u) << 18) |
                                ((uint32_t)(utf8[i + 1u] & 0x3Fu) << 12) |
                                ((uint32_t)(utf8[i + 2u] & 0x3Fu) << 6) |
                                (uint32_t)(utf8[i + 3u] & 0x3Fu);
                if (cand >= 0x10000u && cand <= 0x10FFFFu) {
                    cp = cand;
                    i += 4u;
                } else {
                    i += 1u;
                }
            } else {
                i += 1u;
            }
        } else {
            i += 1u;
        }

        if (cp <= 0xFFFFu) {
            out[pos++] = (uint16_t)cp;
        } else {
            uint32_t v = cp - 0x10000u;
            out[pos++] = (uint16_t)(0xD800u + (v >> 10));
            out[pos++] = (uint16_t)(0xDC00u + (v & 0x3FFu));
        }
    }
    out[pos] = 0;
    if (out_len) *out_len = pos;
    return out;
}
