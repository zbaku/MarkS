package com.marks.terminal.ui

import android.view.KeyEvent
import com.marks.terminal.ui.terminal.HardwareKeyboardController
import com.marks.terminal.vt.GhosttyNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareKeyboardControllerTest {
    private data class SentKey(val action: Int, val gk: Int, val mods: Int, val cp: Int, val utf: String?)

    private fun createHarness(): Pair<HardwareKeyboardController, Pair<MutableList<SentKey>, IntArray>> {
        val keys = mutableListOf<SentKey>()
        val jumpCalls = intArrayOf(0)
        var sticky = 0
        val ctrl = HardwareKeyboardController(
            sendKey = { a, gk, mods, cp, utf ->
                keys.add(SentKey(a, gk, mods, cp, utf))
                true
            },
            sendText = { },
            onJumpToBottom = { jumpCalls[0]++ },
            getStickyMods = { sticky },
            clearStickyMods = { sticky = 0 },
        )
        return ctrl to (keys to jumpCalls)
    }

    @Test
    fun functionAndNavigationKeys_mapToGhosttyKeys() {
        val (ctrl, data) = createHarness()
        val keys = data.first

        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_F1, 0, 0, eventTime = 10))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_F12, 0, 0, eventTime = 11))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_INSERT, 0, 0, eventTime = 12))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_FORWARD_DEL, 0, 0, eventTime = 13))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_MOVE_HOME, 0, 0, eventTime = 14))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_MOVE_END, 0, 0, eventTime = 15))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_PAGE_UP, 0, 0, eventTime = 16))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_PAGE_DOWN, 0, 0, eventTime = 17))

        assertEquals(
            listOf(
                GhosttyNative.KEY_F1,
                GhosttyNative.KEY_F12,
                GhosttyNative.KEY_INSERT,
                GhosttyNative.KEY_DELETE,
                GhosttyNative.KEY_HOME,
                GhosttyNative.KEY_END,
                GhosttyNative.KEY_PAGE_UP,
                GhosttyNative.KEY_PAGE_DOWN,
            ),
            keys.map { it.gk },
        )
    }

    @Test
    fun ctrlShortcutsAndSearchAndJumpToBottom_interceptCleanly() {
        val (ctrl, data) = createHarness()
        val (keys, jumpCalls) = data

        // Ctrl+C / Ctrl+D / Ctrl+Z
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON, 'c'.code, eventTime = 20))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON, 'd'.code, eventTime = 21))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON, 'z'.code, eventTime = 22))
        assertEquals(3, keys.size)
        assertTrue(keys.all { (it.mods and GhosttyNative.MOD_CTRL) != 0 && it.utf == null })

        // Ctrl+Shift+F should pass through to PTY instead of being swallowed by a removed search UI
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON, 'F'.code, eventTime = 23))
        assertEquals(4, keys.size)
        assertEquals(GhosttyNative.KEY_A + ('f' - 'a'), keys[3].gk)
        assertEquals(GhosttyNative.MOD_CTRL or GhosttyNative.MOD_SHIFT, keys[3].mods and (GhosttyNative.MOD_CTRL or GhosttyNative.MOD_SHIFT))

        // Shift+End -> jump to bottom without sending key to PTY
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_MOVE_END, KeyEvent.META_SHIFT_ON, 0, eventTime = 24))
        assertEquals(1, jumpCalls[0])
        assertEquals(4, keys.size)
    }

    @Test
    fun duplicateEventTime_isSuppressedAndModifiersIgnored() {
        val (ctrl, data) = createHarness()
        val keys = data.first

        assertFalse(ctrl.onKeyDown(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON, 0, eventTime = 30))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_ENTER, 0, '\n'.code, eventTime = 31))
        // Duplicate dispatch of same (eventTime, keyCode)
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_ENTER, 0, '\n'.code, eventTime = 31))
        assertEquals(1, keys.size)
    }

    @Test
    fun consecutiveIdenticalLettersWithKeyUpInSameMillisecond_areNotDropped() {
        val (ctrl, data) = createHarness()
        val keys = data.first

        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_T, 0, 't'.code, eventTime = 50))
        assertTrue(ctrl.onKeyUp(KeyEvent.KEYCODE_T))
        assertTrue(ctrl.onKeyDown(KeyEvent.KEYCODE_T, 0, 't'.code, eventTime = 50))
        assertEquals(2, keys.size)
        assertEquals(listOf("t", "t"), keys.map { it.utf })
    }
}
