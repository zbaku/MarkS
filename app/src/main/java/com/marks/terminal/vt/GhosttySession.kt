package com.marks.terminal.vt

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-level terminal session wrapping a native libghostty-vt terminal instance
 * and an attached rootd/marks-pty Unix stream FD.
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
    var onClipboardWriteMime: ((String, ByteArray) -> Unit)? = null
    var onClipboardReadMime: ((Array<String>) -> ByteArray?)? = null
    var onNotification: ((String, String) -> Unit)? = null
    var onProgramStatus: ((Int, Int, Int, String, String, String, String) -> Unit)? = null
    var onBell: (() -> Unit)? = null
    var onClosed: (() -> Unit)? = null

    @Volatile
    var lastAttachHeader: AttachHeader? = null
        private set

    private val closed = AtomicBoolean(false)
    private var snapshotBuf: ByteBuffer = TerminalSnapshot.allocateDirect(initialCols, initialRows)
    private var snapshot = TerminalSnapshot(snapshotBuf)

    private val listener = object : GhosttyListener {
        override fun onFrameDirty() { onDirty?.invoke() }
        override fun onTitleChanged(title: String) { onTitleChanged?.invoke(title) }
        override fun onPwdChanged(pwd: String) { onPwdChanged?.invoke(pwd) }
        override fun onClipboardWrite(text: String) { onClipboardWrite?.invoke(text) }
        override fun onClipboardRead(): String? = onClipboardRead?.invoke()
        override fun onClipboardWriteMime(mime: String, data: ByteArray) {
            val mimeCb = onClipboardWriteMime
            if (mimeCb != null) mimeCb(mime, data)
            else if (mime.startsWith("text/plain")) onClipboardWrite?.invoke(String(data, StandardCharsets.UTF_8))
        }
        override fun onClipboardReadMime(requestedMimes: Array<String>): ByteArray? {
            return onClipboardReadMime?.invoke(requestedMimes)
        }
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

    fun attachToRootd(rootdSockPath: String, cols: Int, rows: Int): Boolean {
        return attachToRootdWithSeq(rootdSockPath, cols, rows, null) != null
    }

    fun attachToRootdWithSeq(
        rootdSockPath: String,
        cols: Int,
        rows: Int,
        fromSeq: Long?,
    ): AttachHeader? {
        if (closed.get() || handle == 0L) return null
        val sock = LocalSocket(LocalSocket.SOCKET_STREAM)
        return try {
            sock.connect(LocalSocketAddress(rootdSockPath, LocalSocketAddress.Namespace.FILESYSTEM))
            val cmd = if (fromSeq != null) "ATTACH $sessionId $cols $rows $fromSeq\n"
            else "ATTACH $sessionId $cols $rows\n"
            sock.outputStream.write(cmd.toByteArray(StandardCharsets.UTF_8))
            sock.outputStream.flush()

            // Read header line byte-by-byte so ring bytes stay unread in kernel socket buffer.
            val inp = sock.inputStream
            val lineBuf = StringBuilder()
            while (lineBuf.length < 160) {
                val b = inp.read()
                if (b < 0 || b == '\n'.code) break
                if (b != '\r'.code) lineBuf.append(b.toChar())
            }
            val parsed = AttachHeader.parse(lineBuf.toString())
            if (parsed == null) {
                sock.close()
                return null
            }
            lastAttachHeader = parsed
            val pfd = ParcelFileDescriptor.dup(sock.fileDescriptor)
            val rawFd = pfd.detachFd()
            sock.close()
            if (GhosttyNative.nativeAttachSocketFd(handle, rawFd)) parsed else null
        } catch (_: Throwable) {
            runCatching { sock.close() }
            null
        }
    }

    fun feedBytes(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size) {
        if (handle != 0L && !closed.get()) GhosttyNative.nativeFeedBytes(handle, bytes, offset, len)
    }

    fun writeBytes(bytes: ByteArray): Boolean =
        handle != 0L && !closed.get() && GhosttyNative.nativeWriteBytes(handle, bytes)

    fun resize(cols: Int, rows: Int, cellW: Int, cellH: Int) {
        if (handle != 0L && !closed.get()) GhosttyNative.nativeResize(handle, cols, rows, cellW, cellH)
    }

    @Synchronized
    fun updateSnapshot(forceFull: Boolean = false): TerminalSnapshot? {
        if (handle == 0L || closed.get()) return null
        var rc = GhosttyNative.nativeUpdateAndPackSnapshot(handle, snapshotBuf, forceFull)
        if (rc < -1) {
            snapshotBuf = ByteBuffer.allocateDirect(-rc).order(ByteOrder.nativeOrder())
            snapshot = TerminalSnapshot(snapshotBuf)
            rc = GhosttyNative.nativeUpdateAndPackSnapshot(handle, snapshotBuf, true)
        }
        return if (rc > 0 || forceFull) snapshot else null
    }

    fun currentSnapshot(): TerminalSnapshot = snapshot

    fun encodeSnapshot(): ByteArray? =
        if (handle != 0L && !closed.get()) GhosttyNative.nativeEncodeSnapshot(handle) else null

    fun restoreSnapshot(data: ByteArray): Boolean =
        handle != 0L && !closed.get() && GhosttyNative.nativeRestoreSnapshot(handle, data)

    fun compressScrollback(full: Boolean = false): Int =
        if (handle != 0L && !closed.get()) GhosttyNative.nativeCompressScrollback(handle, full)
        else GhosttyNative.COMPRESS_UNSUPPORTED

    fun getMemoryUsage(): VtMemoryUsage? {
        if (handle == 0L || closed.get()) return null
        val arr = GhosttyNative.nativeGetMemoryUsage(handle) ?: return null
        if (arr.size < 6) return null
        return VtMemoryUsage(
            compressionSupported = arr[0] != 0L,
            primaryPages = arr[1],
            primaryResidentBytes = arr[2],
            primaryCompressedBytes = arr[3],
            alternateResidentBytes = arr[4],
            imageBytes = arr[5],
        )
    }

    fun sendKey(
        action: Int,
        keyCode: Int,
        mods: Int,
        unshiftedCp: Int = 0,
        utf8Text: String? = null,
    ): Boolean {
        if (handle == 0L || closed.get()) return false
        val encoded = GhosttyNative.nativeEncodeKey(handle, action, keyCode, mods, unshiftedCp, utf8Text, true)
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
        val encoded = GhosttyNative.nativeEncodeMouse(handle, action, button, mods, xPx, yPx, screenW, screenH, true)
        return encoded != null && encoded.isNotEmpty()
    }

    fun pasteText(text: String, isClipboard: Boolean): Boolean =
        handle != 0L && !closed.get() && GhosttyNative.nativePasteText(handle, text, isClipboard)

    fun pasteMime(mime: String, data: ByteArray, isClipboard: Boolean): Boolean =
        handle != 0L && !closed.get() && GhosttyNative.nativePasteMime(handle, mime, data, isClipboard)

    fun scrollDelta(lines: Int) {
        if (handle != 0L && !closed.get()) GhosttyNative.nativeScrollViewport(handle, GhosttyNative.SCROLL_DELTA, lines)
    }

    fun scrollToBottom() {
        if (handle != 0L && !closed.get()) GhosttyNative.nativeScrollViewport(handle, GhosttyNative.SCROLL_BOTTOM, 0)
    }

    fun selectionGesture(eventType: Int, col: Int, row: Int, xPx: Float, yPx: Float, screenH: Int): Boolean =
        handle != 0L && !closed.get() && GhosttyNative.nativeSelectionGesture(handle, eventType, col, row, xPx, yPx, screenH)

    fun selectWordAt(col: Int, row: Int): Boolean =
        handle != 0L && !closed.get() && GhosttyNative.nativeSelectWordAt(handle, col, row)

    fun moveSelectionHandle(moveStart: Boolean, col: Int, row: Int): Int =
        if (handle != 0L && !closed.get()) GhosttyNative.nativeMoveSelectionHandle(handle, moveStart, col, row) else 0

    fun selectAll(): Boolean =
        handle != 0L && !closed.get() && GhosttyNative.nativeSelectAll(handle)

    fun getSelectedText(): String? =
        if (handle != 0L && !closed.get()) GhosttyNative.nativeGetSelectedText(handle) else null

    fun clearSelection() {
        if (handle != 0L && !closed.get()) GhosttyNative.nativeClearSelection(handle)
    }

    fun isRenderHeld(): Boolean =
        handle != 0L && !closed.get() && GhosttyNative.nativeIsRenderHeld(handle)

    fun searchStart(query: String?, caseSensitive: Boolean): Boolean =
        handle != 0L && !closed.get() && GhosttyNative.nativeSearchStart(handle, query, caseSensitive)

    fun searchStep(): IntArray? =
        if (handle != 0L && !closed.get()) GhosttyNative.nativeSearchStep(handle) else null

    fun searchSelect(nextOlder: Boolean): IntArray? =
        if (handle != 0L && !closed.get()) GhosttyNative.nativeSearchSelect(handle, nextOlder) else null

    fun searchViewportMatches(): IntArray? =
        if (handle != 0L && !closed.get()) GhosttyNative.nativeSearchGetViewportMatches(handle) else null

    fun searchClear() {
        if (handle != 0L && !closed.get()) GhosttyNative.nativeSearchClear(handle)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            val h = handle
            handle = 0L
            if (h != 0L) GhosttyNative.nativeDestroy(h)
        }
    }
}
