package com.marks.terminal.vt

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin 40ms watchdog state machine for DEC Mode 2026 Synchronized Output.
 * Mirrors the native reader-thread watchdog and enables deterministic JVM testing.
 */
class SyncOutputWatchdog(
    private val timeoutNs: Long = DEFAULT_TIMEOUT_NS,
    private val clockNs: () -> Long = { System.nanoTime() },
) {
    @Volatile
    var isHeld: Boolean = false
        private set

    @Volatile
    private var holdStartNs: Long = 0L

    fun onRenderHold(held: Boolean): Boolean {
        if (held) {
            if (!isHeld) {
                holdStartNs = clockNs()
                isHeld = true
            }
            return false
        } else {
            val wasHeld = isHeld
            isHeld = false
            return wasHeld
        }
    }

    /**
     * Checks whether a frame flush is allowed now.
     * If held for >= 40ms, releases the hold and returns true so the UI never freezes.
     */
    fun shouldFlushFrame(): Boolean {
        if (!isHeld) return true
        if (clockNs() - holdStartNs >= timeoutNs) {
            isHeld = false
            return true
        }
        return false
    }

    companion object {
        const val DEFAULT_TIMEOUT_NS = 40_000_000L // 40ms
    }
}

/**
 * Decoded render snapshot backed by a reusable direct ByteBuffer packed by libmarks_vt.so.
 */
class TerminalSnapshot(val buffer: ByteBuffer) {
    init {
        buffer.order(ByteOrder.nativeOrder())
    }

    val cols: Int get() = buffer.getInt(0)
    val rows: Int get() = buffer.getInt(4)
    val dirty: Int get() = buffer.getInt(8)
    val defaultBgArgb: Int get() = buffer.getInt(12)
    val defaultFgArgb: Int get() = buffer.getInt(16)
    val cursorX: Int get() = buffer.getInt(20)
    val cursorY: Int get() = buffer.getInt(24)
    val cursorFlags: Int get() = buffer.getInt(28)
    val cursorColorArgb: Int get() = buffer.getInt(32)
    val scrollTotal: Int get() = buffer.getInt(36)
    val scrollOffset: Int get() = buffer.getInt(40)
    val scrollLen: Int get() = buffer.getInt(44)
    val utf8PoolOffsetBytes: Int get() = buffer.getInt(48)
    val utf8PoolBytes: Int get() = buffer.getInt(52)

    val cursorVisible: Boolean get() = (cursorFlags and (1 shl 0)) != 0
    val cursorBlinking: Boolean get() = (cursorFlags and (1 shl 1)) != 0
    val cursorWideTail: Boolean get() = (cursorFlags and (1 shl 2)) != 0
    val cursorStyle: Int get() = (cursorFlags ushr 8) and 0x7
    val isAltScreen: Boolean get() = (cursorFlags and (1 shl 12)) != 0
    val isMouseTracking: Boolean get() = (cursorFlags and (1 shl 13)) != 0
    val hasSelection: Boolean get() = (cursorFlags and (1 shl 14)) != 0

    private fun rowByteOffset(row: Int): Int {
        return HEADER_BYTES + row * (4 + cols * CELL_BYTES)
    }

    fun isRowDirty(row: Int): Boolean {
        return (buffer.getInt(rowByteOffset(row)) and 1) != 0
    }

    private fun cellByteOffset(row: Int, col: Int): Int {
        return rowByteOffset(row) + 4 + col * CELL_BYTES
    }

    fun cellCodepointOrPool(row: Int, col: Int): Int = buffer.getInt(cellByteOffset(row, col))
    fun cellFgArgb(row: Int, col: Int): Int = buffer.getInt(cellByteOffset(row, col) + 4)
    fun cellBgArgb(row: Int, col: Int): Int = buffer.getInt(cellByteOffset(row, col) + 8)
    fun cellFlags(row: Int, col: Int): Int = buffer.getInt(cellByteOffset(row, col) + 12)
    fun cellUnderlineArgb(row: Int, col: Int): Int = buffer.getInt(cellByteOffset(row, col) + 16)

    fun readGraphemeFromPool(poolValue: Int): String {
        if (poolValue >= 0) return ""
        val relOffset = -poolValue - 1
        val absPos = utf8PoolOffsetBytes + relOffset
        if (absPos < 0 || absPos + 2 > buffer.capacity()) return ""
        val byteLen = buffer.getShort(absPos).toInt() and 0xFFFF
        if (byteLen == 0 || absPos + 2 + byteLen > buffer.capacity()) return ""
        val bytes = ByteArray(byteLen)
        val dup = buffer.duplicate()
        dup.position(absPos + 2)
        dup.get(bytes, 0, byteLen)
        return String(bytes, StandardCharsets.UTF_8)
    }

    companion object {
        const val HEADER_INTS = 16
        const val HEADER_BYTES = HEADER_INTS * 4
        const val CELL_INTS = 5
        const val CELL_BYTES = CELL_INTS * 4

        fun allocateDirect(cols: Int, rows: Int, extraPoolBytes: Int = 65536): ByteBuffer {
            val needed = HEADER_BYTES + rows * (4 + cols * CELL_BYTES) + extraPoolBytes
            return ByteBuffer.allocateDirect(needed.coerceAtLeast(256 * 1024))
                .order(ByteOrder.nativeOrder())
        }
    }
}

/**
 * Maps Android KeyEvent codes and modifier masks to libghostty-vt GhosttyKey / GhosttyMods.
 */
object GhosttyKeyMapper {
    fun mapAndroidMods(metaState: Int, stickyCtrl: Boolean, stickyAlt: Boolean): Int {
        var mods = 0
        if ((metaState and KeyEvent.META_SHIFT_ON) != 0) mods = mods or GhosttyNative.MOD_SHIFT
        if ((metaState and KeyEvent.META_CTRL_ON) != 0 || stickyCtrl) mods = mods or GhosttyNative.MOD_CTRL
        if ((metaState and KeyEvent.META_ALT_ON) != 0 || stickyAlt) mods = mods or GhosttyNative.MOD_ALT
        if ((metaState and KeyEvent.META_META_ON) != 0) mods = mods or GhosttyNative.MOD_SUPER
        return mods
    }

    fun mapAndroidKeyCode(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_DEL -> GhosttyNative.KEY_BACKSPACE
        KeyEvent.KEYCODE_FORWARD_DEL -> GhosttyNative.KEY_DELETE
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> GhosttyNative.KEY_ENTER
        KeyEvent.KEYCODE_TAB -> GhosttyNative.KEY_TAB
        KeyEvent.KEYCODE_ESCAPE -> GhosttyNative.KEY_ESCAPE
        KeyEvent.KEYCODE_SPACE -> GhosttyNative.KEY_SPACE
        KeyEvent.KEYCODE_MOVE_HOME -> GhosttyNative.KEY_HOME
        KeyEvent.KEYCODE_MOVE_END -> GhosttyNative.KEY_END
        KeyEvent.KEYCODE_INSERT -> GhosttyNative.KEY_INSERT
        KeyEvent.KEYCODE_PAGE_UP -> GhosttyNative.KEY_PAGE_UP
        KeyEvent.KEYCODE_PAGE_DOWN -> GhosttyNative.KEY_PAGE_DOWN
        KeyEvent.KEYCODE_DPAD_UP -> GhosttyNative.KEY_ARROW_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> GhosttyNative.KEY_ARROW_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> GhosttyNative.KEY_ARROW_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> GhosttyNative.KEY_ARROW_RIGHT
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ->
            GhosttyNative.KEY_A + (keyCode - KeyEvent.KEYCODE_A)
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
            GhosttyNative.KEY_DIGIT_0 + (keyCode - KeyEvent.KEYCODE_0)
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
            GhosttyNative.KEY_F1 + (keyCode - KeyEvent.KEYCODE_F1)
        else -> GhosttyNative.KEY_UNIDENTIFIED
    }
}

/**
 * High-level terminal session wrapping a native libghostty-vt terminal instance
 * and an optional attached rootd.sock stream FD.
 */
class GhosttySession(
    val sessionId: Int,
    initialCols: Int = 80,
    initialRows: Int = 24,
    initialCellW: Int = 18,
    initialCellH: Int = 36,
) : Closeable {
    var onDirty: (() -> Unit)? = null
    var onTitleChanged: ((String) -> Unit)? = null
    var onPwdChanged: ((String) -> Unit)? = null
    var onClipboardWrite: ((String) -> Unit)? = null
    var onClipboardRead: (() -> String?)? = null
    var onNotification: ((String, String) -> Unit)? = null
    var onProgramStatus: ((Int, Int, Int, String, String, String, String) -> Unit)? = null
    var onBell: (() -> Unit)? = null
    var onClosed: (() -> Unit)? = null

    private val closed = AtomicBoolean(false)
    private var snapshotBuf: ByteBuffer = TerminalSnapshot.allocateDirect(initialCols, initialRows)
    private var snapshot = TerminalSnapshot(snapshotBuf)

    private val listener = object : GhosttyListener {
        override fun onFrameDirty() { onDirty?.invoke() }
        override fun onTitleChanged(title: String) { onTitleChanged?.invoke(title) }
        override fun onPwdChanged(pwd: String) { onPwdChanged?.invoke(pwd) }
        override fun onClipboardWrite(text: String) { onClipboardWrite?.invoke(text) }
        override fun onClipboardRead(): String? = onClipboardRead?.invoke()
        override fun onNotification(title: String, body: String) { onNotification?.invoke(title, body) }
        override fun onProgramStatus(
            state: Int,
            kind: Int,
            progress: Int,
            id: String,
            app: String,
            title: String,
            message: String,
        ) {
            onProgramStatus?.invoke(state, kind, progress, id, app, title, message)
        }
        override fun onBell() { onBell?.invoke() }
        override fun onSessionClosed() { onClosed?.invoke() }
    }

    private var handle: Long

    init {
        GhosttyNative.ensureLoaded()
        handle = GhosttyNative.nativeCreate(initialCols, initialRows, initialCellW, initialCellH, listener)
        check(handle != 0L) { "Failed to create native GhosttyTerminal session" }
    }

    /**
     * Connects a dedicated Unix stream socket to marks-rootd (`ATTACH <id> <cols> <rows>`)
     * and hands the detached FD to the C reader thread so the 256KB ring buffer and live PTY
     * stream feed directly into libghostty-vt without Java buffering loss.
     */
    fun attachToRootd(rootdSockPath: String, cols: Int, rows: Int): Boolean {
        if (closed.get() || handle == 0L) return false
        val sock = LocalSocket(LocalSocket.SOCKET_STREAM)
        return try {
            sock.connect(LocalSocketAddress(rootdSockPath, LocalSocketAddress.Namespace.FILESYSTEM))
            val out = sock.outputStream
            out.write("ATTACH $sessionId $cols $rows\n".toByteArray(StandardCharsets.UTF_8))
            out.flush()

            // Read header line 1 byte at a time so ring-buffer bytes after '\n' remain in kernel FD.
            val inp = sock.inputStream
            val lineBuf = StringBuilder()
            while (lineBuf.length < 128) {
                val b = inp.read()
                if (b < 0 || b == '\n'.code) break
                if (b != '\r'.code) lineBuf.append(b.toChar())
            }
            val header = lineBuf.toString()
            if (!header.startsWith("OK")) {
                sock.close()
                return false
            }

            val pfd = ParcelFileDescriptor.dup(sock.fileDescriptor)
            val rawFd = pfd.detachFd()
            sock.close()
            GhosttyNative.nativeAttachSocketFd(handle, rawFd)
        } catch (t: Throwable) {
            runCatching { sock.close() }
            false
        }
    }

    fun feedBytes(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size) {
        if (handle != 0L && !closed.get()) {
            GhosttyNative.nativeFeedBytes(handle, bytes, offset, len)
        }
    }

    fun writeBytes(bytes: ByteArray): Boolean {
        return handle != 0L && !closed.get() && GhosttyNative.nativeWriteBytes(handle, bytes)
    }

    fun resize(cols: Int, rows: Int, cellW: Int, cellH: Int) {
        if (handle != 0L && !closed.get()) {
            GhosttyNative.nativeResize(handle, cols, rows, cellW, cellH)
        }
    }

    @Synchronized
    fun updateSnapshot(forceFull: Boolean = false): TerminalSnapshot? {
        if (handle == 0L || closed.get()) return null
        var rc = GhosttyNative.nativeUpdateAndPackSnapshot(handle, snapshotBuf, forceFull)
        if (rc < -1) {
            val required = -rc
            snapshotBuf = ByteBuffer.allocateDirect(required).order(ByteOrder.nativeOrder())
            snapshot = TerminalSnapshot(snapshotBuf)
            rc = GhosttyNative.nativeUpdateAndPackSnapshot(handle, snapshotBuf, true)
        }
        return if (rc > 0 || forceFull) snapshot else null
    }

    fun currentSnapshot(): TerminalSnapshot = snapshot

    fun sendKey(
        action: Int,
        keyCode: Int,
        mods: Int,
        unshiftedCp: Int = 0,
        utf8Text: String? = null,
    ): Boolean {
        if (handle == 0L || closed.get()) return false
        val encoded = GhosttyNative.nativeEncodeKey(
            handle, action, keyCode, mods, unshiftedCp, utf8Text, true
        )
        return encoded != null && encoded.isNotEmpty()
    }

    fun sendMouse(
        action: Int,
        button: Int,
        mods: Int,
        xPx: Float,
        yPx: Float,
        screenW: Int,
        screenH: Int,
    ): Boolean {
        if (handle == 0L || closed.get()) return false
        val encoded = GhosttyNative.nativeEncodeMouse(
            handle, action, button, mods, xPx, yPx, screenW, screenH, true
        )
        return encoded != null && encoded.isNotEmpty()
    }

    fun pasteText(text: String, isClipboard: Boolean): Boolean {
        if (handle == 0L || closed.get()) return false
        return GhosttyNative.nativePasteText(handle, text, isClipboard)
    }

    fun scrollDelta(lines: Int) {
        if (handle != 0L && !closed.get()) {
            GhosttyNative.nativeScrollViewport(handle, GhosttyNative.SCROLL_DELTA, lines)
        }
    }

    fun scrollToBottom() {
        if (handle != 0L && !closed.get()) {
            GhosttyNative.nativeScrollViewport(handle, GhosttyNative.SCROLL_BOTTOM, 0)
        }
    }

    fun selectionGesture(
        eventType: Int,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        screenH: Int,
    ): Boolean {
        if (handle == 0L || closed.get()) return false
        return GhosttyNative.nativeSelectionGesture(
            handle, eventType, col, row, xPx, yPx, screenH
        )
    }

    fun getSelectedText(): String? {
        if (handle == 0L || closed.get()) return null
        return GhosttyNative.nativeGetSelectedText(handle)
    }

    fun clearSelection() {
        if (handle != 0L && !closed.get()) {
            GhosttyNative.nativeClearSelection(handle)
        }
    }

    fun isRenderHeld(): Boolean {
        return handle != 0L && !closed.get() && GhosttyNative.nativeIsRenderHeld(handle)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            val h = handle
            handle = 0L
            if (h != 0L) GhosttyNative.nativeDestroy(h)
        }
    }
}
