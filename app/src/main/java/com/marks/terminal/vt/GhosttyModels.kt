package com.marks.terminal.vt

import android.view.KeyEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin 40ms watchdog state machine for DEC Mode 2026 Synchronized Output.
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

    fun shouldFlushFrame(): Boolean {
        if (!isHeld) return true
        if (clockNs() - holdStartNs >= timeoutNs) {
            isHeld = false
            return true
        }
        return false
    }

    companion object {
        const val DEFAULT_TIMEOUT_NS = 40_000_000L
    }
}

data class VtMemoryUsage(
    val compressionSupported: Boolean,
    val primaryPages: Long,
    val primaryResidentBytes: Long,
    val primaryCompressedBytes: Long,
    val alternateResidentBytes: Long,
    val imageBytes: Long,
) {
    val totalResidentBytes: Long get() = primaryResidentBytes + alternateResidentBytes + imageBytes
}

data class AttachHeader(
    val replayBytes: Long,
    val currentByteSeq: Long,
    val historyTruncated: Boolean,
) {
    companion object {
        fun parse(line: String): AttachHeader? {
            val parts = line.trim().split(' ').filter { it.isNotEmpty() }
            if (parts.size != 4 || parts[0] != "OK") return null
            val replay = parts[1].toLongOrNull()?.takeIf { it >= 0L } ?: return null
            val seq = parts[2].toLongOrNull()?.takeIf { it >= 0L } ?: return null
            val truncInt = parts[3].toIntOrNull()?.takeIf { it == 0 || it == 1 } ?: return null
            return AttachHeader(replay, seq, truncInt != 0)
        }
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
    val isScrolledOffBottom: Boolean get() = !isAltScreen && (scrollOffset + scrollLen < scrollTotal)

    private fun rowByteOffset(row: Int): Int = HEADER_BYTES + row * (4 + cols * CELL_BYTES)
    private fun cellByteOffset(row: Int, col: Int): Int = rowByteOffset(row) + 4 + col * CELL_BYTES

    fun isRowDirty(row: Int): Boolean = (buffer.getInt(rowByteOffset(row)) and 1) != 0
    fun isRowWrapped(row: Int): Boolean = (buffer.getInt(rowByteOffset(row)) and (1 shl 16)) != 0
    fun isRowWrapContinuation(row: Int): Boolean = (buffer.getInt(rowByteOffset(row)) and (1 shl 17)) != 0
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
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> GhosttyNative.KEY_A + (keyCode - KeyEvent.KEYCODE_A)
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> GhosttyNative.KEY_DIGIT_0 + (keyCode - KeyEvent.KEYCODE_0)
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> GhosttyNative.KEY_F1 + (keyCode - KeyEvent.KEYCODE_F1)
        else -> GhosttyNative.KEY_UNIDENTIFIED
    }
}
