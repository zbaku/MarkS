package com.marks.terminal.ui.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import com.marks.terminal.ui.ExtraKeyAction
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.TerminalSnapshot
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Modular terminal View shell owning font metrics, WindowInsetsAnimationCompat
 * 80ms debounced resize, left-edge gesture exclusion, and collaborator delegation.
 */
class GhosttyTerminalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onTerminalResize: ((cols: Int, rows: Int, cellW: Int, cellH: Int) -> Unit)? = null
    var onStickyModifiersChanged: ((ctrl: Boolean, alt: Boolean) -> Unit)? = null
    var onRequestOpenDrawer: (() -> Unit)? = null
    var onDrawerDragDelta: ((totalDxPx: Float) -> Unit)? = null
    var onDrawerDragFinished: ((shouldOpen: Boolean) -> Unit)? = null
    var onFontSizeChanged: ((Float) -> Unit)? = null
    var onSelectionChanged: ((SelectionAnchorRect) -> Unit)? = null
    var onScrolledOffBottomChanged: ((Boolean) -> Unit)? = null
    var onSearchShortcut: (() -> Unit)? = null
    var onJumpToBottomShortcut: (() -> Unit)? = null

    private var session: GhosttySession? = null
    private var snapshot: TerminalSnapshot? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var fontSizeSp = 13.0f
    private var cellWidth = 18f
    private var cellHeight = 36f
    private var baselineOffset = 28f
    private var cols = 80
    private var rows = 24
    private var pendingResizeRunnable: Runnable? = null
    private var imeAnimating = false
    private val exclusionRects = listOf(Rect())
    private var searchHighlights: IntArray? = null
    private var lastScrolledOffBottom = false

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.MONOSPACE
    }
    private val composingTextPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = 0xFFE2E6ED.toInt()
    }

    private val selection = TerminalSelectionController { anchor -> onSelectionChanged?.invoke(anchor) }
    private val renderer = TerminalCanvasRenderer(textPaint, composingTextPaint)

    val hardwareKeyboard: HardwareKeyboardController = HardwareKeyboardController(
        sendKey = { action, gk, mods, cp, utf ->
            val s = session ?: return@HardwareKeyboardController false
            val ok = s.sendKey(action, gk, mods, cp, utf)
            s.scrollToBottom()
            ok
        },
        sendText = { txt ->
            session?.let { s ->
                s.writeBytes(txt.toByteArray(Charsets.UTF_8))
                s.scrollToBottom()
            }
        },
        onOpenSearch = { onSearchShortcut?.invoke() },
        onJumpToBottom = {
            session?.scrollToBottom()
            onJumpToBottomShortcut?.invoke()
            refreshFrame(forceFull = true)
        },
        getStickyMods = { imeBridge.translator.currentMods() },
        clearStickyMods = { imeBridge.translator.clearModifiers() },
    )

    private val imeBridge: TerminalImeBridge = TerminalImeBridge(
        view = this,
        getSession = { session },
        hardwareKeyboard = hardwareKeyboard,
        onInvalidate = { invalidate() },
        onStickyChanged = { c, a -> onStickyModifiersChanged?.invoke(c, a) },
    )

    private val gestureController = TerminalGestureController(
        context = context,
        view = this,
        selection = selection,
        getSession = { session },
        getSnapshot = { snapshot },
        getGridSize = { cols to rows },
        getCellSize = { cellWidth to cellHeight },
        getFontSizeSp = { fontSizeSp },
        setFontSizeSp = { sp, defer -> setFontSizeSp(sp, defer) },
        onScaleEnded = { scheduleDebouncedResize() },
        getStickyMods = { imeBridge.translator.currentMods() },
        onShowKeyboard = { imeBridge.showSoftKeyboard() },
        onOpenDrawer = { onRequestOpenDrawer?.invoke() },
        onDrawerDragDelta = { dx -> onDrawerDragDelta?.invoke(dx) },
        onDrawerDragFinished = { open -> onDrawerDragFinished?.invoke(open) },
        onRefreshFrame = { force -> refreshFrame(force) },
        onScrolledOffChanged = { off -> notifyScrolledOffIfChanged(off) },
    )

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        updateFontMetrics()
        ViewCompat.setWindowInsetsAnimationCallback(
            this,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) imeAnimating = true
                }
                override fun onProgress(insets: WindowInsetsCompat, running: MutableList<WindowInsetsAnimationCompat>) = insets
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
        selection.refreshAnchor(snapshot, cellWidth, cellHeight)
        notifyScrolledOffIfChanged(snapshot?.isScrolledOffBottom == true)
        postInvalidateOnAnimation()
    }

    fun refreshFrame(forceFull: Boolean = false) {
        val s = session ?: return
        val updated = s.updateSnapshot(forceFull)
        if (updated != null) snapshot = updated
        selection.refreshAnchor(snapshot, cellWidth, cellHeight)
        notifyScrolledOffIfChanged(snapshot?.isScrolledOffBottom == true)
        invalidate()
    }

    fun setStickyModifiers(ctrl: Boolean, alt: Boolean) {
        imeBridge.translator.stickyCtrl = ctrl
        imeBridge.translator.stickyAlt = alt
    }

    fun setFontSizeSp(sp: Float) = setFontSizeSp(sp, deferResize = false)

    private fun setFontSizeSp(sp: Float, deferResize: Boolean) {
        val clamped = sp.coerceIn(10f, 20f)
        if (abs(clamped - fontSizeSp) < 0.05f) return
        fontSizeSp = clamped
        updateFontMetrics()
        onFontSizeChanged?.invoke(fontSizeSp)
        if (!deferResize && !gestureController.isScaling) scheduleDebouncedResize()
        invalidate()
    }

    fun handleExtraKeyAction(action: ExtraKeyAction, ctrlActive: Boolean, altActive: Boolean) {
        hardwareKeyboard.translateExtraKey(action, ctrlActive, altActive)
    }

    fun setSearchHighlights(highlights: IntArray?) {
        searchHighlights = highlights
        invalidate()
    }

    fun setDebugSelectionPreview(enabled: Boolean) {
        selection.setDebugPreview(snapshot, cols, rows, cellWidth, cellHeight, enabled)
        invalidate()
    }

    fun selectAllVisible() {
        selection.selectAll(session, cols, rows, cellWidth, cellHeight, height)
        refreshFrame(forceFull = true)
    }

    fun clearSelection() {
        selection.clear(session)
        refreshFrame(forceFull = true)
    }

    fun getSelectedText(): String? = selection.getSelectedText(session)

    fun scrollToBottom() {
        session?.scrollToBottom()
        refreshFrame(forceFull = true)
    }

    fun toggleSoftKeyboard() = imeBridge.toggleSoftKeyboard()
    fun showSoftKeyboard() = imeBridge.showSoftKeyboard()
    fun hideSoftKeyboard() = imeBridge.hideSoftKeyboard()

    private fun updateFontMetrics() {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSizeSp, resources.displayMetrics)
        textPaint.textSize = px
        composingTextPaint.textSize = px
        val fm = textPaint.fontMetrics
        cellWidth = max(4f, textPaint.measureText("M"))
        cellHeight = max(8f, ceil((fm.descent - fm.ascent + fm.leading).toDouble()).toFloat())
        baselineOffset = -fm.ascent
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scheduleDebouncedResize()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val h = bottom - top
        val dp = resources.displayMetrics.density
        val exclW = (32f * dp).roundToInt()
        val exclH = (196f * dp).roundToInt().coerceAtMost(max(1, h))
        val exclTop = ((h * 0.53f) - exclH * 0.5f).roundToInt().coerceIn(0, max(0, h - exclH))
        exclusionRects[0].set(0, exclTop, exclW, exclTop + exclH)
        systemGestureExclusionRects = exclusionRects
    }

    private fun scheduleDebouncedResize() {
        pendingResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        if (width <= 0 || height <= 0 || imeAnimating || gestureController.isScaling) return
        val r = Runnable {
            if (imeAnimating || gestureController.isScaling || width <= 0 || height <= 0) return@Runnable
            val newCols = max(10, floor((width / cellWidth).toDouble()).toInt())
            val newRows = max(4, floor((height / cellHeight).toDouble()).toInt())
            if (newCols != cols || newRows != rows) {
                cols = newCols; rows = newRows
                val cw = cellWidth.roundToInt(); val ch = cellHeight.roundToInt()
                session?.resize(cols, rows, cw, ch)
                onTerminalResize?.invoke(cols, rows, cw, ch)
                refreshFrame(forceFull = true)
            }
        }
        pendingResizeRunnable = r
        mainHandler.postDelayed(r, 80L)
    }

    override fun onCheckIsTextEditor(): Boolean = true
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection = imeBridge.createInputConnection(outAttrs)
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        hardwareKeyboard.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        hardwareKeyboard.onKeyUp(keyCode, event) || super.onKeyUp(keyCode, event)
    override fun onTouchEvent(event: MotionEvent): Boolean =
        gestureController.onTouchEvent(event) { super.onTouchEvent(it) }
    override fun onGenericMotionEvent(event: MotionEvent): Boolean =
        gestureController.onGenericMotionEvent(event) || super.onGenericMotionEvent(event)

    override fun computeScroll() {
        if (gestureController.computeScrollStep()) postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = session
        if (s != null && !s.isRenderHeld()) {
            val updated = s.updateSnapshot(forceFull = false)
            if (updated != null) snapshot = updated
        }
        selection.refreshAnchor(snapshot, cellWidth, cellHeight)
        notifyScrolledOffIfChanged(snapshot?.isScrolledOffBottom == true)
        renderer.draw(
            canvas = canvas,
            snap = snapshot,
            viewWidth = width,
            viewHeight = height,
            cellW = cellWidth,
            cellH = cellHeight,
            baselineOffset = baselineOffset,
            density = resources.displayMetrics.density,
            composingText = imeBridge.composingText,
            searchHighlights = searchHighlights,
            selectionAnchor = selection.anchor,
            previewHighlightOnly = selection.debugPreviewAnchor != null,
        )
    }

    private fun notifyScrolledOffIfChanged(off: Boolean) {
        if (off != lastScrolledOffBottom) {
            lastScrolledOffBottom = off
            onScrolledOffBottomChanged?.invoke(off)
        }
    }
}
