package com.marks.terminal.state

import android.content.Context
import com.marks.terminal.vt.AttachHeader
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.VtMemoryUsage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32

enum class RestoreStrategy { SNAPSHOT_PLUS_DELTA, CLEAN_RING_REPLAY }

enum class CompressOutcome { UNDER_BUDGET, UNSUPPORTED, INCREMENTAL_PENDING, COMPRESSED, UNAVAILABLE }

data class ScrollViewportState(
    val viewportAtBottom: Boolean = true,
    val showJumpToBottomFab: Boolean = false,
    val unreadLinesWhileScrolledUp: Int = 0,
    val isAltScreen: Boolean = false,
    val scrollOffsetFromBottom: Int = 0,
)

data class SavedVtSnapshot(
    val uuid: String,
    val cols: Int,
    val rows: Int,
    val byteSeq: Long,
    val savedAtMs: Long,
    val payload: ByteArray,
)

data class RecoveryResult(
    val attached: Boolean,
    val strategy: RestoreStrategy,
    val header: AttachHeader? = null,
    val snapshotRestored: Boolean = false,
)

/** Adapter interface so recovery logic stays unit-testable without native JNI. */
interface VtRecoverySession {
    fun encodeSnapshot(): ByteArray?
    fun restoreSnapshot(data: ByteArray): Boolean
    fun attachClean(sockPath: String, cols: Int, rows: Int): AttachHeader?
    fun attachFromSeq(sockPath: String, cols: Int, rows: Int, fromSeq: Long): AttachHeader?
    fun memoryUsage(): VtMemoryUsage?
    fun compressScrollback(full: Boolean): Int
}

class GhosttyVtRecoverySession(private val session: GhosttySession) : VtRecoverySession {
    override fun encodeSnapshot(): ByteArray? = session.encodeSnapshot()
    override fun restoreSnapshot(data: ByteArray): Boolean = session.restoreSnapshot(data)
    override fun attachClean(sockPath: String, cols: Int, rows: Int): AttachHeader? =
        if (session.attachToRootd(sockPath, cols, rows)) session.lastAttachHeader else null

    override fun attachFromSeq(sockPath: String, cols: Int, rows: Int, fromSeq: Long): AttachHeader? =
        session.attachToRootdWithSeq(sockPath, cols, rows, fromSeq)

    override fun memoryUsage(): VtMemoryUsage? = session.getMemoryUsage()
    override fun compressScrollback(full: Boolean): Int = session.compressScrollback(full)
}

/**
 * Manages scrollback viewport tracking, bounded memory compression,
 * and atomic per-UUID VT snapshot persistence + delta recovery.
 */
class TerminalScrollbackManager(
    private val snapshotDir: File,
    private val ringSizeBytes: Long = DEFAULT_RING_BYTES,
    private val softMemoryBudgetBytes: Long = DEFAULT_SOFT_BUDGET_BYTES,
    private val hardMemoryCapBytes: Long = DEFAULT_HARD_CAP_BYTES,
) {
    constructor(context: Context) : this(File(context.filesDir, "vt_snapshots"))

    fun evaluateViewport(
        prev: ScrollViewportState,
        isAltScreen: Boolean,
        scrollOffsetFromBottom: Int,
        newOutputLines: Int = 0,
    ): ScrollViewportState {
        if (isAltScreen || scrollOffsetFromBottom <= 0) {
            return ScrollViewportState(
                viewportAtBottom = true,
                showJumpToBottomFab = false,
                unreadLinesWhileScrolledUp = 0,
                isAltScreen = isAltScreen,
                scrollOffsetFromBottom = 0,
            )
        }
        val nextUnread = (prev.unreadLinesWhileScrolledUp + newOutputLines.coerceAtLeast(0))
            .coerceAtMost(MAX_UNREAD_BADGE)
        return ScrollViewportState(
            viewportAtBottom = false,
            showJumpToBottomFab = true,
            unreadLinesWhileScrolledUp = nextUnread,
            isAltScreen = false,
            scrollOffsetFromBottom = scrollOffsetFromBottom,
        )
    }

    fun onUserTypedOrJumpToBottom(prev: ScrollViewportState): ScrollViewportState =
        prev.copy(
            viewportAtBottom = true,
            showJumpToBottomFab = false,
            unreadLinesWhileScrolledUp = 0,
            scrollOffsetFromBottom = 0,
        )

    fun decideRestoreStrategy(
        snapshot: SavedVtSnapshot?,
        currentCols: Int,
        currentRows: Int,
        daemonByteSeq: Long,
        daemonTruncatedOrMissing: Boolean = false,
    ): RestoreStrategy {
        if (snapshot == null || snapshot.payload.isEmpty() || daemonTruncatedOrMissing) {
            return RestoreStrategy.CLEAN_RING_REPLAY
        }
        if (snapshot.cols != currentCols || snapshot.rows != currentRows || snapshot.byteSeq < 0L) {
            return RestoreStrategy.CLEAN_RING_REPLAY
        }
        if (daemonByteSeq < snapshot.byteSeq) {
            return RestoreStrategy.CLEAN_RING_REPLAY
        }
        val delta = daemonByteSeq - snapshot.byteSeq
        return if (delta <= ringSizeBytes) {
            RestoreStrategy.SNAPSHOT_PLUS_DELTA
        } else {
            RestoreStrategy.CLEAN_RING_REPLAY
        }
    }

    fun attachWithRecovery(
        session: VtRecoverySession,
        sockPath: String,
        uuid: String,
        cols: Int,
        rows: Int,
        daemonByteSeq: Long,
        resetForCleanFallback: (() -> VtRecoverySession)? = null,
    ): RecoveryResult {
        val snap = if (uuid.isNotBlank()) loadSnapshot(uuid) else null
        val strategy = decideRestoreStrategy(snap, cols, rows, daemonByteSeq)
        if (strategy == RestoreStrategy.SNAPSHOT_PLUS_DELTA && snap != null) {
            if (session.restoreSnapshot(snap.payload)) {
                val hdr = session.attachFromSeq(sockPath, cols, rows, snap.byteSeq)
                if (hdr != null && !hdr.historyTruncated) {
                    return RecoveryResult(attached = true, strategy = RestoreStrategy.SNAPSHOT_PLUS_DELTA, header = hdr, snapshotRestored = true)
                }
            }
            // Snapshot invalidated mid-attach or truncated between LIST and PASSFD -> clean replay on fresh VT.
            deleteSnapshot(uuid)
            val cleanTarget = resetForCleanFallback?.invoke() ?: session
            val cleanHdr = cleanTarget.attachClean(sockPath, cols, rows)
            return RecoveryResult(attached = cleanHdr != null, strategy = RestoreStrategy.CLEAN_RING_REPLAY, header = cleanHdr, snapshotRestored = false)
        }
        val cleanHdr = session.attachClean(sockPath, cols, rows)
        return RecoveryResult(attached = cleanHdr != null, strategy = RestoreStrategy.CLEAN_RING_REPLAY, header = cleanHdr, snapshotRestored = false)
    }

    fun maybeCompressIncremental(session: VtRecoverySession, maxIncrementalSteps: Int = 3): CompressOutcome {
        val usage = session.memoryUsage() ?: return CompressOutcome.UNAVAILABLE
        if (usage.totalResidentBytes <= softMemoryBudgetBytes) return CompressOutcome.UNDER_BUDGET
        if (!usage.compressionSupported) return CompressOutcome.UNSUPPORTED
        if (usage.totalResidentBytes >= hardMemoryCapBytes) {
            val status = session.compressScrollback(full = true)
            return mapCompressStatus(status)
        }
        var lastStatus = GhosttyNative.COMPRESS_UNSUPPORTED
        repeat(maxIncrementalSteps.coerceAtLeast(1)) {
            lastStatus = session.compressScrollback(full = false)
            if (lastStatus != GhosttyNative.COMPRESS_PENDING) return mapCompressStatus(lastStatus)
            val after = session.memoryUsage()
            if (after != null && after.totalResidentBytes <= softMemoryBudgetBytes) {
                return CompressOutcome.COMPRESSED
            }
        }
        return mapCompressStatus(lastStatus)
    }

    fun saveSnapshot(
        uuid: String,
        cols: Int,
        rows: Int,
        byteSeq: Long,
        payload: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (uuid.isBlank() || cols <= 0 || rows <= 0 || payload.isEmpty() || payload.size > MAX_SNAPSHOT_BYTES) {
            return false
        }
        snapshotDir.mkdirs()
        val safeName = sanitizeUuid(uuid)
        val tmpFile = File(snapshotDir, "$safeName.snap.tmp")
        val targetFile = File(snapshotDir, "$safeName.snap")
        val crc = CRC32().apply { update(payload) }.value
        val body = ByteArrayOutputStream(HEADER_SIZE_BYTES + payload.size).use { bos ->
            DataOutputStream(bos).use { dos ->
                dos.writeInt(SNAPSHOT_MAGIC)
                dos.writeInt(SNAPSHOT_VERSION)
                dos.writeInt(cols)
                dos.writeInt(rows)
                dos.writeLong(byteSeq)
                dos.writeLong(nowMs)
                dos.writeLong(crc)
                dos.writeInt(payload.size)
                dos.write(payload)
            }
            bos.toByteArray()
        }
        return runCatching {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(body)
                fos.fd.sync()
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.delete()
                return false
            }
            true
        }.getOrElse {
            tmpFile.delete()
            false
        }
    }

    fun loadSnapshot(uuid: String): SavedVtSnapshot? {
        if (uuid.isBlank()) return null
        val file = File(snapshotDir, "${sanitizeUuid(uuid)}.snap")
        if (!file.isFile || file.length() < HEADER_SIZE_BYTES || file.length() > MAX_SNAPSHOT_BYTES + HEADER_SIZE_BYTES) {
            return null
        }
        return runCatching {
            val raw = file.readBytes()
            DataInputStream(ByteArrayInputStream(raw)).use { dis ->
                if (dis.readInt() != SNAPSHOT_MAGIC || dis.readInt() != SNAPSHOT_VERSION) return null
                val cols = dis.readInt()
                val rows = dis.readInt()
                val byteSeq = dis.readLong()
                val savedAtMs = dis.readLong()
                val expectedCrc = dis.readLong()
                val payloadLen = dis.readInt()
                if (cols <= 0 || rows <= 0 || payloadLen <= 0 || payloadLen != raw.size - HEADER_SIZE_BYTES) return null
                val payload = ByteArray(payloadLen)
                dis.readFully(payload)
                val actualCrc = CRC32().apply { update(payload) }.value
                if (actualCrc != expectedCrc) return null
                SavedVtSnapshot(uuid = uuid, cols = cols, rows = rows, byteSeq = byteSeq, savedAtMs = savedAtMs, payload = payload)
            }
        }.getOrNull()
    }

    fun deleteSnapshot(uuid: String) {
        if (uuid.isBlank()) return
        val safeName = sanitizeUuid(uuid)
        File(snapshotDir, "$safeName.snap").delete()
        File(snapshotDir, "$safeName.snap.tmp").delete()
    }

    fun pruneSnapshots(activeUuids: Set<String>) {
        val allowed = activeUuids.mapTo(HashSet()) { "${sanitizeUuid(it)}.snap" }
        snapshotDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".snap.tmp") || (f.name.endsWith(".snap") && f.name !in allowed)) {
                f.delete()
            }
        }
    }

    private fun mapCompressStatus(status: Int): CompressOutcome = when (status) {
        GhosttyNative.COMPRESS_COMPLETE -> CompressOutcome.COMPRESSED
        GhosttyNative.COMPRESS_PENDING -> CompressOutcome.INCREMENTAL_PENDING
        else -> CompressOutcome.UNSUPPORTED
    }

    private fun sanitizeUuid(uuid: String): String = uuid.replace(Regex("[^a-zA-Z0-9_-]"), "_")

    companion object {
        const val DEFAULT_RING_BYTES = 2L * 1024L * 1024L
        const val DEFAULT_SOFT_BUDGET_BYTES = 16L * 1024L * 1024L
        const val DEFAULT_HARD_CAP_BYTES = 32L * 1024L * 1024L
        private const val MAX_SNAPSHOT_BYTES = 16 * 1024 * 1024
        private const val SNAPSHOT_MAGIC = 0x4D535631
        private const val SNAPSHOT_VERSION = 1
        private const val HEADER_SIZE_BYTES = 44
        private const val MAX_UNREAD_BADGE = 99_999
    }
}
