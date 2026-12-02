package com.marks.terminal.ui.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import com.marks.terminal.ui.isSystemAnimationEnabled
import com.marks.terminal.vt.CursorEffect
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.TerminalSnapshot
import com.marks.terminal.vt.ThemeAppearance
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Tracks the last PTY (sessionId, cols, rows) explicitly acknowledged with "OK" by marks-pty,
 * independent of the local libghostty-vt viewport dimensions.
 */
internal class PtySyncTracker {
    var syncedSessionId: Int = -1
        private set
    var syncedCols: Int = 0
        private set
    var syncedRows: Int = 0
        private set

    fun invalidate() {
        syncedSessionId = -1
        syncedCols = 0
        syncedRows = 0
    }

    fun markSynced(sessionId: Int, cols: Int, rows: Int) {
        if (sessionId <= 0 || cols <= 0 || rows <= 0) return
        syncedSessionId = sessionId
        syncedCols = cols
        syncedRows = rows
    }

    fun isOutOfSync(sessionId: Int?, wantCols: Int, wantRows: Int): Boolean {
        val sid = sessionId ?: return false
        if (sid <= 0 || wantCols <= 0 || wantRows <= 0) return false
        return sid != syncedSessionId || wantCols != syncedCols || wantRows != syncedRows
    }
}

/**
 * Modular terminal View shell owning font metrics, WindowInsetsAnimationCompat
 * debounced resize, and collaborator delegation.
 */
class GhosttyTerminalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onTerminalResize: ((cols: Int, rows: Int, cellW: Int, cellH: Int) -> Unit)? = null
    var onStickyModifiersChanged: ((ctrl: Boolean, alt: Boolean) -> Unit)? = null
    var onFontSizeChanged: ((Float) -> Unit)? = null
    var onSelectionChanged: ((SelectionAnchorRect) -> Unit)? = null
    var onScrolledOffBottomChanged: ((Boolean) -> Unit)? = null
    var onJumpToBottomShortcut: (() -> Unit)? = null
    var onCopyText: ((String) -> Unit)? = null
    var onPasteClipboard: (() -> Unit)? = null
    var onWriteError: ((String) -> Unit)? = null

    @Volatile
    private var session: GhosttySession? = null
    private var snapshot: TerminalSnapshot? = null
    @Volatile
    private var vtDirty: Boolean = true
    private var snapshotVersion: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    private var fontSizeSp = DEFAULT_FONT_SIZE_SP
    private var cellWidth = 18f
    private var cellHeight = 36f
    private var baselineOffset = 28f
    private var cols = 80
    private var rows = 24
    private var hasMeasuredGrid = false
    private val ptySyncTracker = PtySyncTracker()
    private val activeImeAnimations = mutableSetOf<WindowInsetsAnimationCompat>()
    private val isImeAnimating: Boolean
        get() = activeImeAnimations.isNotEmpty()
    private var imeAnimWatchdogRunnable: Runnable? = null
    private var imeSettleResizeRunnable: Runnable? = null
    private var pendingResizeRunnable: Runnable? = null
    private var pendingPtyResizeRunnable: Runnable? = null
    private var lastScrolledOffBottom = false
    private var themeAppearance: ThemeAppearance = ThemeAppearance()
    private var cursorAnimStartMs: Long = SystemClock.uptimeMillis()
    private val cursorTickRunnable = object : Runnable {
        override fun run() {
            if (!shouldAnimateCursor()) return
            invalidate()
            scheduleCursorTick()
        }
    }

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
            imeBridge.markExternalInput()
            val ok = s.sendKey(action, gk, mods, cp, utf)
            s.scrollToBottom()
            ok
        },
        sendText = { txt ->
            session?.let { s ->
                imeBridge.markExternalInput()
                s.writeBytes(txt.toByteArray(Charsets.UTF_8))
                s.scrollToBottom()
            }
        },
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
        getSnapshot = { snapshot },
        getSelectionAnchor = { selection.anchor },
        onSelectRange = { sc, sr, ec, er ->
            vtDirty = true
            session?.selectRange(sc, sr, ec, er)
            refreshFrame(forceFull = true)
        },
        onSelectAllFallback = { selectAllVisible() },
        onClearSelection = {
            vtDirty = true
            selection.clear(session)
            refreshFrame(forceFull = true)
        },
        onCopyText = { onCopyText?.invoke(it) },
        onPasteClipboard = { onPasteClipboard?.invoke() },
        onRefreshFrame = {
            vtDirty = true
            refreshFrame(forceFull = true)
        },
        onWriteFailed = { msg -> mainHandler.post { onWriteError?.invoke(msg) } },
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
        onShowKeyboard = { showSoftKeyboard() },
        onRefreshFrame = { force -> refreshFrame(force) },
        onScrolledOffChanged = { off -> notifyScrolledOffIfChanged(off) },
        getGridOriginY = { currentTotalGridY() },
        onSelectionCleared = { imeBridge.clearImeSelection() },
        onDirectCursorMove = { targetOffset, textLen -> imeBridge.notifyDirectCursorMove(targetOffset, textLen) },
    )

    private fun currentGridOriginY(): Float = TerminalCanvasRenderer.computeGridOriginY(snapshot, height, cellHeight)

    private fun currentTotalGridY(): Float {
        val originY = currentGridOriginY()
        val snap = snapshot ?: return originY
        val shiftY = TerminalCanvasRenderer.computeCursorAnchorShiftY(
            snapRows = snap.rows,
            cursorY = snap.cursorY,
            isAltScreen = snap.isAltScreen,
            isScrolledOffBottom = snap.isScrolledOffBottom,
            hasSelection = selection.anchor.hasSelection,
            viewHeight = height,
            cellH = cellHeight,
            gridOriginY = originY,
        )
        return originY + shiftY
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        updateFontMetrics()
        renderer.applyThemeAppearance(themeAppearance)
        ViewCompat.setWindowInsetsAnimationCallback(
            this,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    beginImeAnimation(animation)
                }

                override fun onStart(
                    animation: WindowInsetsAnimationCompat,
                    bounds: WindowInsetsAnimationCompat.BoundsCompat,
                ): WindowInsetsAnimationCompat.BoundsCompat {
                    beginImeAnimation(animation)
                    return bounds
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>,
                ) = insets

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    endImeAnimation(animation)
                }
            },
        )
    }

    private fun beginImeAnimation(animation: WindowInsetsAnimationCompat) {
        if ((animation.typeMask and WindowInsetsCompat.Type.ime()) == 0) return
        activeImeAnimations.add(animation)
        imeSettleResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        imeSettleResizeRunnable = null
        pendingResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingResizeRunnable = null
        pendingPtyResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPtyResizeRunnable = null
        imeAnimWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        val wd = Runnable {
            imeAnimWatchdogRunnable = null
            if (activeImeAnimations.isNotEmpty()) {
                activeImeAnimations.clear()
                applyResizeNow(forceSessionResize = false, notifyPtyNow = true)
            }
        }
        imeAnimWatchdogRunnable = wd
        mainHandler.postDelayed(wd, 350L)
    }

    private fun endImeAnimation(animation: WindowInsetsAnimationCompat) {
        if ((animation.typeMask and WindowInsetsCompat.Type.ime()) == 0) return
        activeImeAnimations.remove(animation)
        if (activeImeAnimations.isEmpty()) {
            imeAnimWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
            imeAnimWatchdogRunnable = null
            imeSettleResizeRunnable?.let { mainHandler.removeCallbacks(it) }
            imeSettleResizeRunnable = null
            applyResizeNow(forceSessionResize = false, notifyPtyNow = true)
        }
    }

    fun markPtySizeSynced(sessionId: Int, syncedCols: Int, syncedRows: Int) {
        if (session?.sessionId == sessionId) {
            ptySyncTracker.markSynced(sessionId, syncedCols, syncedRows)
        }
    }

    private fun isPtyOutOfSync(wantCols: Int, wantRows: Int): Boolean =
        ptySyncTracker.isOutOfSync(session?.sessionId, wantCols, wantRows)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scheduleCursorTick()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            scheduleCursorTick()
        } else {
            mainHandler.removeCallbacks(cursorTickRunnable)
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(cursorTickRunnable)
        imeAnimWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        imeAnimWatchdogRunnable = null
        imeSettleResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        imeSettleResizeRunnable = null
        activeImeAnimations.clear()
        pendingResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingResizeRunnable = null
        pendingPtyResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPtyResizeRunnable = null
        renderer.discardRenderCache()
        super.onDetachedFromWindow()
    }

    fun attachSession(newSession: GhosttySession?) {
        session?.onDirty = null
        session = newSession
        ptySyncTracker.invalidate()
        renderer.invalidateRenderCache()
        vtDirty = true
        var snapshotUpdated = false
        if (newSession != null) {
            newSession.onDirty = {
                vtDirty = true
                postInvalidateOnAnimation()
            }
            if (width > 0 && height > 0) {
                applyResizeNow(forceSessionResize = true, notifyPtyNow = true)
            }
            vtDirty = false
            val updated = newSession.updateSnapshot(forceFull = true)
            if (updated != null) {
                snapshot = updated
                snapshotVersion++
                snapshotUpdated = true
            }
        } else {
            snapshot = null
            snapshotVersion++
        }
        if (snapshotUpdated || selection.isActive || selection.anchor.hasSelection) {
            selection.refreshAnchor(snapshot, cellWidth, cellHeight, currentGridOriginY())
        }
        notifyScrolledOffIfChanged(snapshot?.isScrolledOffBottom == true)
        scheduleCursorTick()
        postInvalidateOnAnimation()
    }

    fun currentSession(): GhosttySession? = session

    private fun shouldSyncImeSelection(): Boolean {
        if (isImeAnimating) return false
        if (imeBridge.composingText.isNotEmpty()) return true
        return ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
    }

    fun refreshFrame(forceFull: Boolean = false) {
        val s = session ?: return
        vtDirty = false
        val updated = s.updateSnapshot(forceFull)
        val snapshotUpdated = updated != null
        if (updated != null) {
            snapshot = updated
            snapshotVersion++
        }
        if (snapshotUpdated || selection.isActive || selection.anchor.hasSelection) {
            selection.refreshAnchor(snapshot, cellWidth, cellHeight, currentGridOriginY())
        }
        notifyScrolledOffIfChanged(snapshot?.isScrolledOffBottom == true)
        if (snapshotUpdated && shouldSyncImeSelection()) {
            imeBridge.syncSelectionState(snapshot)
        }
        scheduleCursorTick()
        invalidate()
    }

    fun setStickyModifiers(ctrl: Boolean, alt: Boolean) {
        imeBridge.translator.stickyCtrl = ctrl
        imeBridge.translator.stickyAlt = alt
    }

    fun setThemeAppearance(appearance: ThemeAppearance) {
        if (appearance == themeAppearance) return
        val paletteOrBgChanged = appearance.theme.id != themeAppearance.theme.id ||
            appearance.pureBlackOled != themeAppearance.pureBlackOled ||
            appearance.tokens.accent != themeAppearance.tokens.accent
        themeAppearance = appearance
        renderer.applyThemeAppearance(appearance)
        composingTextPaint.color = appearance.tokens.text
        cursorAnimStartMs = SystemClock.uptimeMillis()
        if (paletteOrBgChanged) renderer.invalidateRenderCache()
        scheduleCursorTick()
        invalidate()
    }

    private fun shouldAnimateCursor(): Boolean =
        isAttachedToWindow &&
            windowVisibility == VISIBLE &&
            themeAppearance.cursorEffect != CursorEffect.NONE &&
            snapshot?.cursorVisible == true &&
            isSystemAnimationEnabled(context)

    private fun scheduleCursorTick() {
        mainHandler.removeCallbacks(cursorTickRunnable)
        if (!shouldAnimateCursor()) return
        val delayMs = if (themeAppearance.cursorEffect == CursorEffect.BLINK) {
            val elapsed = SystemClock.uptimeMillis() - cursorAnimStartMs
            (550L - (((elapsed % 550L) + 550L) % 550L)).coerceIn(16L, 550L)
        } else {
            33L
        }
        mainHandler.postDelayed(cursorTickRunnable, delayMs)
    }

    /** Repaints from a full snapshot after the color scheme changed (palette remap is not a content-dirty edit). */
    fun refreshColors() {
        renderer.invalidateRenderCache()
        refreshFrame(forceFull = true)
    }

    fun setFontSizeSp(sp: Float) = setFontSizeSp(sp, deferResize = false)

    private fun setFontSizeSp(sp: Float, deferResize: Boolean) {
        val clamped = sp.coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
        if (abs(clamped - fontSizeSp) < 0.05f) return
        fontSizeSp = clamped
        updateFontMetrics()
        renderer.invalidateRenderCache()
        onFontSizeChanged?.invoke(fontSizeSp)
        if (!deferResize && !gestureController.isScaling) scheduleDebouncedResize()
        invalidate()
    }

    fun handleExtraKeyAction(action: ExtraKeyAction, ctrlActive: Boolean, altActive: Boolean) {
        hardwareKeyboard.translateExtraKey(action, ctrlActive, altActive)
    }

    fun setDebugSelectionPreview(enabled: Boolean) {
        selection.setDebugPreview(snapshot, cols, rows, cellWidth, cellHeight, enabled, currentGridOriginY())
        invalidate()
    }

    fun selectAllVisible() {
        vtDirty = true
        selection.selectAll(session, cols, rows, cellWidth, cellHeight, height, snapshot)
        refreshFrame(forceFull = true)
    }

    fun clearSelection() {
        vtDirty = true
        imeBridge.clearImeSelection()
        selection.clear(session)
        refreshFrame(forceFull = true)
    }

    fun cutSelection(): Boolean = imeBridge.deleteActiveSelection(copyToClipboard = true)
    fun deleteSelection(): Boolean = imeBridge.deleteActiveSelection(copyToClipboard = false)

    fun getSelectedText(): String? = selection.getSelectedText(session)

    fun scrollToBottom() {
        vtDirty = true
        session?.scrollToBottom()
        refreshFrame(forceFull = true)
    }

    fun toggleSoftKeyboard() {
        if (lastScrolledOffBottom) {
            session?.scrollToBottom()
            vtDirty = true
            refreshFrame(forceFull = false)
        }
        imeBridge.toggleSoftKeyboard()
    }

    fun showSoftKeyboard() {
        if (lastScrolledOffBottom) {
            session?.scrollToBottom()
            vtDirty = true
            refreshFrame(forceFull = false)
        }
        imeBridge.showSoftKeyboard()
    }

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

    private fun syncLocalVerticalExpansion(w: Int, h: Int): Boolean {
        if (!hasMeasuredGrid || gestureController.isScaling) return false
        val s = session ?: return false
        val liveRows = computeLiveExpandRowsDuringIme(
            currentCols = cols,
            currentRows = rows,
            viewWidth = w,
            viewHeight = h,
            cellWidth = cellWidth,
            cellHeight = cellHeight,
            isAltScreen = snapshot?.isAltScreen == true,
            isScrolledOffBottom = lastScrolledOffBottom,
            hasSelection = selection.anchor.hasSelection,
        ) ?: return false
        rows = liveRows
        s.resize(cols, rows, cellWidth.roundToInt(), cellHeight.roundToInt())
        s.scrollToBottom()
        vtDirty = false
        val updated = s.updateSnapshot(forceFull = false)
        if (updated != null) {
            snapshot = updated
            snapshotVersion++
        }
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (!hasMeasuredGrid) {
            applyResizeNow(forceSessionResize = true, notifyPtyNow = true)
            return
        }
        val expandedLocally = if (h > oldh) syncLocalVerticalExpansion(w, h) else false
        if (selection.isActive || selection.anchor.hasSelection) {
            selection.refreshAnchor(snapshot, cellWidth, cellHeight, currentGridOriginY())
        }
        if (!isImeAnimating && !gestureController.isScaling) {
            if (expandedLocally) {
                scheduleDebouncedPtyResize(48L)
            } else {
                scheduleDebouncedResize(delayMs = 48L)
            }
        }
        invalidate()
    }

    private fun applyResizeNow(forceSessionResize: Boolean = false, notifyPtyNow: Boolean = true) {
        pendingResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingResizeRunnable = null
        if (width <= 0 || height <= 0 || isImeAnimating || gestureController.isScaling) return
        val newCols = max(10, floor((width / cellWidth).toDouble()).toInt())
        val newRows = max(4, floor((height / cellHeight).toDouble()).toInt())
        val changed = !hasMeasuredGrid || newCols != cols || newRows != rows
        val ptyOutOfSync = isPtyOutOfSync(newCols, newRows)
        hasMeasuredGrid = true
        if (changed || forceSessionResize || ptyOutOfSync) {
            val wasAtBottom = !lastScrolledOffBottom
            cols = newCols; rows = newRows
            val cw = cellWidth.roundToInt(); val ch = cellHeight.roundToInt()
            if (changed || forceSessionResize) {
                session?.resize(cols, rows, cw, ch)
                if (wasAtBottom) session?.scrollToBottom()
            }
            if (notifyPtyNow) {
                pendingPtyResizeRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingPtyResizeRunnable = null
                onTerminalResize?.invoke(cols, rows, cw, ch)
            } else {
                scheduleDebouncedPtyResize(90L)
            }
            refreshFrame(forceFull = true)
        }
    }

    private fun scheduleDebouncedResize(delayMs: Long = 96L) {
        pendingResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        if (width <= 0 || height <= 0 || isImeAnimating || gestureController.isScaling) return
        val r = Runnable { applyResizeNow(forceSessionResize = false, notifyPtyNow = true) }
        pendingResizeRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun scheduleDebouncedPtyResize(delayMs: Long = 90L) {
        pendingPtyResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        if (width <= 0 || height <= 0) return
        val r = Runnable {
            pendingPtyResizeRunnable = null
            onTerminalResize?.invoke(cols, rows, cellWidth.roundToInt(), cellHeight.roundToInt())
        }
        pendingPtyResizeRunnable = r
        mainHandler.postDelayed(r, delayMs)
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
        if (!isImeAnimating && pendingResizeRunnable == null && imeSettleResizeRunnable == null && !gestureController.isScaling && width > 0 && height > 0) {
            val wantCols = max(10, floor((width / cellWidth).toDouble()).toInt())
            val wantRows = max(4, floor((height / cellHeight).toDouble()).toInt())
            if (!hasMeasuredGrid) {
                applyResizeNow(forceSessionResize = true, notifyPtyNow = true)
            } else if (wantCols != cols || wantRows != rows) {
                scheduleDebouncedResize(delayMs = 48L)
            } else if (pendingPtyResizeRunnable == null && isPtyOutOfSync(wantCols, wantRows)) {
                scheduleDebouncedPtyResize(48L)
            }
        }
        var snapshotUpdated = false
        val s = session
        if (s != null) {
            val held = s.isRenderHeld()
            if (held) {
                vtDirty = true
            } else if (vtDirty || snapshot == null) {
                vtDirty = false
                val updated = s.updateSnapshot(forceFull = false)
                if (updated != null) {
                    snapshot = updated
                    snapshotVersion++
                    snapshotUpdated = true
                }
            }
        }
        val originY = currentGridOriginY()
        if (snapshotUpdated || selection.isActive || selection.anchor.hasSelection) {
            selection.refreshAnchor(snapshot, cellWidth, cellHeight, originY)
        }
        notifyScrolledOffIfChanged(snapshot?.isScrolledOffBottom == true)
        if (snapshotUpdated && shouldSyncImeSelection()) {
            imeBridge.syncSelectionState(snapshot)
        }
        val animationsEnabled = isSystemAnimationEnabled(context)
        renderer.draw(
            canvas = canvas,
            snap = snapshot,
            snapshotVersion = snapshotVersion,
            viewWidth = width,
            viewHeight = height,
            cellW = cellWidth,
            cellH = cellHeight,
            baselineOffset = baselineOffset,
            density = resources.displayMetrics.density,
            composingText = imeBridge.composingText,
            selectionAnchor = selection.anchor,
            previewHighlightOnly = selection.debugPreviewAnchor != null,
            gridOriginY = originY,
            themeAppearance = themeAppearance,
            cursorAnimElapsedMs = SystemClock.uptimeMillis() - cursorAnimStartMs,
            animationsEnabled = animationsEnabled,
        )
    }

    private fun notifyScrolledOffIfChanged(off: Boolean) {
        if (off != lastScrolledOffBottom) {
            lastScrolledOffBottom = off
            onScrolledOffBottomChanged?.invoke(off)
        }
    }

    companion object {
        const val MIN_FONT_SIZE_SP = 6.0f
        const val MAX_FONT_SIZE_SP = 20.0f
        const val DEFAULT_FONT_SIZE_SP = 7.5f
        const val TERMINAL_HORIZONTAL_PADDING_DP = 2f

        internal fun computeLiveExpandRowsDuringIme(
            currentCols: Int,
            currentRows: Int,
            viewWidth: Int,
            viewHeight: Int,
            cellWidth: Float,
            cellHeight: Float,
            isAltScreen: Boolean,
            isScrolledOffBottom: Boolean,
            hasSelection: Boolean,
        ): Int? {
            if (isAltScreen || isScrolledOffBottom || hasSelection) return null
            if (viewWidth <= 0 || viewHeight <= 0 || cellWidth <= 0f || cellHeight <= 0f) return null
            val wantCols = max(10, floor((viewWidth / cellWidth).toDouble()).toInt())
            if (wantCols != currentCols) return null
            val wantRows = max(4, floor((viewHeight / cellHeight).toDouble()).toInt())
            return if (wantRows > currentRows) wantRows else null
        }

        fun computeAdaptiveDefaultFontSizeSp(
            widthPx: Int,
            density: Float,
            scaledDensity: Float,
            targetCols: Int = 80,
            horizontalPaddingDp: Float = TERMINAL_HORIZONTAL_PADDING_DP,
            charWidthRatio: Float = 0.625f,
        ): Float {
            if (widthPx <= 0) return DEFAULT_FONT_SIZE_SP
            val usablePx = max(1f, widthPx - 2f * horizontalPaddingDp * density)
            val safeCols = targetCols.coerceAtLeast(40)
            val rawSp = (usablePx / safeCols / charWidthRatio) / max(0.5f, scaledDensity)
            val flooredHalf = floor(rawSp * 2f) / 2f
            return flooredHalf.coerceIn(7.0f, 11.5f)
        }
    }
}
