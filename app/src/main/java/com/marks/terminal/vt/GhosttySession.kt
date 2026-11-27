package com.marks.terminal.vt

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock

enum class VtHandleState { OPEN, CLOSING, CLOSED }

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

    @Volatile
    var state: VtHandleState = VtHandleState.OPEN
        private set

    private val closed = AtomicBoolean(false)
    private val handleLock = ReentrantReadWriteLock()
    private val safeInitialCols = clampGridDim(initialCols, 80)
    private val safeInitialRows = clampGridDim(initialRows, 24)
    private var snapshotBuf: ByteBuffer = TerminalSnapshot.allocateDirect(safeInitialCols, safeInitialRows)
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

    @Volatile
    private var handle: Long

    init {
        GhosttyNative.ensureLoaded()
        handle = GhosttyNative.nativeCreate(safeInitialCols, safeInitialRows, initialCellW, initialCellH, listener)
        check(handle != 0L) { "Failed to create native GhosttyTerminal session" }
    }

    private inline fun <T> withHandleRead(default: T, block: (Long) -> T): T {
        val rl = handleLock.readLock()
        rl.lock()
        return try {
            val h = handle
            if (h == 0L || closed.get() || state != VtHandleState.OPEN) default else block(h)
        } finally {
            rl.unlock()
        }
    }

    private inline fun <T> withHandleWrite(default: T, block: (Long) -> T): T {
        val wl = handleLock.writeLock()
        wl.lock()
        return try {
            val h = handle
            if (h == 0L || closed.get() || state != VtHandleState.OPEN) default else block(h)
        } finally {
            wl.unlock()
        }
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
        if (closed.get() || handle == 0L || state != VtHandleState.OPEN) return null
        val sock = LocalSocket(LocalSocket.SOCKET_STREAM)
        return try {
            sock.connect(LocalSocketAddress(rootdSockPath, LocalSocketAddress.Namespace.FILESYSTEM))
            val safeCols = clampGridDim(cols, 80)
            val safeRows = clampGridDim(rows, 24)
            val cmd = if (fromSeq != null) "ATTACH $sessionId $safeCols $safeRows $fromSeq\n"
            else "ATTACH $sessionId $safeCols $safeRows\n"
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
            val rawFd = ParcelFileDescriptor.dup(sock.fileDescriptor).detachFd()
            sock.close()
            val attached = withHandleRead(false) { h -> GhosttyNative.nativeAttachSocketFd(h, rawFd) }
            if (!attached) {
                runCatching { ParcelFileDescriptor.adoptFd(rawFd).close() }
                return null
            }
            parsed
        } catch (_: Throwable) {
            runCatching { sock.close() }
            null
        }
    }

    fun isSocketAlive(): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativeIsSocketAlive(h) }

    fun feedBytes(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size) {
        withHandleRead(Unit) { h -> GhosttyNative.nativeFeedBytes(h, bytes, offset, len) }
    }

    fun writeBytes(bytes: ByteArray): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativeWriteBytes(h, bytes) }

    fun resize(cols: Int, rows: Int, cellW: Int, cellH: Int) {
        if (cols <= 0 || rows <= 0) return
        val safeCols = cols.coerceIn(1, 65535)
        val safeRows = rows.coerceIn(1, 65535)
        withHandleRead(Unit) { h -> GhosttyNative.nativeResize(h, safeCols, safeRows, cellW, cellH) }
    }

    @Synchronized
    fun updateSnapshot(forceFull: Boolean = false): TerminalSnapshot? = withHandleRead(null) { h ->
        val rc = packSnapshotWithRetry(
            initialCapacity = snapshotBuf.capacity(),
            forceFull = forceFull,
            pack = { f -> GhosttyNative.nativeUpdateAndPackSnapshot(h, snapshotBuf, f) },
            resizeBuffer = { newCap ->
                snapshotBuf = ByteBuffer.allocateDirect(newCap).order(ByteOrder.nativeOrder())
                snapshot = TerminalSnapshot(snapshotBuf)
            },
        )
        if (rc > 0 || (rc == 0 && forceFull)) snapshot else null
    }

    fun currentSnapshot(): TerminalSnapshot = snapshot

    fun encodeSnapshot(): ByteArray? =
        withHandleRead(null) { h -> GhosttyNative.nativeEncodeSnapshot(h) }

    fun restoreSnapshot(data: ByteArray): Boolean =
        withHandleWrite(false) { h -> GhosttyNative.nativeRestoreSnapshot(h, data) }

    fun compressScrollback(full: Boolean = false): Int =
        withHandleRead(GhosttyNative.COMPRESS_UNSUPPORTED) { h -> GhosttyNative.nativeCompressScrollback(h, full) }

    fun getMemoryUsage(): VtMemoryUsage? = withHandleRead(null) { h ->
        val arr = GhosttyNative.nativeGetMemoryUsage(h) ?: return@withHandleRead null
        if (arr.size < 6) return@withHandleRead null
        VtMemoryUsage(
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
    ): Boolean = withHandleRead(false) { h ->
        val encoded = GhosttyNative.nativeEncodeKey(h, action, keyCode, mods, unshiftedCp, utf8Text, true)
        encoded != null && encoded.isNotEmpty()
    }

    fun sendMouse(
        action: Int,
        button: Int,
        mods: Int,
        xPx: Float,
        yPx: Float,
        screenW: Int,
        screenH: Int,
    ): Boolean = withHandleRead(false) { h ->
        val encoded = GhosttyNative.nativeEncodeMouse(h, action, button, mods, xPx, yPx, screenW, screenH, true)
        encoded != null && encoded.isNotEmpty()
    }

    fun pasteText(text: String, isClipboard: Boolean): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativePasteText(h, text, isClipboard) }

    fun pasteMime(mime: String, data: ByteArray, isClipboard: Boolean): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativePasteMime(h, mime, data, isClipboard) }

    fun scrollDelta(lines: Int) {
        withHandleRead(Unit) { h -> GhosttyNative.nativeScrollViewport(h, GhosttyNative.SCROLL_DELTA, lines) }
    }

    fun scrollToBottom() {
        withHandleRead(Unit) { h -> GhosttyNative.nativeScrollViewport(h, GhosttyNative.SCROLL_BOTTOM, 0) }
    }

    fun selectionGesture(eventType: Int, col: Int, row: Int, xPx: Float, yPx: Float, screenH: Int): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativeSelectionGesture(h, eventType, col, row, xPx, yPx, screenH) }

    fun selectWordAt(col: Int, row: Int): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativeSelectWordAt(h, col, row) }

    fun moveSelectionHandle(moveStart: Boolean, col: Int, row: Int): Int =
        withHandleRead(0) { h -> GhosttyNative.nativeMoveSelectionHandle(h, moveStart, col, row) }

    fun selectAll(): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativeSelectAll(h) }

    fun selectRange(startCol: Int, startRow: Int, endCol: Int, endRow: Int): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativeSelectRange(h, startCol, startRow, endCol, endRow) }

    fun getSelectedText(): String? =
        withHandleRead(null) { h -> GhosttyNative.nativeGetSelectedText(h) }

    fun clearSelection() {
        withHandleRead(Unit) { h -> GhosttyNative.nativeClearSelection(h) }
    }

    fun isRenderHeld(): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativeIsRenderHeld(h) }

    fun searchStart(query: String?, caseSensitive: Boolean): Boolean =
        withHandleRead(false) { h -> GhosttyNative.nativeSearchStart(h, query, caseSensitive) }

    fun searchStep(): IntArray? =
        withHandleRead(null) { h -> GhosttyNative.nativeSearchStep(h) }

    fun searchSelect(nextOlder: Boolean): IntArray? =
        withHandleRead(null) { h -> GhosttyNative.nativeSearchSelect(h, nextOlder) }

    fun searchViewportMatches(): IntArray? =
        withHandleRead(null) { h -> GhosttyNative.nativeSearchGetViewportMatches(h) }

    fun searchClear() {
        withHandleRead(Unit) { h -> GhosttyNative.nativeSearchClear(h) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val h: Long
        val wl = handleLock.writeLock()
        wl.lock()
        try {
            state = VtHandleState.CLOSING
            h = handle
            handle = 0L
        } finally {
            wl.unlock()
        }
        try {
            if (h != 0L) GhosttyNative.nativeDestroy(h)
        } finally {
            state = VtHandleState.CLOSED
        }
    }

    companion object {
        internal const val MAX_SNAPSHOT_PACK_RETRIES = 4
        internal const val MAX_SNAPSHOT_BUFFER_BYTES = 16 * 1024 * 1024

        internal fun clampGridDim(value: Int, fallback: Int): Int =
            if (value <= 0) fallback else value.coerceAtMost(65535)

        internal inline fun packSnapshotWithRetry(
            initialCapacity: Int,
            forceFull: Boolean,
            pack: (forceFull: Boolean) -> Int,
            resizeBuffer: (newCapacity: Int) -> Unit,
        ): Int {
            var curCap = initialCapacity
            var rc = pack(forceFull)
            var attempts = 0
            while (rc < -1 && attempts < MAX_SNAPSHOT_PACK_RETRIES) {
                val nextCap = (-rc).coerceAtLeast(curCap * 2).coerceAtMost(MAX_SNAPSHOT_BUFFER_BYTES)
                if (nextCap <= curCap) break
                curCap = nextCap
                resizeBuffer(nextCap)
                rc = pack(true)
                attempts++
            }
            return rc
        }
    }
}
