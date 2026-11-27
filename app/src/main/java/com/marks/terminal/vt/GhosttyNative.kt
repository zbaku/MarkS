package com.marks.terminal.vt

import java.nio.ByteBuffer

/**
 * Callback interface invoked from libmarks_vt.so (including C reader thread).
 */
interface GhosttyListener {
    fun onFrameDirty()
    fun onTitleChanged(title: String)
    fun onPwdChanged(pwd: String)
    fun onClipboardWrite(text: String)
    fun onClipboardRead(): String?
    fun onClipboardWriteMime(mime: String, data: ByteArray) {
        if (mime.startsWith("text/plain")) {
            onClipboardWrite(String(data, Charsets.UTF_8))
        }
    }
    fun onClipboardReadMime(requestedMimes: Array<String>): ByteArray? = null
    fun onNotification(title: String, body: String)
    fun onProgramStatus(
        state: Int,
        kind: Int,
        progress: Int,
        id: String,
        app: String,
        title: String,
        message: String,
    )
    fun onBell()
    fun onSessionClosed()
}

/**
 * Low-level JNI bindings to libmarks_vt.so (wrapping libghostty-vt 1.0.1).
 */
object GhosttyNative {
    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("ghostty-vt")
                System.loadLibrary("marks_vt")
                loaded = true
            }
        }
    }

    // Key actions (GhosttyKeyAction)
    const val KEY_ACTION_RELEASE = 0
    const val KEY_ACTION_PRESS = 1
    const val KEY_ACTION_REPEAT = 2

    // Key modifiers (GhosttyMods)
    const val MOD_SHIFT = 1 shl 0
    const val MOD_CTRL = 1 shl 1
    const val MOD_ALT = 1 shl 2
    const val MOD_SUPER = 1 shl 3

    // Key codes (GhosttyKey)
    const val KEY_UNIDENTIFIED = 0
    const val KEY_A = 20
    const val KEY_Z = 45
    const val KEY_DIGIT_0 = 6
    const val KEY_DIGIT_9 = 15
    const val KEY_BACKSPACE = 53
    const val KEY_ENTER = 58
    const val KEY_SPACE = 63
    const val KEY_TAB = 64
    const val KEY_DELETE = 68
    const val KEY_END = 69
    const val KEY_HOME = 71
    const val KEY_INSERT = 72
    const val KEY_PAGE_DOWN = 73
    const val KEY_PAGE_UP = 74
    const val KEY_ARROW_DOWN = 75
    const val KEY_ARROW_LEFT = 76
    const val KEY_ARROW_RIGHT = 77
    const val KEY_ARROW_UP = 78
    const val KEY_ESCAPE = 120
    const val KEY_F1 = 121
    const val KEY_F12 = 132

    // Mouse actions & buttons
    const val MOUSE_ACTION_PRESS = 0
    const val MOUSE_ACTION_RELEASE = 1
    const val MOUSE_ACTION_MOTION = 2

    const val MOUSE_BUTTON_NONE = 0
    const val MOUSE_BUTTON_LEFT = 1
    const val MOUSE_BUTTON_RIGHT = 2
    const val MOUSE_BUTTON_MIDDLE = 3
    const val MOUSE_BUTTON_FOUR = 4
    const val MOUSE_BUTTON_FIVE = 5

    // Scroll behaviors (GhosttyTerminalScrollViewportTag)
    const val SCROLL_TOP = 0
    const val SCROLL_BOTTOM = 1
    const val SCROLL_DELTA = 2
    const val SCROLL_ROW = 3

    // Selection gesture event types
    const val SEL_PRESS = 0
    const val SEL_RELEASE = 1
    const val SEL_DRAG = 2
    const val SEL_DEEP_PRESS = 4

    // Snapshot flags
    const val SNAP_FLAG_BOLD = 1 shl 0
    const val SNAP_FLAG_ITALIC = 1 shl 1
    const val SNAP_FLAG_FAINT = 1 shl 2
    const val SNAP_FLAG_BLINK = 1 shl 3
    const val SNAP_FLAG_INVERSE = 1 shl 4
    const val SNAP_FLAG_INVISIBLE = 1 shl 5
    const val SNAP_FLAG_STRIKETHROUGH = 1 shl 6
    const val SNAP_FLAG_OVERLINE = 1 shl 7
    const val SNAP_FLAG_SELECTED = 1 shl 8
    const val SNAP_FLAG_WIDE_SHIFT = 12
    const val SNAP_FLAG_UL_SHIFT = 16

    const val CELL_WIDE_NARROW = 0
    const val CELL_WIDE_WIDE = 1
    const val CELL_WIDE_SPACER_TAIL = 2
    const val CELL_WIDE_SPACER_HEAD = 3

    const val CURSOR_BAR = 0
    const val CURSOR_BLOCK = 1
    const val CURSOR_UNDERLINE = 2
    const val CURSOR_BLOCK_HOLLOW = 3

    const val PROGRAM_STATUS_IDLE = 0
    const val PROGRAM_STATUS_WORKING = 1
    const val PROGRAM_STATUS_DONE = 2
    const val PROGRAM_STATUS_BLOCKED = 3
    const val PROGRAM_STATUS_ERROR = 4
    const val PROGRAM_STATUS_CLEAR = 5

    const val SEARCH_STATUS_RUNNING = 0
    const val SEARCH_STATUS_FEED_REQUIRED = 1
    const val SEARCH_STATUS_COMPLETE = 2

    const val COMPRESS_UNSUPPORTED = 0
    const val COMPRESS_PENDING = 1
    const val COMPRESS_COMPLETE = 2

    fun packClipboardMime(mime: String, data: ByteArray): ByteArray {
        val mb = mime.toByteArray(Charsets.UTF_8)
        require(mb.size <= 0xFFFF) { "MIME type too long" }
        val out = ByteArray(2 + mb.size + data.size)
        out[0] = ((mb.size ushr 8) and 0xFF).toByte()
        out[1] = (mb.size and 0xFF).toByte()
        System.arraycopy(mb, 0, out, 2, mb.size)
        System.arraycopy(data, 0, out, 2 + mb.size, data.size)
        return out
    }

    @JvmStatic external fun nativeCreate(
        cols: Int,
        rows: Int,
        cellW: Int,
        cellH: Int,
        listener: GhosttyListener?,
    ): Long

    @JvmStatic external fun nativeDestroy(handle: Long)
    @JvmStatic external fun nativeAttachSocketFd(handle: Long, sockFd: Int): Boolean
    @JvmStatic external fun nativeIsSocketAlive(handle: Long): Boolean
    @JvmStatic external fun nativeFeedBytes(handle: Long, data: ByteArray, offset: Int, len: Int)
    @JvmStatic external fun nativeWriteBytes(handle: Long, data: ByteArray): Boolean
    @JvmStatic external fun nativeResize(handle: Long, cols: Int, rows: Int, cellW: Int, cellH: Int)
    @JvmStatic external fun nativeUpdateAndPackSnapshot(handle: Long, directBuf: ByteBuffer, forceFull: Boolean): Int
    @JvmStatic external fun nativeEncodeSnapshot(handle: Long): ByteArray?
    @JvmStatic external fun nativeRestoreSnapshot(handle: Long, data: ByteArray): Boolean
    @JvmStatic external fun nativeCompressScrollback(handle: Long, full: Boolean): Int
    @JvmStatic external fun nativeGetMemoryUsage(handle: Long): LongArray?

    @JvmStatic external fun nativeEncodeKey(
        handle: Long,
        action: Int,
        keyCode: Int,
        mods: Int,
        unshiftedCp: Int,
        utf8Text: String?,
        writeToPty: Boolean,
    ): ByteArray?

    @JvmStatic external fun nativeEncodeMouse(
        handle: Long,
        action: Int,
        button: Int,
        mods: Int,
        xPx: Float,
        yPx: Float,
        screenW: Int,
        screenH: Int,
        writeToPty: Boolean,
    ): ByteArray?

    @JvmStatic external fun nativePasteText(handle: Long, text: String, isClipboard: Boolean): Boolean
    @JvmStatic external fun nativePasteMime(handle: Long, mime: String, data: ByteArray, isClipboard: Boolean): Boolean
    @JvmStatic external fun nativeScrollViewport(handle: Long, behaviorTag: Int, deltaOrRow: Int)
    @JvmStatic external fun nativeSelectionGesture(
        handle: Long,
        eventType: Int,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        screenH: Int,
    ): Boolean

    @JvmStatic external fun nativeGetSelectedText(handle: Long): String?
    @JvmStatic external fun nativeClearSelection(handle: Long)
    @JvmStatic external fun nativeSelectWordAt(handle: Long, col: Int, row: Int): Boolean
    @JvmStatic external fun nativeMoveSelectionHandle(handle: Long, moveStart: Boolean, col: Int, row: Int): Int
    @JvmStatic external fun nativeSelectAll(handle: Long): Boolean
    @JvmStatic external fun nativeSelectRange(handle: Long, startCol: Int, startRow: Int, endCol: Int, endRow: Int): Boolean
    @JvmStatic external fun nativeIsRenderHeld(handle: Long): Boolean

    @JvmStatic external fun nativeSearchStart(handle: Long, query: String?, caseSensitive: Boolean): Boolean
    @JvmStatic external fun nativeSearchStep(handle: Long): IntArray?
    @JvmStatic external fun nativeSearchSelect(handle: Long, nextOlder: Boolean): IntArray?
    @JvmStatic external fun nativeSearchGetViewportMatches(handle: Long): IntArray?
    @JvmStatic external fun nativeSearchClear(handle: Long)

    @JvmStatic external fun nativeBindUnixServerSocket(path: String, mode: Int): Int
}
