package com.marks.terminal.ui.terminal

import android.view.KeyEvent
import com.marks.terminal.ui.ExtraKeyAction
import com.marks.terminal.vt.GhosttyKeyMapper
import com.marks.terminal.vt.GhosttyNative

/**
 * Translates USB/Bluetooth hardware keyboards and ExtraKeysBar actions into
 * Ghostty key/text actions, intercepting Ctrl+Shift+F and Shift+End without duplicate dispatch.
 */
class HardwareKeyboardController(
    private val sendKey: (action: Int, ghosttyKey: Int, mods: Int, unshiftedCp: Int, utf8: String?) -> Boolean,
    private val sendText: (text: String) -> Unit,
    private val onOpenSearch: () -> Unit,
    private val onJumpToBottom: () -> Unit,
    private val getStickyMods: () -> Int,
    private val clearStickyMods: () -> Unit,
) {
    private var lastKeyDownTime = -1L
    private var lastKeyDownCode = KeyEvent.KEYCODE_UNKNOWN

    fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val cleanMeta = event.metaState and KeyEvent.META_CTRL_ON.inv() and KeyEvent.META_ALT_ON.inv()
        val unicode = event.getUnicodeChar(cleanMeta)
        return onKeyDown(
            keyCode = keyCode,
            metaState = event.metaState,
            unicodeChar = unicode,
            eventTime = event.eventTime,
            isRepeat = event.repeatCount > 0,
        )
    }

    fun onKeyDown(
        keyCode: Int,
        metaState: Int,
        unicodeChar: Int,
        eventTime: Long = 0L,
        isRepeat: Boolean = false,
    ): Boolean {
        if (isIgnoredSystemOrModifierKey(keyCode)) return false
        if (eventTime > 0L && !isRepeat && eventTime == lastKeyDownTime && keyCode == lastKeyDownCode) {
            return true
        }
        lastKeyDownTime = eventTime
        lastKeyDownCode = keyCode

        val stickyMods = getStickyMods()
        val effectiveMods = mapMetaMods(metaState) or stickyMods

        // Ctrl+Shift+F opens incremental terminal search
        if (keyCode == KeyEvent.KEYCODE_F &&
            (effectiveMods and GhosttyNative.MOD_CTRL) != 0 &&
            (effectiveMods and GhosttyNative.MOD_SHIFT) != 0
        ) {
            if (stickyMods != 0) clearStickyMods()
            onOpenSearch()
            return true
        }

        // Shift+End jumps to bottom of scrollback
        if (keyCode == KeyEvent.KEYCODE_MOVE_END && (effectiveMods and GhosttyNative.MOD_SHIFT) != 0) {
            if (stickyMods != 0) clearStickyMods()
            onJumpToBottom()
            return true
        }

        val gk = GhosttyKeyMapper.mapAndroidKeyCode(keyCode)
        val hasDirectMod = (effectiveMods and (GhosttyNative.MOD_CTRL or GhosttyNative.MOD_ALT or GhosttyNative.MOD_SUPER)) != 0
        val utf = if (!hasDirectMod && unicodeChar >= 0x20 && unicodeChar != 0x7F) {
            String(Character.toChars(unicodeChar))
        } else {
            null
        }
        if (gk == GhosttyNative.KEY_UNIDENTIFIED && utf == null) return false

        val unshiftedCp = when {
            unicodeChar > 0 -> Character.toLowerCase(unicodeChar)
            keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 'a'.code + (keyCode - KeyEvent.KEYCODE_A)
            keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> '0'.code + (keyCode - KeyEvent.KEYCODE_0)
            else -> 0
        }
        val action = if (isRepeat) GhosttyNative.KEY_ACTION_REPEAT else GhosttyNative.KEY_ACTION_PRESS
        sendKey(action, gk, effectiveMods, unshiftedCp, utf)
        if (stickyMods != 0) clearStickyMods()
        return true
    }

    fun onKeyUp(keyCode: Int, @Suppress("UNUSED_PARAMETER") event: KeyEvent): Boolean =
        onKeyUp(keyCode)

    fun onKeyUp(keyCode: Int): Boolean {
        if (isIgnoredSystemOrModifierKey(keyCode)) return false
        if (keyCode == lastKeyDownCode) {
            lastKeyDownCode = KeyEvent.KEYCODE_UNKNOWN
            lastKeyDownTime = -1L
        }
        return GhosttyKeyMapper.mapAndroidKeyCode(keyCode) != GhosttyNative.KEY_UNIDENTIFIED
    }

    fun translateExtraKey(action: ExtraKeyAction, ctrlActive: Boolean, altActive: Boolean) {
        var mods = getStickyMods()
        if (ctrlActive) mods = mods or GhosttyNative.MOD_CTRL
        if (altActive) mods = mods or GhosttyNative.MOD_ALT
        when (action) {
            is ExtraKeyAction.Key -> {
                sendKey(GhosttyNative.KEY_ACTION_PRESS, action.ghosttyKey, mods, 0, null)
                if (mods != 0) clearStickyMods()
            }
            is ExtraKeyAction.Text -> {
                if (mods != 0 && action.value.codePointCount(0, action.value.length) == 1) {
                    val cp = Character.toLowerCase(action.value.codePointAt(0))
                    val gk = if (cp in 'a'.code..'z'.code) GhosttyNative.KEY_A + (cp - 'a'.code)
                    else GhosttyNative.KEY_UNIDENTIFIED
                    sendKey(GhosttyNative.KEY_ACTION_PRESS, gk, mods, cp, action.value)
                    clearStickyMods()
                } else {
                    sendText(action.value)
                }
            }
            else -> Unit
        }
    }

    private fun mapMetaMods(metaState: Int): Int {
        var mods = 0
        if ((metaState and KeyEvent.META_SHIFT_ON) != 0) mods = mods or GhosttyNative.MOD_SHIFT
        if ((metaState and KeyEvent.META_CTRL_ON) != 0) mods = mods or GhosttyNative.MOD_CTRL
        if ((metaState and KeyEvent.META_ALT_ON) != 0) mods = mods or GhosttyNative.MOD_ALT
        if ((metaState and KeyEvent.META_META_ON) != 0) mods = mods or GhosttyNative.MOD_SUPER
        return mods
    }

    private fun isIgnoredSystemOrModifierKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT,
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT,
        KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT,
        KeyEvent.KEYCODE_CAPS_LOCK, KeyEvent.KEYCODE_NUM_LOCK,
        KeyEvent.KEYCODE_SCROLL_LOCK, KeyEvent.KEYCODE_FUNCTION,
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_BACK,
        -> true
        else -> false
    }
}
