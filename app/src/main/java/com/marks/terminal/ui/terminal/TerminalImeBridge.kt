package com.marks.terminal.ui.terminal

import android.content.Context
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.TerminalSnapshot
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Translates Android IME operations (including Sogou/Gboard deleteSurroundingText
 * when composing buffer is empty) into libghostty-vt key/paste actions.
 */
class ImeInputTranslator(
    private val sendBackspace: (mods: Int) -> Unit,
    private val sendKeyCodePoint: (codePoint: Int, mods: Int, text: String) -> Unit,
    private val commitPlainText: (text: String) -> Unit,
    private val sendEnter: (mods: Int) -> Unit = {},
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
        val normalized = str.replace("\r\n", "\n").replace('\r', '\n')
        if (!normalized.contains('\n')) {
            val mods = consumeStickyMods()
            if (mods != 0 && normalized.codePointCount(0, normalized.length) == 1) {
                sendKeyCodePoint(normalized.codePointAt(0), mods, normalized)
            } else {
                commitPlainText(normalized)
            }
            return true
        }
        var mods = consumeStickyMods()
        val parts = normalized.split('\n')
        for (i in parts.indices) {
            val part = parts[i]
            if (part.isNotEmpty()) {
                if (i == 0 && mods != 0 && part.codePointCount(0, part.length) == 1) {
                    sendKeyCodePoint(part.codePointAt(0), mods, part)
                    mods = 0
                } else {
                    commitPlainText(part)
                    mods = 0
                }
            }
            if (i < parts.lastIndex) {
                sendEnter(if (i == 0) mods else 0)
                mods = 0
            }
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
 * Tracks directional IME selection anchor & active focus so leftward multi-select
 * (start > end) is preserved cleanly when reporting back to Android IMEs.
 */
internal class DirectionalImeSelection {
    var anchor: Int = -1
        private set
    var focus: Int = -1
        private set

    val isActive: Boolean
        get() = anchor >= 0 && focus >= 0 && anchor != focus

    fun set(start: Int, end: Int, textLen: Int): Pair<Int, Int>? {
        if (textLen < 0) {
            clear()
            return null
        }
        val clampedAnchor = start.coerceIn(0, textLen)
        val clampedFocus = end.coerceIn(0, textLen)
        if (clampedAnchor == clampedFocus) {
            clear()
            return null
        }
        anchor = clampedAnchor
        focus = clampedFocus
        return min(clampedAnchor, clampedFocus) to max(clampedAnchor, clampedFocus)
    }

    fun clear() {
        anchor = -1
        focus = -1
    }

    fun orderedRange(textLen: Int): Pair<Int, Int>? {
        if (!isActive || textLen <= 0) return null
        val s = min(anchor, focus).coerceIn(0, textLen)
        val e = max(anchor, focus).coerceIn(0, textLen)
        return if (e > s) s to e else null
    }

    fun clampedDirectionalRange(textLen: Int): Pair<Int, Int>? {
        if (!isActive || textLen <= 0) return null
        val a = anchor.coerceIn(0, textLen)
        val f = focus.coerceIn(0, textLen)
        return if (a != f) a to f else null
    }
}

internal fun stepSelectionFocusByKeyCode(text: String, focus: Int, keyCode: Int): Int? {
    val clamped = focus.coerceIn(0, text.length)
    return when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> if (clamped > 0) Character.offsetByCodePoints(text, clamped, -1) else 0
        KeyEvent.KEYCODE_DPAD_RIGHT -> if (clamped < text.length) Character.offsetByCodePoints(text, clamped, 1) else text.length
        KeyEvent.KEYCODE_MOVE_HOME -> 0
        KeyEvent.KEYCODE_MOVE_END -> text.length
        else -> null
    }
}

internal fun computeTextBeforeCursor(
    line: PromptInputLine?,
    selectionStartOverride: Int?,
    n: Int,
): String {
    if (n <= 0 || line == null) return ""
    val caret = (selectionStartOverride ?: line.cursorOffset).coerceIn(0, line.text.length)
    return if (caret > 0) line.text.substring(max(0, caret - n), caret) else ""
}

internal fun computeTextAfterCursor(
    line: PromptInputLine?,
    selectionEndOverride: Int?,
    n: Int,
): String {
    if (n <= 0 || line == null) return ""
    val caret = (selectionEndOverride ?: line.cursorOffset).coerceIn(0, line.text.length)
    return if (caret < line.text.length) line.text.substring(caret, min(line.text.length, caret + n)) else ""
}

internal const val LARGE_COMMIT_ASYNC_THRESHOLD_BYTES = 4096
internal const val LARGE_WRITE_CHUNK_BYTES = 16 * 1024

internal fun writeBytesChunkedWithRetry(
    bytes: ByteArray,
    chunkSize: Int = LARGE_WRITE_CHUNK_BYTES,
    maxRetriesPerChunk: Int = 3,
    retryDelayMs: Long = 30L,
    writeChunk: (ByteArray) -> Boolean,
): Boolean {
    if (bytes.isEmpty()) return true
    val step = chunkSize.coerceAtLeast(1)
    var off = 0
    while (off < bytes.size) {
        val end = min(bytes.size, off + step)
        val chunk = if (off == 0 && end == bytes.size) bytes else bytes.copyOfRange(off, end)
        var written = false
        for (attempt in 0..maxRetriesPerChunk) {
            if (writeChunk(chunk)) {
                written = true
                break
            }
            if (attempt < maxRetriesPerChunk && retryDelayMs > 0L) {
                runCatching { Thread.sleep(retryDelayMs) }
            }
        }
        if (!written) return false
        off = end
    }
    return true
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
    private val getSnapshot: () -> TerminalSnapshot? = { null },
    private val getSelectionAnchor: () -> SelectionAnchorRect = { SelectionAnchorRect() },
    private val onSelectRange: (Int, Int, Int, Int) -> Unit = { _, _, _, _ -> },
    private val onSelectAllFallback: () -> Unit = {},
    private val onClearSelection: () -> Unit = {},
    private val onCopyText: (String) -> Unit = {},
    private val onPasteClipboard: () -> Unit = {},
    private val onRefreshFrame: () -> Unit = {},
    private val onWriteFailed: (String) -> Unit = {},
    private val runAsyncWrite: ((() -> Unit) -> Unit) = { task -> defaultWriteExecutor.execute(task) },
    private val clockMs: () -> Long = { SystemClock.uptimeMillis() },
    private val sendKeyToSession: (GhosttySession, Int, Int, Int, Int, String?) -> Boolean =
        { s, act, key, mods, cp, txt -> s.sendKey(act, key, mods, cp, txt) },
    private val pasteTextToSession: (GhosttySession, String, Boolean) -> Boolean =
        { s, txt, isClip -> s.pasteText(txt, isClip) },
    private val writeBytesToSession: (GhosttySession, ByteArray) -> Boolean =
        { s, bytes -> s.writeBytes(bytes) },
    private val scrollSessionToBottom: (GhosttySession) -> Unit = { s -> s.scrollToBottom() },
) {
    var composingText: String = ""
        private set
    private val imeSelection = DirectionalImeSelection()
    private val pendingAsyncWrites = AtomicInteger(0)
    private var lastInputCommitAtMs = 0L
    private var lastSyncedCursor = -1
    private var lastSyncedTextLen = -1
    private var lastFinishCommittedText: String? = null
    private var lastFinishCommittedAtMs = 0L
    private var lastFinishCommittedInBatch = false
    private var batchEditDepth = 0

    private fun dispatchOrdered(forceAsync: Boolean, action: () -> Unit) {
        if (forceAsync || pendingAsyncWrites.get() > 0) {
            pendingAsyncWrites.incrementAndGet()
            try {
                runAsyncWrite {
                    try {
                        action()
                    } finally {
                        pendingAsyncWrites.decrementAndGet()
                    }
                }
            } catch (t: Throwable) {
                pendingAsyncWrites.decrementAndGet()
                throw t
            }
        } else {
            action()
        }
    }

    val translator = ImeInputTranslator(
        sendBackspace = { mods ->
            val target = getSession()
            if (target != null) {
                dispatchOrdered(forceAsync = false) {
                    sendKeyToSession(target, GhosttyNative.KEY_ACTION_PRESS, GhosttyNative.KEY_BACKSPACE, mods, 0, null)
                }
            }
        },
        sendKeyCodePoint = { cp, mods, txt ->
            val target = getSession()
            if (target != null) {
                val lower = Character.toLowerCase(cp)
                val gk = if (lower in 'a'.code..'z'.code) GhosttyNative.KEY_A + (lower - 'a'.code)
                else GhosttyNative.KEY_UNIDENTIFIED
                dispatchOrdered(forceAsync = false) {
                    sendKeyToSession(target, GhosttyNative.KEY_ACTION_PRESS, gk, mods, lower, txt)
                }
            }
        },
        commitPlainText = { txt ->
            val target = getSession() ?: return@ImeInputTranslator
            val bytes = txt.toByteArray(Charsets.UTF_8)
            val isLarge = bytes.size > LARGE_COMMIT_ASYNC_THRESHOLD_BYTES
            dispatchOrdered(forceAsync = isLarge) {
                val ok = if (isLarge) {
                    writeBytesChunkedWithRetry(bytes) { chunk -> writeBytesToSession(target, chunk) }
                } else {
                    val isSingleLine = txt.indexOf('\n') < 0 && txt.indexOf('\r') < 0
                    if (isSingleLine) {
                        sendKeyToSession(target, GhosttyNative.KEY_ACTION_PRESS, GhosttyNative.KEY_UNIDENTIFIED, 0, 0, txt) ||
                            writeBytesToSession(target, bytes)
                    } else {
                        pasteTextToSession(target, txt, false) || writeBytesToSession(target, bytes)
                    }
                }
                if (ok) {
                    scrollSessionToBottom(target)
                } else {
                    onWriteFailed("文本发送未完成：终端写入超时或连接已断开")
                }
            }
        },
        sendEnter = { mods ->
            val target = getSession()
            if (target != null) {
                dispatchOrdered(forceAsync = false) {
                    sendKeyToSession(target, GhosttyNative.KEY_ACTION_PRESS, GhosttyNative.KEY_ENTER, mods, 0, null)
                    scrollSessionToBottom(target)
                }
            }
        },
    ).apply {
        onModifiersConsumed = { onStickyChanged(false, false) }
    }

    fun createInputConnection(outAttrs: EditorInfo): InputConnection {
        lastFinishCommittedText = null
        lastFinishCommittedInBatch = false
        batchEditDepth = 0
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI
        val line = TerminalPromptInputEditor.extract(getSnapshot())
        val inGraceWindow = SystemClock.uptimeMillis() - lastInputCommitAtMs <= 350L
        val cur = if (inGraceWindow && line != null && lastSyncedCursor in 0..line.text.length) {
            lastSyncedCursor
        } else {
            line?.cursorOffset ?: 0
        }
        val dirSel = line?.let { imeSelection.clampedDirectionalRange(it.text.length) }
        if (dirSel != null) {
            outAttrs.initialSelStart = dirSel.first
            outAttrs.initialSelEnd = dirSel.second
        } else {
            outAttrs.initialSelStart = cur
            outAttrs.initialSelEnd = cur
        }
        return GhosttyInputConnection(view)
    }

    fun markExternalInput() {
        lastInputCommitAtMs = SystemClock.uptimeMillis()
    }

    fun notifyDirectCursorMove(targetOffset: Int, textLen: Int) {
        lastInputCommitAtMs = SystemClock.uptimeMillis()
        imeSelection.clear()
        lastSyncedCursor = targetOffset
        lastSyncedTextLen = textLen
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.updateSelection(view, targetOffset, targetOffset, -1, -1)
    }

    fun syncSelectionState(snap: TerminalSnapshot?) {
        if (composingText.isNotEmpty() || imeSelection.isActive || getSelectionAnchor().hasSelection) return
        if (SystemClock.uptimeMillis() - lastInputCommitAtMs <= 250L) return
        val line = TerminalPromptInputEditor.extract(snap) ?: return
        if (line.cursorOffset != lastSyncedCursor || line.text.length != lastSyncedTextLen) {
            lastSyncedCursor = line.cursorOffset
            lastSyncedTextLen = line.text.length
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.updateSelection(view, line.cursorOffset, line.cursorOffset, -1, -1)
        }
    }

    fun clearImeSelection() {
        if (imeSelection.anchor >= 0 || imeSelection.focus >= 0) {
            imeSelection.clear()
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val cur = TerminalPromptInputEditor.extract(getSnapshot())?.cursorOffset ?: 0
            lastSyncedCursor = cur
            lastSyncedTextLen = -1
            imm?.updateSelection(view, cur, cur, -1, -1)
        }
    }

    fun deleteActiveSelection(copyToClipboard: Boolean): Boolean {
        val s = getSession() ?: return false
        val snap = getSnapshot()
        val anchor = getSelectionAnchor()
        val resolved = resolveEditableSelection(snap, anchor) ?: return false
        val (line, selStart, selEnd) = resolved
        if (selEnd <= selStart) return false
        lastInputCommitAtMs = SystemClock.uptimeMillis()
        if (copyToClipboard) onCopyText(line.text.substring(selStart, selEnd))
        val bytes = TerminalPromptInputEditor.buildDeleteSelectionBytes(line, selStart, selEnd)
        if (bytes.isNotEmpty()) {
            s.writeBytes(bytes)
            s.scrollToBottom()
        }
        imeSelection.clear()
        onClearSelection()
        val curPos = selStart.coerceAtLeast(0)
        lastSyncedCursor = curPos
        lastSyncedTextLen = -1
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.updateSelection(view, curPos, curPos, -1, -1)
        onRefreshFrame()
        return true
    }

    private fun resolveEditableSelection(
        snap: TerminalSnapshot?,
        anchor: SelectionAnchorRect,
    ): Triple<PromptInputLine, Int, Int>? {
        val line = TerminalPromptInputEditor.extract(snap)
        if (line != null) {
            val imeRange = imeSelection.orderedRange(line.text.length)
            if (imeRange != null) {
                return Triple(line, imeRange.first, imeRange.second)
            }
        }
        return TerminalPromptInputEditor.editableSelection(snap, anchor)
    }

    fun showSoftKeyboard() {
        view.requestFocus()
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (imm != null) {
            imm.showSoftInput(view, 0)
        } else {
            SoftwareKeyboardControllerCompat(view).show()
        }
    }

    fun hideSoftKeyboard() {
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (imm != null) {
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } else {
            SoftwareKeyboardControllerCompat(view).hide()
        }
    }

    fun toggleSoftKeyboard() {
        val visible = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (visible) hideSoftKeyboard() else showSoftKeyboard()
    }

    private inner class GhosttyInputConnection(targetView: View) : BaseInputConnection(targetView, false) {
        override fun setComposingRegion(start: Int, end: Int): Boolean = false

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            val line = TerminalPromptInputEditor.extract(getSnapshot())
            val selStart = line?.let { imeSelection.orderedRange(it.text.length)?.first }
            return computeTextBeforeCursor(line, selStart, n)
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence {
            val line = TerminalPromptInputEditor.extract(getSnapshot())
            val selEnd = line?.let { imeSelection.orderedRange(it.text.length)?.second }
            return computeTextAfterCursor(line, selEnd, n)
        }

        override fun getSelectedText(flags: Int): CharSequence? {
            val snap = getSnapshot()
            val anchor = getSelectionAnchor()
            val ed = resolveEditableSelection(snap, anchor)
            if (ed != null) return ed.first.text.substring(ed.second, ed.third)
            return getSession()?.getSelectedText()?.takeIf { it.isNotEmpty() }
        }

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
            val snap = getSnapshot()
            val line = TerminalPromptInputEditor.extract(snap)
            val ed = resolveEditableSelection(snap, getSelectionAnchor())
            val dirSel = line?.let { imeSelection.clampedDirectionalRange(it.text.length) }
            val selStart = dirSel?.first ?: ed?.second ?: line?.cursorOffset ?: 0
            val selEnd = dirSel?.second ?: ed?.third ?: line?.cursorOffset ?: 0
            return ExtractedText().apply {
                text = line?.text.orEmpty()
                startOffset = 0
                selectionStart = selStart
                selectionEnd = selEnd
            }
        }

        override fun setSelection(start: Int, end: Int): Boolean {
            val line = TerminalPromptInputEditor.extract(getSnapshot()) ?: return true
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val range = imeSelection.set(start, end, line.text.length)
            if (range != null) {
                val (s, e) = range
                val coords = line.charRangeToViewportCoords(s, e)
                if (coords != null) {
                    onSelectRange(coords[0], coords[1], coords[2], coords[3])
                    imm?.updateSelection(view, imeSelection.anchor, imeSelection.focus, -1, -1)
                } else {
                    imeSelection.clear()
                    onClearSelection()
                }
            } else {
                val s = start.coerceIn(0, line.text.length)
                onClearSelection()
                val inGraceWindow = SystemClock.uptimeMillis() - lastInputCommitAtMs <= 350L
                if (composingText.isEmpty() && !inGraceWindow && s != line.cursorOffset) {
                    val moveBytes = TerminalPromptInputEditor.buildMoveCursorBytes(line, s)
                    if (moveBytes.isNotEmpty()) {
                        lastInputCommitAtMs = SystemClock.uptimeMillis()
                        getSession()?.writeBytes(moveBytes)
                    }
                    lastSyncedCursor = s
                    lastSyncedTextLen = line.text.length
                    imm?.updateSelection(view, s, s, -1, -1)
                } else {
                    val actual = if (inGraceWindow && lastSyncedCursor in 0..line.text.length) lastSyncedCursor else line.cursorOffset
                    lastSyncedCursor = actual
                    lastSyncedTextLen = line.text.length
                    imm?.updateSelection(view, actual, actual, -1, -1)
                }
            }
            return true
        }

        override fun performContextMenuAction(id: Int): Boolean {
            val line = TerminalPromptInputEditor.extract(getSnapshot())
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            return when (id) {
                android.R.id.selectAll -> {
                    if (line != null && line.text.isNotEmpty()) {
                        val coords = line.charRangeToViewportCoords(0, line.text.length)
                        if (coords != null) {
                            imeSelection.set(0, line.text.length, line.text.length)
                            onSelectRange(coords[0], coords[1], coords[2], coords[3])
                            imm?.updateSelection(view, 0, line.text.length, -1, -1)
                            return true
                        }
                    }
                    onSelectAllFallback()
                    true
                }
                android.R.id.copy -> {
                    val txt = getSelectedText(0)?.toString().orEmpty()
                    if (txt.isNotEmpty()) onCopyText(txt)
                    clearImeSelection()
                    onClearSelection()
                    true
                }
                android.R.id.cut -> {
                    if (!deleteActiveSelection(copyToClipboard = true)) {
                        val txt = getSession()?.getSelectedText().orEmpty()
                        if (txt.isNotEmpty()) onCopyText(txt)
                        clearImeSelection()
                        onClearSelection()
                    }
                    true
                }
                android.R.id.paste -> {
                    deleteActiveSelection(copyToClipboard = false)
                    onPasteClipboard()
                    true
                }
                else -> super.performContextMenuAction(id)
            }
        }

        override fun beginBatchEdit(): Boolean {
            batchEditDepth++
            super.beginBatchEdit()
            return true
        }

        override fun endBatchEdit(): Boolean {
            if (batchEditDepth > 0) batchEditDepth--
            if (batchEditDepth == 0) {
                lastFinishCommittedInBatch = false
            }
            super.endBatchEdit()
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val str = text?.toString() ?: ""
            if (str.isNotEmpty()) {
                lastFinishCommittedText = null
                lastFinishCommittedInBatch = false
            }
            composingText = str
            onInvalidate()
            return true
        }

        override fun finishComposingText(): Boolean {
            val pending = composingText
            if (pending.isNotEmpty()) {
                composingText = ""
                val now = clockMs()
                lastFinishCommittedText = pending
                lastFinishCommittedAtMs = now
                lastFinishCommittedInBatch = batchEditDepth > 0
                lastInputCommitAtMs = now
                deleteActiveSelection(copyToClipboard = false)
                translator.handleCommitText(pending)
                onInvalidate()
            }
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val wasComposing = composingText.isNotEmpty()
            composingText = ""
            val str = text?.toString() ?: ""
            val now = clockMs()
            val inSameBatchDedup = lastFinishCommittedInBatch && batchEditDepth > 0
            val inTimeWindowDedup = now - lastFinishCommittedAtMs <= FINISH_COMMIT_DEDUP_WINDOW_MS
            if (!wasComposing && str.isNotEmpty() &&
                lastFinishCommittedText == str &&
                (inSameBatchDedup || inTimeWindowDedup)
            ) {
                lastFinishCommittedText = null
                lastFinishCommittedInBatch = false
                onInvalidate()
                return true
            }
            lastFinishCommittedText = null
            lastFinishCommittedInBatch = false
            if (str.isEmpty()) {
                if (!wasComposing) {
                    deleteActiveSelection(copyToClipboard = false)
                }
                onInvalidate()
                return true
            }
            lastInputCommitAtMs = now
            deleteActiveSelection(copyToClipboard = false)
            translator.handleCommitText(str)
            onInvalidate()
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            lastFinishCommittedText = null
            lastInputCommitAtMs = clockMs()
            if (composingText.isNotEmpty() && (beforeLength > 0 || afterLength > 0)) {
                composingText = ""
                onInvalidate()
                return true
            }
            if (deleteActiveSelection(copyToClipboard = false)) {
                onInvalidate()
                return true
            }
            var handled = false
            if (beforeLength > 0) {
                val line = if (beforeLength > 1) TerminalPromptInputEditor.extract(getSnapshot()) else null
                if (line != null && line.isBoxedTui && line.cursorOffset > 0) {
                    var delStart = line.cursorOffset
                    repeat(beforeLength) {
                        if (delStart > 0) {
                            delStart = Character.offsetByCodePoints(line.text, delStart, -1)
                        }
                    }
                    val delBytes = TerminalPromptInputEditor.buildDeleteSelectionBytes(line, delStart, line.cursorOffset)
                    if (delBytes.isNotEmpty()) {
                        getSession()?.let { s ->
                            s.writeBytes(delBytes)
                            s.scrollToBottom()
                        }
                    }
                    if (translator.currentMods() != 0) translator.clearModifiers()
                } else {
                    translator.handleDeleteSurroundingText(beforeLength, composingEmpty = true)
                }
                handled = true
            }
            if (afterLength > 0) {
                val mods = translator.currentMods()
                if (mods != 0) translator.clearModifiers()
                getSession()?.let { s ->
                    repeat(afterLength) {
                        s.sendKey(GhosttyNative.KEY_ACTION_PRESS, GhosttyNative.KEY_DELETE, mods)
                    }
                }
                handled = true
            }
            return if (handled) true else super.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            return if (beforeLength > 0 || afterLength > 0) deleteSurroundingText(beforeLength, afterLength)
            else super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            val isNavKey = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                event.keyCode == KeyEvent.KEYCODE_MOVE_HOME ||
                event.keyCode == KeyEvent.KEYCODE_MOVE_END
            if (isNavKey && event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val line = TerminalPromptInputEditor.extract(getSnapshot())
                    if (line != null && line.text.isNotEmpty()) {
                        val hasActive = imeSelection.orderedRange(line.text.length) != null
                        val anchor = if (hasActive) imeSelection.anchor.coerceIn(0, line.text.length) else line.cursorOffset
                        val focus = if (hasActive) imeSelection.focus.coerceIn(0, line.text.length) else line.cursorOffset
                        val nextFocus = stepSelectionFocusByKeyCode(line.text, focus, event.keyCode)
                        if (nextFocus != null) {
                            setSelection(anchor, nextFocus)
                            lastInputCommitAtMs = SystemClock.uptimeMillis()
                            return true
                        }
                    }
                } else if (event.action == KeyEvent.ACTION_UP) {
                    return true
                }
            }
            if (event.action == KeyEvent.ACTION_DOWN &&
                imeSelection.isActive &&
                !event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
            ) {
                val line = TerminalPromptInputEditor.extract(getSnapshot())
                val range = if (line != null) imeSelection.orderedRange(line.text.length) else null
                if (line != null && range != null) {
                    val target = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) range.first else range.second
                    imeSelection.clear()
                    onClearSelection()
                    val moveBytes = TerminalPromptInputEditor.buildMoveCursorBytes(line, target)
                    if (moveBytes.isNotEmpty()) {
                        getSession()?.let { s ->
                            s.writeBytes(moveBytes)
                            s.scrollToBottom()
                        }
                    }
                    lastInputCommitAtMs = SystemClock.uptimeMillis()
                    lastSyncedCursor = target
                    lastSyncedTextLen = line.text.length
                    val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.updateSelection(view, target, target, -1, -1)
                    return true
                }
            }
            if (event.action == KeyEvent.ACTION_DOWN) {
                lastInputCommitAtMs = SystemClock.uptimeMillis()
                lastFinishCommittedText = null
                lastFinishCommittedInBatch = false
            }
            if (event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_DEL || event.keyCode == KeyEvent.KEYCODE_FORWARD_DEL) &&
                deleteActiveSelection(copyToClipboard = false)
            ) {
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && hardwareKeyboard.onKeyDown(event.keyCode, event)) return true
            if (event.action == KeyEvent.ACTION_UP && hardwareKeyboard.onKeyUp(event.keyCode, event)) return true
            return super.sendKeyEvent(event)
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            lastInputCommitAtMs = SystemClock.uptimeMillis()
            getSession()?.sendKey(GhosttyNative.KEY_ACTION_PRESS, GhosttyNative.KEY_ENTER, translator.currentMods())
            translator.clearModifiers()
            return true
        }
    }

    companion object {
        private const val FINISH_COMMIT_DEDUP_WINDOW_MS = 150L
        private val defaultWriteExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "MarksImeWrite").apply { isDaemon = true }
        }
    }
}
