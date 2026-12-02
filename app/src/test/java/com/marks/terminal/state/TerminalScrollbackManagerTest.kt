package com.marks.terminal.state

import com.marks.terminal.vt.AttachHeader
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.VtMemoryUsage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

class TerminalScrollbackManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeRecoverySession(
        var restoreResult: Boolean = true,
        var fromSeqHeader: AttachHeader? = AttachHeader(replayBytes = 128L, currentByteSeq = 5128L, historyTruncated = false),
        var cleanHeader: AttachHeader? = AttachHeader(replayBytes = 1024L, currentByteSeq = 5128L, historyTruncated = false),
        var usage: VtMemoryUsage? = null,
        var compressReturn: Int = GhosttyNative.COMPRESS_COMPLETE,
    ) : VtRecoverySession {
        var restoreCalls = 0
        var attachFromSeqCalls = 0
        var attachCleanCalls = 0
        var compressFullCalls = 0
        var compressIncrementalCalls = 0

        override fun encodeSnapshot(): ByteArray = byteArrayOf(1, 2, 3)
        override fun restoreSnapshot(data: ByteArray): Boolean {
            restoreCalls++
            return restoreResult
        }

        override fun attachClean(sockPath: String, cols: Int, rows: Int): AttachHeader? {
            attachCleanCalls++
            return cleanHeader
        }

        override fun attachFromSeq(sockPath: String, cols: Int, rows: Int, fromSeq: Long): AttachHeader? {
            attachFromSeqCalls++
            return fromSeqHeader
        }

        override fun memoryUsage(): VtMemoryUsage? = usage
        override fun compressScrollback(full: Boolean): Int {
            if (full) compressFullCalls++ else compressIncrementalCalls++
            return compressReturn
        }
    }

    @Test
    fun viewportStateTracksUnreadAndResetsOnAltScreenOrUserInput() {
        val mgr = TerminalScrollbackManager(tempFolder.newFolder("snaps1"))
        val initial = ScrollViewportState()

        val scrolledUp = mgr.evaluateViewport(initial, isAltScreen = false, scrollOffsetFromBottom = 18, newOutputLines = 7)
        assertFalse(scrolledUp.viewportAtBottom)
        assertTrue(scrolledUp.showJumpToBottomFab)
        assertEquals(7, scrolledUp.unreadLinesWhileScrolledUp)

        val moreOutput = mgr.evaluateViewport(scrolledUp, isAltScreen = false, scrollOffsetFromBottom = 25, newOutputLines = 12)
        assertEquals(19, moreOutput.unreadLinesWhileScrolledUp)

        val altScreen = mgr.evaluateViewport(moreOutput, isAltScreen = true, scrollOffsetFromBottom = 10, newOutputLines = 5)
        assertTrue(altScreen.isAltScreen)
        assertFalse(altScreen.showJumpToBottomFab)
        assertEquals(0, altScreen.unreadLinesWhileScrolledUp)

        val jumped = mgr.onUserTypedOrJumpToBottom(moreOutput)
        assertTrue(jumped.viewportAtBottom)
        assertFalse(jumped.showJumpToBottomFab)
        assertEquals(0, jumped.unreadLinesWhileScrolledUp)
    }

    @Test
    fun decideRestoreStrategyValidatesDimensionsAndRingWindow() {
        val mgr = TerminalScrollbackManager(tempFolder.newFolder("snaps2"), ringSizeBytes = 2048L)
        val snap = SavedVtSnapshot("u1", cols = 80, rows = 24, byteSeq = 1000L, savedAtMs = 1L, payload = byteArrayOf(9, 8, 7))

        assertEquals(RestoreStrategy.SNAPSHOT_PLUS_DELTA, mgr.decideRestoreStrategy(snap, 80, 24, 3048L))
        assertEquals(RestoreStrategy.CLEAN_RING_REPLAY, mgr.decideRestoreStrategy(snap, 100, 24, 1500L))
        assertEquals(RestoreStrategy.CLEAN_RING_REPLAY, mgr.decideRestoreStrategy(snap, 80, 24, 3049L))
        assertEquals(RestoreStrategy.CLEAN_RING_REPLAY, mgr.decideRestoreStrategy(snap, 80, 24, 500L))
        assertEquals(RestoreStrategy.CLEAN_RING_REPLAY, mgr.decideRestoreStrategy(snap, 80, 24, 1500L, daemonTruncatedOrMissing = true))
        assertEquals(RestoreStrategy.CLEAN_RING_REPLAY, mgr.decideRestoreStrategy(null, 80, 24, 1500L))
    }

    @Test
    fun snapshotPersistenceIsAtomicAndRejectsCorruption() {
        val dir = tempFolder.newFolder("snaps3")
        val mgr = TerminalScrollbackManager(dir)
        val payload = "snapshot-payload-v1".encodeToByteArray()

        assertTrue(mgr.saveSnapshot("sess-abc", 90, 40, byteSeq = 12345L, payload = payload, nowMs = 999L))
        val loaded = mgr.loadSnapshot("sess-abc")
        assertNotNull(loaded)
        assertEquals(90, loaded!!.cols)
        assertEquals(40, loaded.rows)
        assertEquals(12345L, loaded.byteSeq)
        assertArrayEquals(payload, loaded.payload)

        // Corrupt last byte (payload) and confirm CRC guard rejects it.
        val snapFile = File(dir, "sess-abc.snap")
        val bytes = snapFile.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0xFF).toByte()
        snapFile.writeBytes(bytes)
        assertNull(mgr.loadSnapshot("sess-abc"))

        // Corrupt header byteSeq (offset 23) on a fresh valid snapshot and confirm CRC rejects header tampering (#9).
        assertTrue(mgr.saveSnapshot("sess-hdr", 90, 40, byteSeq = 12345L, payload = payload, nowMs = 999L))
        val hdrFile = File(dir, "sess-hdr.snap")
        val hdrBytes = hdrFile.readBytes()
        hdrBytes[23] = (hdrBytes[23].toInt() xor 0x01).toByte()
        hdrFile.writeBytes(hdrBytes)
        assertNull(mgr.loadSnapshot("sess-hdr"))
        assertFalse(hdrFile.exists())

        // Prune stale files and leftover .tmp.
        mgr.saveSnapshot("keep-1", 80, 24, 10L, byteArrayOf(1))
        File(dir, "orphan.snap").writeBytes(byteArrayOf(1, 2, 3))
        File(dir, "broken.snap.tmp").writeBytes(byteArrayOf(1, 2, 3))
        mgr.pruneSnapshots(setOf("keep-1"))
        assertNotNull(mgr.loadSnapshot("keep-1"))
        assertFalse(File(dir, "orphan.snap").exists())
        assertFalse(File(dir, "broken.snap.tmp").exists())
    }

    @Test
    fun attachWithRecoveryFallsBackToCleanReplayOnTruncationOrDecodeError() {
        val dir = tempFolder.newFolder("snaps4")
        val mgr = TerminalScrollbackManager(dir)
        mgr.saveSnapshot("uuid-1", 80, 24, byteSeq = 5000L, payload = byteArrayOf(5, 6, 7))

        val fastFake = FakeRecoverySession()
        val fastRes = mgr.attachWithRecovery(fastFake, "/sock", "uuid-1", 80, 24, daemonByteSeq = 5500L)
        assertTrue(fastRes.attached)
        assertEquals(RestoreStrategy.SNAPSHOT_PLUS_DELTA, fastRes.strategy)
        assertTrue(fastRes.snapshotRestored)
        assertEquals(1, fastFake.restoreCalls)
        assertEquals(1, fastFake.attachFromSeqCalls)
        assertEquals(0, fastFake.attachCleanCalls)

        // Truncation mid-PASSFD must erase bad snapshot and fall back cleanly to fresh VT.
        val truncFake = FakeRecoverySession(fromSeqHeader = AttachHeader(2048L, 9000L, historyTruncated = true))
        val cleanReplacement = FakeRecoverySession()
        val truncRes = mgr.attachWithRecovery(truncFake, "/sock", "uuid-1", 80, 24, daemonByteSeq = 5500L) { cleanReplacement }
        assertTrue(truncRes.attached)
        assertEquals(RestoreStrategy.CLEAN_RING_REPLAY, truncRes.strategy)
        assertFalse(truncRes.snapshotRestored)
        assertEquals(1, cleanReplacement.attachCleanCalls)
        assertNull(mgr.loadSnapshot("uuid-1"))
    }

    @Test
    fun memoryCompressionTriggersIncrementalThenFullCap() {
        val mgr = TerminalScrollbackManager(
            tempFolder.newFolder("snaps5"),
            softMemoryBudgetBytes = 1000L,
            hardMemoryCapBytes = 2000L,
        )
        val low = FakeRecoverySession(usage = VtMemoryUsage(true, 10, 500L, 0L, 0L, 0L))
        assertEquals(CompressOutcome.UNDER_BUDGET, mgr.maybeCompressIncremental(low))

        val medium = FakeRecoverySession(
            usage = VtMemoryUsage(true, 30, 1500L, 0L, 0L, 0L),
            compressReturn = GhosttyNative.COMPRESS_PENDING,
        )
        assertEquals(CompressOutcome.INCREMENTAL_PENDING, mgr.maybeCompressIncremental(medium, maxIncrementalSteps = 2))
        assertEquals(2, medium.compressIncrementalCalls)
        assertEquals(0, medium.compressFullCalls)

        val high = FakeRecoverySession(
            usage = VtMemoryUsage(true, 60, 2500L, 0L, 0L, 0L),
            compressReturn = GhosttyNative.COMPRESS_COMPLETE,
        )
        assertEquals(CompressOutcome.COMPRESSED, mgr.maybeCompressIncremental(high))
        assertEquals(1, high.compressFullCalls)
    }

    @Test
    fun loadSnapshot_notifiesAndDeletesObsoleteV1SnapshotInsteadOfSilentDrop() {
        val dir = tempFolder.newFolder("snaps_v1")
        val payload = "legacy-v1-data".encodeToByteArray()
        val crc = CRC32().apply { update(payload) }.value
        val v1Bytes = ByteArrayOutputStream().use { bos ->
            DataOutputStream(bos).use { dos ->
                dos.writeInt(0x4D535631) // SNAPSHOT_MAGIC
                dos.writeInt(1)          // legacy v1
                dos.writeInt(80)
                dos.writeInt(24)
                dos.writeLong(100L)
                dos.writeLong(1L)
                dos.writeLong(crc)
                dos.writeInt(payload.size)
                dos.write(payload)
            }
            bos.toByteArray()
        }
        val legacyFile = File(dir, "legacy-u1.snap").apply { writeBytes(v1Bytes) }
        assertTrue(legacyFile.isFile)

        val discarded = mutableListOf<Pair<String, String>>()
        val mgr = TerminalScrollbackManager(dir) { uuid, reason -> discarded += uuid to reason }
        assertNull(mgr.loadSnapshot("legacy-u1"))
        assertFalse(legacyFile.exists())
        assertEquals(listOf("legacy-u1" to "version_mismatch:1->3"), discarded)
    }

    @Test
    fun concurrentSaveAndPruneOnSameUuid_neverCorruptsOrLeavesTempFiles() {
        val dir = tempFolder.newFolder("snaps_concurrent")
        val mgr = TerminalScrollbackManager(dir)
        val uuid = "same-uuid-1"
        assertTrue(mgr.saveSnapshot(uuid, 80, 24, 1L, byteArrayOf(1, 2, 3, 4)))

        val pool = Executors.newFixedThreadPool(4)
        val gate = CountDownLatch(1)
        val errors = mutableListOf<Throwable>()
        val tasks = (0 until 4).map { tid ->
            pool.submit {
                gate.await()
                runCatching {
                    repeat(20) { step ->
                        if (tid % 2 == 0) {
                            assertTrue(
                                mgr.saveSnapshot(
                                    uuid,
                                    80,
                                    24,
                                    (step + 2).toLong(),
                                    byteArrayOf(tid.toByte(), step.toByte(), 7, 9),
                                ),
                            )
                        } else {
                            mgr.pruneSnapshots(setOf(uuid))
                            assertNotNull(mgr.loadSnapshot(uuid))
                        }
                    }
                }.onFailure { synchronized(errors) { errors += it } }
            }
        }
        gate.countDown()
        tasks.forEach { it.get(15, TimeUnit.SECONDS) }
        pool.shutdownNow()

        assertTrue("Unexpected concurrent snapshot errors: $errors", errors.isEmpty())
        assertNotNull(mgr.loadSnapshot(uuid))
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".snap.tmp") })
    }

    @Test
    fun resolveSnapshotDims_prefersSessionThenRecordThenFallback() {
        assertEquals(100 to 40, resolveSnapshotDims(100, 40, 80, 24, 60, 20))
        assertEquals(80 to 24, resolveSnapshotDims(0, 0, 80, 24, 60, 20))
        assertEquals(60 to 20, resolveSnapshotDims(0, 0, 0, -1, 60, 20))
    }

    @Test
    fun distinctUuidsWithSpecialCharsNeverCollideOnSnapshotFiles() {
        val dir = tempFolder.newFolder("snaps_uuid_collision")
        val mgr = TerminalScrollbackManager(dir)
        val canonicalUuid = "123e4567-e89b-12d3-a456-426614174000"

        assertTrue(mgr.saveSnapshot(canonicalUuid, 80, 24, 1L, "canon".encodeToByteArray()))
        assertTrue(mgr.saveSnapshot("a-b", 80, 24, 2L, "dash".encodeToByteArray()))
        assertTrue(mgr.saveSnapshot("a_b", 80, 24, 3L, "under".encodeToByteArray()))
        assertTrue(mgr.saveSnapshot("a/b", 80, 24, 4L, "slash".encodeToByteArray()))

        assertTrue(File(dir, "$canonicalUuid.snap").isFile)
        assertEquals("canon", mgr.loadSnapshot(canonicalUuid)?.payload?.decodeToString())
        assertEquals("dash", mgr.loadSnapshot("a-b")?.payload?.decodeToString())
        assertEquals("under", mgr.loadSnapshot("a_b")?.payload?.decodeToString())
        assertEquals("slash", mgr.loadSnapshot("a/b")?.payload?.decodeToString())

        mgr.pruneSnapshots(setOf("a-b", "a/b"))
        assertNotNull(mgr.loadSnapshot("a-b"))
        assertNotNull(mgr.loadSnapshot("a/b"))
        assertNull(mgr.loadSnapshot("a_b"))
        assertNull(mgr.loadSnapshot(canonicalUuid))
    }
}
