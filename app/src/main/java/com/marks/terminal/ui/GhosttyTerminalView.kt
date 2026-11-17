package com.marks.terminal.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ActionMode
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import com.marks.terminal.vt.GhosttyKeyMapper
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.TerminalSnapshot
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
        if (beforeLength <= 0) return false
        if (!composingEmpty) return false
        val mods = consumeStickyMods()
        repeat(beforeLength) { sendBackspace(mods) }
        return true
    }

    fun handleCommitText(text: CharSequence): Boolean {
        val str = text.toString()
        if (str.isEmpty()) return true
        val mods = consumeStickyMods()
        if (mods != 0 && str.codePointCount(0, str.length) == 1) {
            val cp = str.codePointAt(0)
            sendKeyCodePoint(cp, mods, str)
        } else {
            commitPlainText(str)
        }
        return true
    }

    private fun consumeStickyMods(): Int {
        var mods = 0
        if (stickyCtrl) mods = mods or GhosttyNative.MOD_CTRL
        if (stickyAlt) mods = mods or GhosttyNative.MOD_ALT
        if (mods != 0) {
            stickyCtrl = false
            stickyAlt = false
            onModifiersConsumed?.invoke()
        }
        return mods
    }
}

object TerminalUrlDetector {
    private val urlRegex = Regex("""https?://[^\s<>"{}|\\^`\[\]]+""")

    fun findFirstUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = urlRegex.find(text) ?: return null
        return m.value.trimEnd('.', ',', ';', ')', ']')
    }
}

class GhosttyTerminalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onTerminalResize: ((cols: Int, rows: Int, cellW: Int, cellH: Int) -> Unit)? = null
    var onStickyModifiersChanged: ((ctrl: Boolean, alt: Boolean) -> Unit)? = null
    var onRequestOpenDrawer: (() -> Unit)? = null
    var onFontSizeChanged: ((Float) -> Unit)? = null

    private var session: GhosttySession? = null
    private var snapshot: TerminalSnapshot? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var fontSizeSp = 13.5f
    private var cellWidth = 18f
    private var cellHeight = 36f
    private var baselineOffset = 28f

    private var cols = 80
    private var rows = 24
    private var pendingResizeRunnable: Runnable? = null
    private var imeAnimating = false
    private var isScaling = false
    private val exclusionRects = listOf(Rect())

    private var edgeSwipeStartX = 0f
    private var edgeSwipeStartY = 0f
    private var trackingLeftEdgeSwipe = false
    private var edgeSwipeTriggered = false

    private var composingText: String = ""
    private var selectionMode = false
    private var actionMode: ActionMode? = null
    private var scrollAccumY = 0f

    private var rowBatchChars = CharArray(512)
    private val singleCharBuf = CharArray(1)

    private val bgPaint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.MONOSPACE
    }
    private val boldTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val italicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
    private val boldItalicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC)
    private val decorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val composingUnderlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = 0xFF58A6FF.toInt()
    }
    private val composingTextPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = 0xFFE6EDF3.toInt()
    }
    private val scrollBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x558B949E }
    private val curlyPath = Path()
    private val dashEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)

    private val imeTranslator = ImeInputTranslator(
        sendBackspace = { mods ->
            session?.sendKey(GhosttyNative.KEY_ACTION_PRESS, GhosttyNative.KEY_BACKSPACE, mods)
        },
        sendKeyCodePoint = { cp, mods, txt ->
            val lower = Character.toLowerCase(cp)
            val gk = if (lower in 'a'.code..'z'.code) GhosttyNative.KEY_A + (lower - 'a'.code)
            else GhosttyNative.KEY_UNIDENTIFIED
            session?.sendKey(GhosttyNative.KEY_ACTION_PRESS, gk, mods, lower, txt)
        },
        commitPlainText = { txt ->
            session?.let { s ->
                s.writeBytes(txt.toByteArray(Charsets.UTF_8))
                s.scrollToBottom()
            }
        },
    )

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                scrollAccumY = 0f
                pendingResizeRunnable?.let { mainHandler.removeCallbacks(it) }
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setFontSizeSp((fontSizeSp * detector.scaleFactor).coerceIn(8f, 32f), deferResize = true)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
                scrollAccumY = 0f
                scheduleDebouncedResize()
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (selectionMode) {
                    exitSelectionMode()
                    return true
                }
                val s = session ?: return true
                val snap = snapshot
                if (snap != null && snap.isMouseTracking) {
                    s.sendMouse(
                        GhosttyNative.MOUSE_ACTION_PRESS,
                        GhosttyNative.MOUSE_BUTTON_LEFT,
                        currentStickyMods(),
                        e.x, e.y, width, height,
                    )
                    s.sendMouse(
                        GhosttyNative.MOUSE_ACTION_RELEASE,
                        GhosttyNative.MOUSE_BUTTON_LEFT,
                        currentStickyMods(),
                        e.x, e.y, width, height,
                    )
                } else {
                    showSoftKeyboard()
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                val s = session ?: return
                val col = (e.x / cellWidth).toInt().coerceIn(0, max(0, cols - 1))
                val row = (e.y / cellHeight).toInt().coerceIn(0, max(0, rows - 1))
                s.selectionGesture(GhosttyNative.SEL_PRESS, col, row, e.x, e.y, height)
                s.selectionGesture(GhosttyNative.SEL_DEEP_PRESS, col, row, e.x, e.y, height)
                selectionMode = true
                refreshFrame(forceFull = true)
                showSelectionActionMode(row)
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float,
            ): Boolean {
                val s = session ?: return false
                if (selectionMode) {
                    val col = (e2.x / cellWidth).toInt().coerceIn(0, max(0, cols - 1))
                    val row = (e2.y / cellHeight).toInt().coerceIn(0, max(0, rows - 1))
                    s.selectionGesture(GhosttyNative.SEL_DRAG, col, row, e2.x, e2.y, height)
                    refreshFrame(forceFull = true)
                    return true
                }
                scrollAccumY += distanceY
                val stepPx = max(1f, cellHeight)
                val lines = (scrollAccumY / stepPx).toInt()
                if (lines != 0) {
                    scrollAccumY -= lines * stepPx
                    val snap = snapshot
                    if (snap != null && snap.isMouseTracking) {
                        val btn = if (lines > 0) GhosttyNative.MOUSE_BUTTON_FIVE else GhosttyNative.MOUSE_BUTTON_FOUR
                        repeat(abs(lines)) {
                            s.sendMouse(
                                GhosttyNative.MOUSE_ACTION_PRESS, btn, 0,
                                e2.x, e2.y, width, height,
                            )
                        }
                    } else if (snap != null && snap.isAltScreen) {
                        val key = if (lines > 0) GhosttyNative.KEY_ARROW_DOWN else GhosttyNative.KEY_ARROW_UP
                        repeat(abs(lines)) {
                            s.sendKey(GhosttyNative.KEY_ACTION_PRESS, key, 0)
                        }
                    } else {
                        s.scrollDelta(lines)
                    }
                }
                return true
            }
        },
    )

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        updateFontMetrics()
        imeTranslator.onModifiersConsumed = {
            onStickyModifiersChanged?.invoke(false, false)
        }

        ViewCompat.setWindowInsetsAnimationCallback(
            this,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        imeAnimating = true
                    }
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>,
                ): WindowInsetsCompat = insets

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        imeAnimating = false
                        scheduleDebouncedResize()
                    }
                }
            },
        )
    }

    fun attachSession(newSession: GhosttySession?) {
        session?.onDirty = null
        session = newSession
        if (newSession != null) {
            newSession.onDirty = { postInvalidateOnAnimation() }
            if (cols > 0 && rows > 0) {
                newSession.resize(cols, rows, cellWidth.roundToInt(), cellHeight.roundToInt())
                onTerminalResize?.invoke(cols, rows, cellWidth.roundToInt(), cellHeight.roundToInt())
            }
            snapshot = newSession.updateSnapshot(forceFull = true)
        } else {
            snapshot = null
        }
        postInvalidateOnAnimation()
    }

    fun refreshFrame(forceFull: Boolean = false) {
        val s = session ?: return
        val updated = s.updateSnapshot(forceFull)
        if (updated != null) snapshot = updated
        invalidate()
    }

    fun setStickyModifiers(ctrl: Boolean, alt: Boolean) {
        imeTranslator.stickyCtrl = ctrl
        imeTranslator.stickyAlt = alt
    }

    fun setFontSizeSp(sp: Float) {
        setFontSizeSp(sp, deferResize = false)
    }

    private fun setFontSizeSp(sp: Float, deferResize: Boolean) {
        val clamped = sp.coerceIn(8f, 32f)
        if (abs(clamped - fontSizeSp) < 0.05f) return
        fontSizeSp = clamped
        updateFontMetrics()
        onFontSizeChanged?.invoke(fontSizeSp)
        if (!deferResize && !isScaling) {
            scheduleDebouncedResize()
        }
        invalidate()
    }

    fun sendSpecialKey(ghosttyKey: Int, extraMods: Int = 0) {
        val s = session ?: return
        val mods = currentStickyMods() or extraMods
        s.sendKey(GhosttyNative.KEY_ACTION_PRESS, ghosttyKey, mods)
        if (imeTranslator.stickyCtrl || imeTranslator.stickyAlt) {
            imeTranslator.stickyCtrl = false
            imeTranslator.stickyAlt = false
            onStickyModifiersChanged?.invoke(false, false)
        }
    }

    fun sendTextOrKey(text: String) {
        imeTranslator.handleCommitText(text)
    }

    fun toggleSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        requestFocus()
        @Suppress("DEPRECATION")
        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
    }

    fun showSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        requestFocus()
        imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun currentStickyMods(): Int {
        var mods = 0
        if (imeTranslator.stickyCtrl) mods = mods or GhosttyNative.MOD_CTRL
        if (imeTranslator.stickyAlt) mods = mods or GhosttyNative.MOD_ALT
        return mods
    }

    private fun updateFontMetrics() {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSizeSp, resources.displayMetrics)
        textPaint.textSize = px
        composingTextPaint.textSize = px
        val fm = textPaint.fontMetrics
        cellWidth = max(4f, textPaint.measureText("M"))
        cellHeight = max(8f, kotlin.math.ceil((fm.descent - fm.ascent + fm.leading).toDouble()).toFloat())
        baselineOffset = -fm.ascent
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scheduleDebouncedResize()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val exclW = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 32f, resources.displayMetrics).toInt()
        exclusionRects[0].set(0, 0, exclW, ((bottom - top) * 0.6f).toInt())
        systemGestureExclusionRects = exclusionRects
    }

    private fun scheduleDebouncedResize() {
        pendingResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        if (width <= 0 || height <= 0 || imeAnimating || isScaling) return
        val r = Runnable {
            if (imeAnimating || isScaling || width <= 0 || height <= 0) return@Runnable
            val newCols = max(10, floor((width / cellWidth).toDouble()).toInt())
            val newRows = max(4, floor((height / cellHeight).toDouble()).toInt())
            if (newCols != cols || newRows != rows) {
                cols = newCols
                rows = newRows
                val cw = cellWidth.roundToInt()
                val ch = cellHeight.roundToInt()
                session?.resize(cols, rows, cw, ch)
                onTerminalResize?.invoke(cols, rows, cw, ch)
                refreshFrame(forceFull = true)
            }
        }
        pendingResizeRunnable = r
        mainHandler.postDelayed(r, 80L)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return GhosttyInputConnection(this)
    }

    private inner class GhosttyInputConnection(targetView: View) : BaseInputConnection(targetView, false) {
        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            return if (n > 0) " " else ""
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composingText = text?.toString() ?: ""
            invalidate()
            return true
        }

        override fun finishComposingText(): Boolean {
            if (composingText.isNotEmpty()) {
                composingText = ""
                invalidate()
            }
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composingText = ""
            val str = text?.toString() ?: ""
            if (str.isNotEmpty()) {
                imeTranslator.handleCommitText(str)
            }
            invalidate()
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0) {
                if (composingText.isNotEmpty()) {
                    composingText = ""
                    invalidate()
                }
                imeTranslator.handleDeleteSurroundingText(beforeLength, composingEmpty = true)
                return true
            }
            return super.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0) {
                return deleteSurroundingText(beforeLength, afterLength)
            }
            return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (handleAndroidKeyEvent(event)) return true
            }
            return super.sendKeyEvent(event)
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            session?.sendKey(GhosttyNative.KEY_ACTION_PRESS, GhosttyNative.KEY_ENTER, currentStickyMods())
            return true
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleAndroidKeyEvent(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun handleAndroidKeyEvent(event: KeyEvent): Boolean {
        val s = session ?: return false
        val sticky = currentStickyMods()
        val mods = GhosttyKeyMapper.mapAndroidMods(
            event.metaState,
            imeTranslator.stickyCtrl,
            imeTranslator.stickyAlt,
        )
        val gk = GhosttyKeyMapper.mapAndroidKeyCode(event.keyCode)
        val unicode = event.getUnicodeChar(event.metaState and KeyEvent.META_CTRL_ON.inv() and KeyEvent.META_ALT_ON.inv())
        val utf = if (unicode >= 0x20 && unicode != 0x7f) String(Character.toChars(unicode)) else null

        if (gk != GhosttyNative.KEY_UNIDENTIFIED || utf != null) {
            val unshifted = if (unicode > 0) Character.toLowerCase(unicode) else 0
            s.sendKey(GhosttyNative.KEY_ACTION_PRESS, gk, mods, unshifted, utf)
            if (sticky != 0) {
                imeTranslator.stickyCtrl = false
                imeTranslator.stickyAlt = false
                onStickyModifiersChanged?.invoke(false, false)
            }
            return true
        }
        return false
    }

    private fun dpToPx(dp: Float): Float {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val edgeThresholdPx = dpToPx(24f)
        val swipeTriggerPx = dpToPx(36f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                edgeSwipeStartX = event.x
                edgeSwipeStartY = event.y
                edgeSwipeTriggered = false
                trackingLeftEdgeSwipe = event.pointerCount == 1 && event.x < edgeThresholdPx
                if (!trackingLeftEdgeSwipe) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                trackingLeftEdgeSwipe = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
        }

        scaleDetector.onTouchEvent(event)
        if (isScaling || scaleDetector.isInProgress) {
            trackingLeftEdgeSwipe = false
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (trackingLeftEdgeSwipe && !edgeSwipeTriggered && event.pointerCount == 1) {
                    val dx = event.x - edgeSwipeStartX
                    val dy = event.y - edgeSwipeStartY
                    if (dx > swipeTriggerPx && abs(dx) > abs(dy) * 1.5f) {
                        edgeSwipeTriggered = true
                        trackingLeftEdgeSwipe = false
                        onRequestOpenDrawer?.invoke()
                        return true
                    }
                    if (abs(dy) > swipeTriggerPx && abs(dy) > abs(dx)) {
                        trackingLeftEdgeSwipe = false
                    }
                }
                if (edgeSwipeTriggered) return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (edgeSwipeTriggered) {
                    edgeSwipeTriggered = false
                    trackingLeftEdgeSwipe = false
                    scrollAccumY = 0f
                    return true
                }
                trackingLeftEdgeSwipe = false
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    scrollAccumY = 0f
                    if (selectionMode) {
                        val col = (event.x / cellWidth).toInt().coerceIn(0, max(0, cols - 1))
                        val row = (event.y / cellHeight).toInt().coerceIn(0, max(0, rows - 1))
                        session?.selectionGesture(GhosttyNative.SEL_RELEASE, col, row, event.x, event.y, height)
                    }
                }
            }
        }
        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    private fun exitSelectionMode() {
        selectionMode = false
        actionMode?.finish()
        actionMode = null
        session?.clearSelection()
        refreshFrame(forceFull = true)
    }

    private fun showSelectionActionMode(anchorRow: Int) {
        actionMode?.finish()
        val selected = session?.getSelectedText()
        val url = TerminalUrlDetector.findFirstUrl(selected ?: extractRowText(anchorRow))
        actionMode = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, 1, 0, "复制")
                menu.add(0, 2, 1, "粘贴")
                if (url != null) menu.add(0, 3, 2, "打开链接")
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                return when (item.itemId) {
                    1 -> {
                        val txt = session?.getSelectedText()
                        if (!txt.isNullOrEmpty()) {
                            cm?.setPrimaryClip(ClipData.newPlainText("MarkS", txt))
                        }
                        exitSelectionMode()
                        true
                    }
                    2 -> {
                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                        if (!clip.isNullOrEmpty()) session?.pasteText(clip, isClipboard = true)
                        exitSelectionMode()
                        true
                    }
                    3 -> {
                        if (url != null) {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            }
                        }
                        exitSelectionMode()
                        true
                    }
                    else -> false
                }
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                actionMode = null
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val y = (anchorRow * cellHeight).toInt().coerceIn(0, max(1, height - 40))
                outRect.set(0, y, width, (y + cellHeight).toInt().coerceAtMost(height))
            }
        }, ActionMode.TYPE_FLOATING)
    }

    private fun extractRowText(row: Int): String {
        val snap = snapshot ?: return ""
        if (row < 0 || row >= snap.rows) return ""
        val sb = StringBuilder(snap.cols)
        for (c in 0 until snap.cols) {
            val v = snap.cellCodepointOrPool(row, c)
            if (v > 0) sb.appendCodePoint(v)
            else if (v < 0) sb.append(snap.readGraphemeFromPool(v))
            else sb.append(' ')
        }
        return sb.toString()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = session
        if (s != null && !s.isRenderHeld()) {
            val updated = s.updateSnapshot(forceFull = false)
            if (updated != null) snapshot = updated
        }

        val snap = snapshot
        if (snap == null) {
            canvas.drawColor(0xFF0D1117.toInt())
            return
        }

        val defBg = snap.defaultBgArgb
        canvas.drawColor(defBg)

        val snapRows = snap.rows
        val snapCols = snap.cols
        val cw = cellWidth
        val ch = cellHeight

        // 1. Background spans (merged horizontally for 144Hz speed)
        for (r in 0 until snapRows) {
            val rowTop = r * ch
            var c = 0
            while (c < snapCols) {
                val flags = snap.cellFlags(r, c)
                val bg = resolveCellBg(snap, r, c, flags)
                var end = c + 1
                while (end < snapCols) {
                    val nf = snap.cellFlags(r, end)
                    if (resolveCellBg(snap, r, end, nf) != bg) break
                    end++
                }
                if (bg != defBg) {
                    bgPaint.color = bg
                    canvas.drawRect(c * cw, rowTop, end * cw, rowTop + ch, bgPaint)
                }
                c = end
            }
        }

        // 2. Foreground glyphs, procedural Box-Drawing/Braille, and text decorations
        if (rowBatchChars.size < snapCols) {
            rowBatchChars = CharArray(snapCols)
        }
        for (r in 0 until snapRows) {
            val rowTop = r * ch
            val rowBaseline = rowTop + baselineOffset
            var batchLen = 0
            var batchStartCol = 0
            var batchFg = 0
            var batchBold = false
            var batchItalic = false

            fun flushBatch() {
                while (batchLen > 0 && rowBatchChars[batchLen - 1] == ' ') {
                    batchLen--
                }
                if (batchLen > 0) {
                    applyTextTypeface(batchBold, batchItalic)
                    textPaint.color = batchFg
                    canvas.drawText(rowBatchChars, 0, batchLen, batchStartCol * cw, rowBaseline, textPaint)
                }
                batchLen = 0
            }

            for (c in 0 until snapCols) {
                val flags = snap.cellFlags(r, c)
                val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
                if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL ||
                    wide == GhosttyNative.CELL_WIDE_SPACER_HEAD
                ) {
                    flushBatch()
                    continue
                }

                var fg = snap.cellFgArgb(r, c)
                if ((flags and GhosttyNative.SNAP_FLAG_INVERSE) != 0) {
                    fg = snap.cellBgArgb(r, c)
                }
                if ((flags and GhosttyNative.SNAP_FLAG_FAINT) != 0) {
                    fg = (fg and 0x00FFFFFF) or 0x99000000.toInt()
                }

                val cellX = c * cw
                val spanW = if (wide == GhosttyNative.CELL_WIDE_WIDE) cw * 2f else cw
                val cpOrPool = snap.cellCodepointOrPool(r, c)
                val isBold = (flags and GhosttyNative.SNAP_FLAG_BOLD) != 0
                val isItalic = (flags and GhosttyNative.SNAP_FLAG_ITALIC) != 0

                if ((flags and GhosttyNative.SNAP_FLAG_INVISIBLE) == 0 && cpOrPool != 0) {
                    if (wide == GhosttyNative.CELL_WIDE_NARROW && cpOrPool in 0x20..0x7E) {
                        if (batchLen > 0) {
                            if (fg == batchFg && isBold == batchBold && isItalic == batchItalic) {
                                rowBatchChars[batchLen++] = cpOrPool.toChar()
                            } else {
                                flushBatch()
                                if (cpOrPool != 0x20) {
                                    batchStartCol = c
                                    batchFg = fg
                                    batchBold = isBold
                                    batchItalic = isItalic
                                    rowBatchChars[0] = cpOrPool.toChar()
                                    batchLen = 1
                                }
                            }
                        } else if (cpOrPool != 0x20) {
                            batchStartCol = c
                            batchFg = fg
                            batchBold = isBold
                            batchItalic = isItalic
                            rowBatchChars[0] = cpOrPool.toChar()
                            batchLen = 1
                        }
                    } else {
                        flushBatch()
                        if (cpOrPool > 0 && BoxDrawingRenderer.isProcedural(cpOrPool)) {
                            BoxDrawingRenderer.draw(canvas, cpOrPool, cellX, rowTop, spanW, ch, fg, decorPaint)
                        } else if (cpOrPool != 0x20) {
                            applyTextTypeface(isBold, isItalic)
                            textPaint.color = fg
                            if (cpOrPool in 1..0xFFFF && !Character.isSurrogate(cpOrPool.toChar())) {
                                singleCharBuf[0] = cpOrPool.toChar()
                                val drawX = if (wide == GhosttyNative.CELL_WIDE_WIDE) {
                                    val adv = textPaint.measureText(singleCharBuf, 0, 1)
                                    cellX + max(0f, (spanW - adv) * 0.5f)
                                } else {
                                    cellX
                                }
                                canvas.drawText(singleCharBuf, 0, 1, drawX, rowBaseline, textPaint)
                            } else {
                                val textStr = if (cpOrPool > 0) {
                                    String(Character.toChars(cpOrPool))
                                } else {
                                    snap.readGraphemeFromPool(cpOrPool)
                                }
                                if (textStr.isNotEmpty() && textStr != " ") {
                                    val drawX = if (wide == GhosttyNative.CELL_WIDE_WIDE) {
                                        val adv = textPaint.measureText(textStr)
                                        cellX + max(0f, (spanW - adv) * 0.5f)
                                    } else {
                                        cellX
                                    }
                                    canvas.drawText(textStr, drawX, rowBaseline, textPaint)
                                }
                            }
                        }
                    }
                } else {
                    flushBatch()
                }

                // Underlines, strikethrough, overline
                val ulStyle = (flags ushr GhosttyNative.SNAP_FLAG_UL_SHIFT) and 0x7
                if (ulStyle != 0) {
                    val ulRaw = snap.cellUnderlineArgb(r, c)
                    decorPaint.color = if (ulRaw != 0) ulRaw else fg
                    decorPaint.style = Paint.Style.STROKE
                    decorPaint.strokeWidth = max(1.5f, ch * 0.06f)
                    val uly = rowBaseline + max(2f, ch * 0.08f)
                    drawUnderline(canvas, ulStyle, cellX, uly, spanW)
                }
                if ((flags and GhosttyNative.SNAP_FLAG_STRIKETHROUGH) != 0) {
                    decorPaint.color = fg
                    decorPaint.style = Paint.Style.STROKE
                    decorPaint.strokeWidth = max(1.5f, ch * 0.06f)
                    decorPaint.pathEffect = null
                    val sy = rowTop + ch * 0.52f
                    canvas.drawLine(cellX, sy, cellX + spanW, sy, decorPaint)
                }
                if ((flags and GhosttyNative.SNAP_FLAG_OVERLINE) != 0) {
                    decorPaint.color = fg
                    decorPaint.style = Paint.Style.STROKE
                    decorPaint.strokeWidth = max(1.5f, ch * 0.06f)
                    decorPaint.pathEffect = null
                    canvas.drawLine(cellX, rowTop + 1f, cellX + spanW, rowTop + 1f, decorPaint)
                }
            }
            flushBatch()
        }

        // 3. Cursor
        val cx = snap.cursorX
        val cy = snap.cursorY
        if (snap.cursorVisible && cx in 0 until snapCols && cy in 0 until snapRows) {
            val cColor = if (snap.cursorColorArgb != 0) snap.cursorColorArgb else 0xFF58A6FF.toInt()
            val cLeft = cx * cw
            val cTop = cy * ch
            val cellWide = (snap.cellFlags(cy, cx) ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
            val cWidth = if (cellWide == GhosttyNative.CELL_WIDE_WIDE || snap.cursorWideTail) cw * 2f else cw
            cursorPaint.color = cColor
            when (snap.cursorStyle) {
                GhosttyNative.CURSOR_BAR -> {
                    cursorPaint.style = Paint.Style.FILL
                    canvas.drawRect(cLeft, cTop, cLeft + max(3f, cw * 0.14f), cTop + ch, cursorPaint)
                }
                GhosttyNative.CURSOR_UNDERLINE -> {
                    cursorPaint.style = Paint.Style.FILL
                    canvas.drawRect(cLeft, cTop + ch - max(3f, ch * 0.12f), cLeft + cWidth, cTop + ch, cursorPaint)
                }
                GhosttyNative.CURSOR_BLOCK_HOLLOW -> {
                    cursorPaint.style = Paint.Style.STROKE
                    cursorPaint.strokeWidth = 2f
                    canvas.drawRect(cLeft + 1f, cTop + 1f, cLeft + cWidth - 1f, cTop + ch - 1f, cursorPaint)
                }
                else -> {
                    cursorPaint.style = Paint.Style.FILL
                    cursorPaint.alpha = 140
                    canvas.drawRect(cLeft, cTop, cLeft + cWidth, cTop + ch, cursorPaint)
                    cursorPaint.alpha = 255
                }
            }
        }

        // 4. Inline IME composing text at cursor (only when hardware cursor is visible)
        if (snap.cursorVisible && composingText.isNotEmpty() && cx in 0 until snapCols && cy in 0 until snapRows) {
            val textW = composingTextPaint.measureText(composingText)
            val bx = (cx * cw).coerceIn(0f, max(0f, width - textW))
            val by = cy * ch
            bgPaint.color = resolveCellBg(snap, cy, cx, snap.cellFlags(cy, cx))
            canvas.drawRect(bx, by, bx + textW, by + ch, bgPaint)
            composingTextPaint.color = snap.defaultFgArgb
            canvas.drawText(composingText, bx, by + baselineOffset, composingTextPaint)
            val ulY = by + ch - max(1.5f, ch * 0.06f)
            composingUnderlinePaint.strokeWidth = max(2f, ch * 0.07f)
            canvas.drawLine(bx, ulY, bx + textW, ulY, composingUnderlinePaint)
        }

        // 5. Scrollbar indicator when scrolled back or history exists
        if (snap.scrollTotal > snap.scrollLen && snap.scrollTotal > 0) {
            val viewH = height.toFloat()
            val thumbH = max(24f, viewH * (snap.scrollLen.toFloat() / snap.scrollTotal))
            val maxScroll = max(1, snap.scrollTotal - snap.scrollLen)
            val frac = snap.scrollOffset.toFloat() / maxScroll
            val thumbY = frac * (viewH - thumbH)
            canvas.drawRoundRect(
                RectF(width - 8f, thumbY, width - 2f, thumbY + thumbH),
                3f, 3f, scrollBarPaint,
            )
        }
    }

    private fun applyTextTypeface(isBold: Boolean, isItalic: Boolean) {
        textPaint.typeface = when {
            isBold && isItalic -> boldItalicTypeface
            isBold -> boldTypeface
            isItalic -> italicTypeface
            else -> Typeface.MONOSPACE
        }
    }

    private fun resolveCellBg(snap: TerminalSnapshot, r: Int, c: Int, flags: Int): Int {
        val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL && c > 0) {
            return resolveCellBgSimple(snap, r, c - 1, snap.cellFlags(r, c - 1))
        }
        return resolveCellBgSimple(snap, r, c, flags)
    }

    private fun resolveCellBgSimple(snap: TerminalSnapshot, r: Int, c: Int, flags: Int): Int {
        if ((flags and GhosttyNative.SNAP_FLAG_SELECTED) != 0) return 0xFF264F78.toInt()
        return if ((flags and GhosttyNative.SNAP_FLAG_INVERSE) != 0) {
            snap.cellFgArgb(r, c)
        } else {
            snap.cellBgArgb(r, c)
        }
    }

    private fun drawUnderline(canvas: Canvas, style: Int, x: Float, y: Float, w: Float) {
        decorPaint.pathEffect = when (style) {
            4, 5 -> dashEffect // dotted / dashed
            else -> null
        }
        when (style) {
            2 -> { // double
                canvas.drawLine(x, y - 1.5f, x + w, y - 1.5f, decorPaint)
                canvas.drawLine(x, y + 2f, x + w, y + 2f, decorPaint)
            }
            3 -> { // curly
                curlyPath.reset()
                val step = max(4f, w * 0.25f)
                curlyPath.moveTo(x, y)
                var px = x
                var up = true
                while (px < x + w) {
                    val nx = min(x + w, px + step)
                    val mid = (px + nx) * 0.5f
                    curlyPath.quadTo(mid, if (up) y - 3f else y + 3f, nx, y)
                    up = !up
                    px = nx
                }
                canvas.drawPath(curlyPath, decorPaint)
            }
            else -> canvas.drawLine(x, y, x + w, y, decorPaint)
        }
        decorPaint.pathEffect = null
    }
}
