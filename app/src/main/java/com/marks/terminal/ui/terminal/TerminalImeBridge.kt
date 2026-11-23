package com.marks.terminal.ui.terminal

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession

/**
 * Translates Android IME operations (including Sogou/Gboard deleteSurroundingText
 * when composing buffer is empty) into libghostty-vt key/paste actions.
 */
class ImeInputTranslator(
    private val sendBackspace: (mods: Int) -> Unit,
    private val sendKeyCodePoint: (codePoint: Int, mods: Int, text: String) -> Unit,
    private val commitPlainText: (text: String) -> Unit,
) {
    var stickyCtrl: Boolean = false
    var stickyAlt: Boolean = false
    var onModifiersConsumed: (() -> Unit)? = null

    fun handleDeleteSurroundingText(beforeLength: Int, composingEmpty: Boolean): Boolean {
        if (beforeLength <= 0 || !composingEmpty) return false
        val mods = consumeStickyMods()
        repeat(beforeLength) { sendBackspace(mods) }
        return true
    }

    fun handleCommitText(text: CharSequence): Boolean {
        val str = text.toString()
        if (str.isEmpty()) return true
        val mods = consumeStickyMods()
        if (mods != 0 && str.codePointCount(0, str.length) == 1) {
            sendKeyCodePoint(str.codePointAt(0), mods, str)
        } else {
            commitPlainText(str)
        }
        return true
    }

    fun currentMods(): Int {
        var mods = 0
        if (stickyCtrl) mods = mods or GhosttyNative.MOD_CTRL
        if (stickyAlt) mods = mods or GhosttyNative.MOD_ALT
        return mods
    }

    fun clearModifiers() {
        if (stickyCtrl || stickyAlt) {
            stickyCtrl = false
            stickyAlt = false
            onModifiersConsumed?.invoke()
        }
    }

    private fun consumeStickyMods(): Int {
        val mods = currentMods()
        if (mods != 0) clearModifiers()
        return mods
    }
}

/**
 * Owns InputConnection, CJK composing/commit via GHOSTTY_PASTE_SOURCE_TEXT,
 * and explicit soft keyboard toggle even under TUI mouse capture.
 */
class TerminalImeBridge(
    private val view: View,
    private val getSession: () -> GhosttySession?,
    private val hardwareKeyboard: HardwareKeyboardController,
    private val onInvalidate: () -> Unit,
    onStickyChanged: (ctrl: Boolean, alt: Boolean) -> Unit,
) {
    var composingText: String = ""
        private set

    val translator = ImeInputTranslator(
        sendBackspace = { mods ->
            getSession()?.sendKey(GhosttyNative.KEY_ACTION_PRESS, GhosttyNative.KEY_BACKSPACE, mods)
        },
        sendKeyCodePoint = { cp, mods, txt ->
            val lower = Character.toLowerCase(cp)
            val gk = if (lower in 'a'.code..'z'.code) GhosttyNative.KEY_A + (lower - 'a'.code)
            else GhosttyNative.KEY_UNIDENTIFIED
            getSession()?.sendKey(GhosttyNative.KEY_ACTION_PRESS, gk, mods, lower, txt)
        },
        commitPlainText = { txt ->
            val s = getSession() ?: return@ImeInputTranslator
            if (!s.pasteText(txt, isClipboard = false)) {
                s.writeBytes(txt.toByteArray(Charsets.UTF_8))
            }
            s.scrollToBottom()
        },
    ).apply {
        onModifiersConsumed = { onStickyChanged(false, false) }
    }

    fun createInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return GhosttyInputConnection(view)
    }

    fun showSoftKeyboard() {
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        view.requestFocus()
        imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideSoftKeyboard() {
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun toggleSoftKeyboard() {
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        view.requestFocus()
        @Suppress("DEPRECATION")
        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
    }

    private inner class GhosttyInputConnection(targetView: View) : BaseInputConnection(targetView, false) {
        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence = if (n > 0) " " else ""
        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composingText = text?.toString() ?: ""
            onInvalidate()
            return true
        }

        override fun finishComposingText(): Boolean {
            if (composingText.isNotEmpty()) {
                composingText = ""
                onInvalidate()
            }
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composingText = ""
            val str = text?.toString() ?: ""
            if (str.isNotEmpty()) translator.handleCommitText(str)
            onInvalidate()
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0) {
                if (composingText.isNotEmpty()) {
                    composingText = ""
                    onInvalidate()
                }
                translator.handleDeleteSurroundingText(beforeLength, composingEmpty = true)
                return true
            }
            return super.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            return if (beforeLength > 0) deleteSurroundingText(beforeLength, afterLength)
            else super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN && hardwareKeyboard.onKeyDown(event.keyCode, event)) return true
            if (event.action == KeyEvent.ACTION_UP && hardwareKeyboard.onKeyUp(event.keyCode, event)) return true
            return super.sendKeyEvent(event)
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            getSession()?.sendKey(GhosttyNative.KEY_ACTION_PRESS, GhosttyNative.KEY_ENTER, translator.currentMods())
            translator.clearModifiers()
            return true
        }
    }
}
