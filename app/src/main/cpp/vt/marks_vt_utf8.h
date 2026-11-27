#ifndef MARKS_VT_UTF8_H
#define MARKS_VT_UTF8_H

#include <stddef.h>
#include <stdint.h>

// Encodes UTF-16 code units into standard RFC 3629 UTF-8 (merging valid surrogate pairs,
// encoding U+0000 as single 0x00 byte, and replacing lone surrogates with U+FFFD).
// Caller must free() the returned buffer. Returns NULL only on allocation failure / overflow.
uint8_t *vt_utf16_to_utf8(const uint16_t *chars, size_t char_len, size_t *out_len);

// Decodes standard UTF-8 bytes into UTF-16 code units (encoding >U+FFFF as surrogate pairs,
// replacing 0x00 with ASCII space 0x20, and replacing invalid/overlong sequences with U+FFFD).
// Caller must free() the returned buffer. Returns NULL only on allocation failure / overflow.
uint16_t *vt_utf8_to_utf16(const uint8_t *utf8, size_t byte_len, size_t *out_len);

#endif // MARKS_VT_UTF8_H
