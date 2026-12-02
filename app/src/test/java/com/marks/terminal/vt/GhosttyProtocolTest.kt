package com.marks.terminal.vt

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class GhosttyProtocolTest {
    @Test
    fun syncOutputWatchdog_releasesOnExplicitEndAndAt40msTimeout() {
        var nowNs = 1_000_000_000L
        val wd = SyncOutputWatchdog(timeoutNs = 40_000_000L, clockNs = { nowNs })

        assertTrue(wd.shouldFlushFrame())
        // Program sends CSI ? 2026 h
        assertFalse(wd.onRenderHold(true))
        assertTrue(wd.isHeld)
        assertFalse(wd.shouldFlushFrame())

        // 25ms elapsed -> still held
        nowNs += 25_000_000L
        assertFalse(wd.shouldFlushFrame())
        assertTrue(wd.isHeld)

        // 40ms elapsed -> watchdog automatically releases hold so terminal never freezes
        nowNs += 15_000_000L
        assertTrue(wd.shouldFlushFrame())
        assertFalse(wd.isHeld)

        // Normal CSI ? 2026 h followed by CSI ? 2026 l
        assertFalse(wd.onRenderHold(true))
        nowNs += 5_000_000L
        assertTrue(wd.onRenderHold(false))
        assertFalse(wd.isHeld)
        assertTrue(wd.shouldFlushFrame())
    }

    @Test
    fun terminalSnapshot_decodesHeaderCellsWideFlagsAndUtf8Pool() {
        val cols = 4
        val rows = 2
        val buf = ByteBuffer.allocateDirect(4096).order(ByteOrder.nativeOrder())
        val utf8Start = TerminalSnapshot.HEADER_BYTES + rows * (4 + cols * TerminalSnapshot.CELL_BYTES)

        val emoji = "\uD83D\uDC68\u200D\uD83D\uDCBB" // 👨‍💻
        val emojiBytes = emoji.toByteArray(StandardCharsets.UTF_8)

        // Write header
        buf.putInt(0, cols)
        buf.putInt(4, rows)
        buf.putInt(8, 2) // FULL
        buf.putInt(12, 0xFF0D1117.toInt())
        buf.putInt(16, 0xFFE6EDF3.toInt())
        buf.putInt(20, 2) // cursorX
        buf.putInt(24, 1) // cursorY
        buf.putInt(28, (1 shl 0) or (GhosttyNative.CURSOR_BAR shl 8) or (1 shl 12) or (1 shl 13))
        buf.putInt(32, 0xFF58A6FF.toInt())
        buf.putInt(36, 120) // scrollTotal
        buf.putInt(40, 100) // scrollOffset
        buf.putInt(44, rows) // scrollLen
        buf.putInt(48, utf8Start)
        buf.putInt(52, 2 + emojiBytes.size)

        // Row 0: dirty, cell 0 = '中' (WIDE), cell 1 = SPACER_TAIL, cell 2 = emoji from pool
        val r0 = TerminalSnapshot.HEADER_BYTES
        buf.putInt(r0, 1) // dirty=1, y=0
        val c0 = r0 + 4
        buf.putInt(c0, 0x4E2D) // '中'
        buf.putInt(c0 + 4, 0xFFFFFFFF.toInt())
        buf.putInt(c0 + 8, 0xFF000000.toInt())
        buf.putInt(c0 + 12, GhosttyNative.SNAP_FLAG_BOLD or (GhosttyNative.CELL_WIDE_WIDE shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT))
        buf.putInt(c0 + 16, 0)

        val c1 = c0 + TerminalSnapshot.CELL_BYTES
        buf.putInt(c1, 0)
        buf.putInt(c1 + 12, GhosttyNative.CELL_WIDE_SPACER_TAIL shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT)

        val c2 = c1 + TerminalSnapshot.CELL_BYTES
        buf.putInt(c2, -1) // pool offset 0
        buf.putInt(c2 + 12, GhosttyNative.SNAP_FLAG_SELECTED or (GhosttyNative.CELL_WIDE_WIDE shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT))

        // Write UTF-8 pool entry at utf8Start
        buf.putShort(utf8Start, emojiBytes.size.toShort())
        for (i in emojiBytes.indices) {
            buf.put(utf8Start + 2 + i, emojiBytes[i])
        }

        val snap = TerminalSnapshot(buf)
        assertEquals(4, snap.cols)
        assertEquals(2, snap.rows)
        assertTrue(snap.cursorVisible)
        assertEquals(GhosttyNative.CURSOR_BAR, snap.cursorStyle)
        assertTrue(snap.isAltScreen)
        assertTrue(snap.isMouseTracking)
        assertTrue(snap.isRowDirty(0))
        assertFalse(snap.isRowDirty(1))

        assertEquals(0x4E2D, snap.cellCodepointOrPool(0, 0))
        val wide0 = (snap.cellFlags(0, 0) ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        val wide1 = (snap.cellFlags(0, 1) ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        assertEquals(GhosttyNative.CELL_WIDE_WIDE, wide0)
        assertEquals(GhosttyNative.CELL_WIDE_SPACER_TAIL, wide1)
        assertEquals(emoji, snap.readGraphemeFromPool(snap.cellCodepointOrPool(0, 2)))
        assertTrue((snap.cellFlags(0, 2) and GhosttyNative.SNAP_FLAG_SELECTED) != 0)
    }

    @Test
    fun keyMapper_mapsModifiersAndSpecialKeys() {
        val mods = GhosttyKeyMapper.mapAndroidMods(
            metaState = KeyEvent.META_SHIFT_ON,
            stickyCtrl = true,
            stickyAlt = false,
        )
        assertEquals(GhosttyNative.MOD_SHIFT or GhosttyNative.MOD_CTRL, mods)
        assertEquals(GhosttyNative.KEY_ENTER, GhosttyKeyMapper.mapAndroidKeyCode(KeyEvent.KEYCODE_ENTER))
        assertEquals(GhosttyNative.KEY_BACKSPACE, GhosttyKeyMapper.mapAndroidKeyCode(KeyEvent.KEYCODE_DEL))
        assertEquals(GhosttyNative.KEY_ESCAPE, GhosttyKeyMapper.mapAndroidKeyCode(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(GhosttyNative.KEY_ARROW_UP, GhosttyKeyMapper.mapAndroidKeyCode(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(GhosttyNative.KEY_F12, GhosttyKeyMapper.mapAndroidKeyCode(KeyEvent.KEYCODE_F12))
    }

    @Test
    fun attachHeader_parsesReplayBytesSeqAndTruncation() {
        val clean = AttachHeader.parse("OK 4096 102400 0")
        assertEquals(4096L, clean?.replayBytes)
        assertEquals(102400L, clean?.currentByteSeq)
        assertEquals(false, clean?.historyTruncated)

        val trunc = AttachHeader.parse("OK 2097152 5000000 1")
        assertEquals(2097152L, trunc?.replayBytes)
        assertEquals(5000000L, trunc?.currentByteSeq)
        assertEquals(true, trunc?.historyTruncated)

        assertEquals(null, AttachHeader.parse("ERR attach"))
        assertNull(AttachHeader.parse("OKAY 0 0 0"))
        assertNull(AttachHeader.parse("OK 1 2"))
        assertNull(AttachHeader.parse("OK -1 0 0"))
        assertNull(AttachHeader.parse("OK 1 -2 0"))
        assertNull(AttachHeader.parse("OK a b c"))
        assertNull(AttachHeader.parse("OK 1 2 9"))
        assertNull(AttachHeader.parse("OK 1 2 0 extra"))
    }

    @Test
    fun readAttachHeaderLine_preservesReplayPayloadAndRejectsTruncatedOrUnterminatedHeaders() {
        val valid = java.io.ByteArrayInputStream("OK 10 20 0\nPAYLOAD".toByteArray(StandardCharsets.UTF_8))
        assertEquals("OK 10 20 0", GhosttySession.readAttachHeaderLine(valid))
        assertEquals("PAYLOAD", valid.readBytes().toString(StandardCharsets.UTF_8))

        val eofNoNewline = java.io.ByteArrayInputStream("OK 10 20 0".toByteArray(StandardCharsets.UTF_8))
        assertNull(GhosttySession.readAttachHeaderLine(eofNoNewline))

        val overLimit = java.io.ByteArrayInputStream(("OK " + "0".repeat(200) + "\nTAIL").toByteArray(StandardCharsets.UTF_8))
        assertNull(GhosttySession.readAttachHeaderLine(overLimit))
    }

    @Test
    fun packClipboardMime_encodesBigEndianMimeLengthAndBinaryPayload() {
        val payload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val packed = GhosttyNative.packClipboardMime("image/png", payload)
        assertEquals(2 + 9 + 4, packed.size)
        val mimeLen = ((packed[0].toInt() and 0xFF) shl 8) or (packed[1].toInt() and 0xFF)
        assertEquals(9, mimeLen)
        assertEquals("image/png", String(packed, 2, mimeLen, StandardCharsets.UTF_8))
        assertEquals(0x89.toByte(), packed[2 + mimeLen])
        assertEquals(0x47.toByte(), packed[2 + mimeLen + 3])
    }

    @Test
    fun terminalSnapshot_isScrolledOffBottomRespectsAltScreenAndOffset() {
        val buf = TerminalSnapshot.allocateDirect(4, 2)
        buf.putInt(0, 4)
        buf.putInt(4, 2)
        buf.putInt(28, 0) // primary screen
        buf.putInt(36, 100) // scrollTotal
        buf.putInt(40, 80) // scrollOffset
        buf.putInt(44, 2) // scrollLen
        val snap = TerminalSnapshot(buf)
        assertTrue(snap.isScrolledOffBottom)

        buf.putInt(40, 98) // at bottom (98 + 2 == 100)
        assertFalse(snap.isScrolledOffBottom)

        buf.putInt(40, 50)
        buf.putInt(28, 1 shl 12) // alt screen
        assertFalse(snap.isScrolledOffBottom)
    }

    @Test
    fun vtMemoryUsage_sumsResidentCategories() {
        val usage = VtMemoryUsage(
            compressionSupported = true,
            primaryPages = 42L,
            primaryResidentBytes = 1024L,
            primaryCompressedBytes = 256L,
            alternateResidentBytes = 512L,
            imageBytes = 128L,
        )
        assertEquals(1664L, usage.totalResidentBytes)
    }

    @Test
    fun packSnapshotWithRetry_growsAcrossMultipleIterationsAndFailsSafelyOnExhaustion() {
        var curCap = 65536
        var calls = 0
        val responses = intArrayOf(-100000, -260000, 240000)
        val rcOk = GhosttySession.packSnapshotWithRetry(
            initialCapacity = curCap,
            forceFull = false,
            pack = { _ -> responses[calls++] },
            resizeBuffer = { newCap -> curCap = newCap },
        )
        assertEquals(240000, rcOk)
        assertEquals(3, calls)
        assertEquals(262144, curCap)

        var exhaustCap = 32768
        var exhaustCalls = 0
        val rcFail = GhosttySession.packSnapshotWithRetry(
            initialCapacity = exhaustCap,
            forceFull = false,
            pack = { _ -> exhaustCalls++; -exhaustCap * 2 },
            resizeBuffer = { newCap -> exhaustCap = newCap },
        )
        assertTrue(rcFail < -1)
        assertEquals(GhosttySession.MAX_SNAPSHOT_PACK_RETRIES + 1, exhaustCalls)
    }

    @Test
    fun clampGridDim_preventsZeroNegativeAndUint16Wraparound() {
        assertEquals(80, GhosttySession.clampGridDim(0, 80))
        assertEquals(24, GhosttySession.clampGridDim(-5, 24))
        assertEquals(80, GhosttySession.clampGridDim(80, 80))
        assertEquals(65535, GhosttySession.clampGridDim(65535, 80))
        assertEquals(65535, GhosttySession.clampGridDim(65536, 80))
        assertEquals(65535, GhosttySession.clampGridDim(65537, 24))
        assertEquals(65535, GhosttySession.clampGridDim(Int.MAX_VALUE, 80))
    }

    @Test
    fun validateFeedRange_acceptsValidSlicesAndRejectsOutOfBoundsOrOverflow() {
        GhosttySession.validateFeedRange(arraySize = 10, offset = 0, len = 10)
        GhosttySession.validateFeedRange(arraySize = 10, offset = 4, len = 6)
        GhosttySession.validateFeedRange(arraySize = 10, offset = 10, len = 0)
        GhosttySession.validateFeedRange(arraySize = 0, offset = 0, len = 0)

        val invalidCases = listOf(
            Triple(-1, 1, 10),
            Triple(0, -1, 10),
            Triple(11, 0, 10),
            Triple(6, 5, 10),
            Triple(Int.MAX_VALUE, 1, 10),
            Triple(5, Int.MAX_VALUE, 10),
        )
        for ((off, len, size) in invalidCases) {
            val err = runCatching { GhosttySession.validateFeedRange(size, off, len) }.exceptionOrNull()
            assertTrue("Expected IndexOutOfBoundsException for ($off, $len, $size), got $err", err is IndexOutOfBoundsException)
        }
    }

    @Test
    fun parseIoStatsArray_parsesAllNineFieldsAndRejectsShortArrays() {
        assertNull(GhosttySession.parseIoStatsArray(1, null))
        assertNull(GhosttySession.parseIoStatsArray(1, longArrayOf(1, 2, 3)))
        val snap = GhosttySession.parseIoStatsArray(
            sessionId = 5,
            arr = longArrayOf(1024L, 256L, 8L, 3L, 1L, 2L, 4L, 65_000L, 32L),
        )!!
        assertEquals(5, snap.sessionId)
        assertEquals(1024L, snap.rxBytes)
        assertEquals(256L, snap.txBytes)
        assertEquals(8L, snap.rxChunks)
        assertEquals(3L, snap.txChunks)
        assertEquals(1L, snap.readErrors)
        assertEquals(2L, snap.writeErrors)
        assertEquals(4L, snap.slowWrites)
        assertEquals(65_000L, snap.maxWriteUs)
        assertEquals(32, snap.lastErrno)
    }
}
