package com.marks.terminal.ui.terminal

import android.content.Context
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.widget.OverScroller
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.TerminalSnapshot
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Arbitrates terminal touch, pinch-zoom, left-half real-time drawer pull, fling scrollback,
 * mouse-tracking dispatch, Style B teardrop handle dragging, long-press-and-drag, and edge auto-scroll.
 */
class TerminalGestureController(
    private val context: Context,
    private val view: View,
    private val selection: TerminalSelectionController,
    private val getSession: () -> GhosttySession?,
    private val getSnapshot: () -> TerminalSnapshot?,
    private val getGridSize: () -> Pair<Int, Int>,
    private val getCellSize: () -> Pair<Float, Float>,
    private val getFontSizeSp: () -> Float,
    private val setFontSizeSp: (sp: Float, deferResize: Boolean) -> Unit,
    private val onScaleEnded: () -> Unit,
    private val getStickyMods: () -> Int,
    private val onShowKeyboard: () -> Unit,
    private val onOpenDrawer: () -> Unit,
    private val onDrawerDragDelta: (totalDxPx: Float) -> Unit = {},
    private val onDrawerDragFinished: (shouldOpen: Boolean) -> Unit = {},
    private val onRefreshFrame: (forceFull: Boolean) -> Unit,
    private val onScrolledOffChanged: (Boolean) -> Unit,
    private val getGridOriginY: () -> Float = { 0f },
    private val onSelectionCleared: () -> Unit = {},
    private val onDirectCursorMove: (targetOffset: Int, textLen: Int) -> Unit = { _, _ -> },
) {
    var isScaling: Boolean = false
        private set

    private var downX = 0f; private var downY = 0f
    private var lastTouchX = 0f; private var lastTouchY = 0f
    private var grabOffsetX = 0f; private var grabOffsetY = 0f
    private var longPressPendingDrag = false
    private var trackingLeftZone = false; private var drawerDragging = false
    private var velocityTracker: VelocityTracker? = null
    private var scrollAccumY = 0f
    private val flingScroller = OverScroller(context)
    private var lastFlingY = 0; private var edgeScrollDir = 0
    private var dragPointerId: Int = MotionEvent.INVALID_POINTER_ID

    private val edgeScrollRunnable = object : Runnable {
        override fun run() {
            val s = getSession()
            if (edgeScrollDir == 0 || selection.activeHandle == SelectionHandleHit.NONE || s == null) {
                edgeScrollDir = 0; return
            }
            s.scrollDelta(edgeScrollDir)
            getSnapshot()?.let { onScrolledOffChanged(it.isScrolledOffBottom) }
            val (adjX, adjY) = adjustedDragPoint(lastTouchX, lastTouchY)
            val (col, row) = toCell(adjX, adjY)
            selection.updateDrag(s, col, row, adjX, adjY, view.height, getSnapshot())
            onRefreshFrame(true)
            view.postDelayed(this, 85L)
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true; scrollAccumY = 0f; stopEdgeAutoScroll(); flingScroller.forceFinished(true)
                return true
            }
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setFontSizeSp(
                    (getFontSizeSp() * detector.scaleFactor).coerceIn(
                        GhosttyTerminalView.MIN_FONT_SIZE_SP,
                        GhosttyTerminalView.MAX_FONT_SIZE_SP,
                    ),
                    true,
                )
                return true
            }
            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false; scrollAccumY = 0f; onScaleEnded()
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                flingScroller.forceFinished(true); return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (selection.isActive) {
                    selection.clear(getSession())
                    onSelectionCleared()
                    onRefreshFrame(true)
                    return true
                }
                val s = getSession() ?: return true
                val snap = getSnapshot()
                if (snap != null && snap.isMouseTracking) {
                    val mods = getStickyMods()
                    s.sendMouse(GhosttyNative.MOUSE_ACTION_PRESS, GhosttyNative.MOUSE_BUTTON_LEFT, mods, e.x, e.y, view.width, view.height)
                    s.sendMouse(GhosttyNative.MOUSE_ACTION_RELEASE, GhosttyNative.MOUSE_BUTTON_LEFT, mods, e.x, e.y, view.width, view.height)
                } else {
                    var movedCursor = false
                    if (snap != null && !snap.isAltScreen && !snap.isScrolledOffBottom) {
                        val (col, row) = toCell(e.x, e.y)
                        val line = TerminalPromptInputEditor.extract(snap)
                        val targetOffset = line?.viewportCellToCursorOffset(row, col)
                        if (line != null && line.text.isNotEmpty() && targetOffset != null && targetOffset != line.cursorOffset) {
                            val moveBytes = TerminalPromptInputEditor.buildMoveCursorBytes(line, targetOffset)
                            if (moveBytes.isNotEmpty()) {
                                onDirectCursorMove(targetOffset, line.text.length)
                                s.writeBytes(moveBytes)
                                movedCursor = true
                            }
                        }
                    }
                    val imeVisible = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    if (movedCursor && imeVisible) {
                        view.requestFocus()
                    } else {
                        onShowKeyboard()
                    }
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (drawerDragging || isScaling) return
                val s = getSession() ?: return
                val (col, row) = toCell(e.x, e.y)
                if (selection.startLongPress(s, col, row, e.x, e.y, view.height, getSnapshot())) {
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    longPressPendingDrag = true; grabOffsetX = 0f; grabOffsetY = 0f
                    onRefreshFrame(true)
                }
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (drawerDragging || selection.isActive) return true
                val s = getSession() ?: return false
                val (_, cellH) = getCellSize()
                scrollAccumY += distanceY
                val stepPx = max(1f, cellH)
                val lines = (scrollAccumY / stepPx).toInt()
                if (lines != 0) {
                    scrollAccumY -= lines * stepPx
                    dispatchScrollLines(s, lines, e2.x, e2.y)
                }
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (selection.isActive || isScaling || drawerDragging) return false
                val snap = getSnapshot() ?: return false
                if (snap.isAltScreen || snap.isMouseTracking) return false
                lastFlingY = 0
                flingScroller.fling(0, 0, 0, (-velocityY).roundToInt(), 0, 0, -50000, 50000)
                view.postInvalidateOnAnimation()
                return true
            }
        },
    )

    fun computeScrollStep(): Boolean {
        if (!flingScroller.computeScrollOffset()) return false
        val s = getSession() ?: run { flingScroller.forceFinished(true); return false }
        val curY = flingScroller.currY
        val dy = (curY - lastFlingY).toFloat()
        lastFlingY = curY
        val (_, cellH) = getCellSize()
        scrollAccumY += dy
        val stepPx = max(1f, cellH)
        val lines = (scrollAccumY / stepPx).toInt()
        if (lines != 0) {
            scrollAccumY -= lines * stepPx
            s.scrollDelta(lines)
            getSnapshot()?.let { onScrolledOffChanged(it.isScrolledOffBottom) }
        }
        return true
    }

    fun onTouchEvent(event: MotionEvent, superTouch: (MotionEvent) -> Boolean): Boolean {
        val dp = context.resources.displayMetrics.density
        if (selection.activeHandle == SelectionHandleHit.NONE) {
            lastTouchX = event.x; lastTouchY = event.y
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y
                longPressPendingDrag = false; drawerDragging = false
                dragPointerId = MotionEvent.INVALID_POINTER_ID
                stopEdgeAutoScroll()
                if (selection.anchor.hasSelection) {
                    val hit = TerminalSelectionController.hitTestHandle(
                        event.x, event.y, selection.anchor, 40f * dp, dp, view.width, view.height,
                    )
                    if (hit != SelectionHandleHit.NONE) {
                        val a = selection.anchor
                        val edgeX = if (hit == SelectionHandleHit.START) a.startX else a.endX
                        val midY = (if (hit == SelectionHandleHit.START) a.startY else a.endY) + a.lineHeight * 0.5f
                        grabOffsetX = (event.x - edgeX).coerceIn(-16f * dp, 16f * dp)
                        grabOffsetY = (event.y - midY).coerceIn(-a.lineHeight * 1.6f - 16f * dp, a.lineHeight * 1.6f + 16f * dp)
                        if (event.pointerCount > 0) dragPointerId = event.getPointerId(0)
                        selection.beginHandleDrag(hit)
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        onRefreshFrame(true)
                        return true
                    }
                }
                val snap = getSnapshot()
                trackingLeftZone = event.pointerCount == 1 && !selection.isActive &&
                    snap?.isMouseTracking != true && event.x <= max(64f * dp, view.width * 0.48f)
                if (trackingLeftZone) {
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                }
                view.parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (drawerDragging) finishDrawerDrag(cancelled = true, dp = dp)
                trackingLeftZone = false; longPressPendingDrag = false
                view.parent?.requestDisallowInterceptTouchEvent(true)
            }
        }

        if (longPressPendingDrag && event.actionMasked == MotionEvent.ACTION_MOVE &&
            hypot(event.x - downX, event.y - downY) > 6f * dp
        ) {
            longPressPendingDrag = false; grabOffsetX = 0f; grabOffsetY = 0f
            if (event.pointerCount > 0) dragPointerId = event.getPointerId(0)
            selection.beginHandleDrag(SelectionHandleHit.END)
        }

        if (selection.activeHandle != SelectionHandleHit.NONE) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val pt = resolveTrackedPointerCoords(event, dragPointerId)
                    if (pt != null) {
                        lastTouchX = pt.first; lastTouchY = pt.second
                        val (adjX, adjY) = adjustedDragPoint(pt.first, pt.second)
                        val (col, row) = toCell(adjX, adjY)
                        selection.updateDrag(getSession(), col, row, adjX, adjY, view.height, getSnapshot())
                        updateEdgeAutoScroll(pt.second, dp)
                        onRefreshFrame(true)
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val upIdx = event.actionIndex
                    if (upIdx >= 0 && upIdx < event.pointerCount && event.getPointerId(upIdx) == dragPointerId) {
                        val ux = event.getX(upIdx)
                        val uy = event.getY(upIdx)
                        lastTouchX = ux; lastTouchY = uy
                        stopEdgeAutoScroll(); longPressPendingDrag = false
                        dragPointerId = MotionEvent.INVALID_POINTER_ID
                        val (adjX, adjY) = adjustedDragPoint(ux, uy)
                        val (col, row) = toCell(adjX, adjY)
                        selection.endDrag(getSession(), col, row, adjX, adjY, view.height)
                        onRefreshFrame(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val pt = resolveTrackedPointerCoords(event, dragPointerId) ?: (lastTouchX to lastTouchY)
                    lastTouchX = pt.first; lastTouchY = pt.second
                    stopEdgeAutoScroll(); longPressPendingDrag = false
                    dragPointerId = MotionEvent.INVALID_POINTER_ID
                    val (adjX, adjY) = adjustedDragPoint(pt.first, pt.second)
                    val (col, row) = toCell(adjX, adjY)
                    selection.endDrag(getSession(), col, row, adjX, adjY, view.height)
                    onRefreshFrame(true)
                }
            }
            return true
        }

        scaleDetector.onTouchEvent(event)
        if (isScaling || scaleDetector.isInProgress) {
            if (drawerDragging) finishDrawerDrag(cancelled = true, dp = dp)
            trackingLeftZone = false
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (trackingLeftZone || drawerDragging) {
                    velocityTracker?.addMovement(event)
                    val dx = event.x - downX; val dy = event.y - downY
                    if (!drawerDragging && event.pointerCount == 1) {
                        val slop = if (downX < 48f * dp) 10f * dp else 14f * dp
                        if (dx > slop && dx > abs(dy) * 1.4f) {
                            drawerDragging = true; trackingLeftZone = false
                            cancelGestureDetectorLongPress()
                        } else if (abs(dy) > 12f * dp && abs(dy) >= abs(dx)) {
                            trackingLeftZone = false
                        }
                    }
                    if (drawerDragging) {
                        onDrawerDragDelta(max(0f, dx))
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                longPressPendingDrag = false; stopEdgeAutoScroll()
                if (drawerDragging) {
                    velocityTracker?.addMovement(event)
                    finishDrawerDrag(cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL, dp = dp)
                    return true
                }
                trackingLeftZone = false; velocityTracker?.recycle(); velocityTracker = null
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    scrollAccumY = 0f
                    if (selection.isActive && selection.anchor.isDragging) {
                        val (col, row) = toCell(event.x, event.y)
                        selection.endDrag(getSession(), col, row, event.x, event.y, view.height)
                        onRefreshFrame(true)
                    }
                }
            }
        }
        return gestureDetector.onTouchEvent(event) || superTouch(event)
    }

    private fun adjustedDragPoint(x: Float, y: Float): Pair<Float, Float> =
        (x - grabOffsetX).coerceIn(0f, max(1f, view.width.toFloat())) to
            (y - grabOffsetY).coerceIn(0f, max(1f, view.height.toFloat()))

    private fun finishDrawerDrag(cancelled: Boolean, dp: Float) {
        val vt = velocityTracker
        vt?.computeCurrentVelocity(1000)
        val vx = vt?.xVelocity ?: 0f
        vt?.recycle(); velocityTracker = null
        val totalDx = lastTouchX - downX
        drawerDragging = false; trackingLeftZone = false; scrollAccumY = 0f
        val shouldOpen = !cancelled && (totalDx > 52f * dp || (totalDx > 18f * dp && vx > 320f * dp))
        if (shouldOpen) onOpenDrawer()
        onDrawerDragFinished(shouldOpen)
    }

    private fun cancelGestureDetectorLongPress() {
        val cancel = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        gestureDetector.onTouchEvent(cancel)
        cancel.recycle()
    }

    private fun updateEdgeAutoScroll(rawY: Float, dp: Float) {
        val dir = when {
            rawY < 20f * dp && rawY < downY - 10f * dp -> -1
            rawY > view.height - 20f * dp && rawY > downY + 10f * dp -> 1
            else -> 0
        }
        if (dir == edgeScrollDir) return
        edgeScrollDir = dir
        view.removeCallbacks(edgeScrollRunnable)
        if (dir != 0) view.postDelayed(edgeScrollRunnable, 85L)
    }

    private fun stopEdgeAutoScroll() { edgeScrollDir = 0; view.removeCallbacks(edgeScrollRunnable) }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (vScroll != 0f) {
                val s = getSession() ?: return false
                val lines = (-vScroll * 3f).roundToInt().let { if (it == 0) if (vScroll > 0) -1 else 1 else it }
                dispatchScrollLines(s, lines, event.x, event.y)
                return true
            }
        }
        return false
    }

    private fun dispatchScrollLines(s: GhosttySession, lines: Int, x: Float, y: Float) {
        val snap = getSnapshot()
        if (snap != null && snap.isMouseTracking) {
            val btn = if (lines > 0) GhosttyNative.MOUSE_BUTTON_FIVE else GhosttyNative.MOUSE_BUTTON_FOUR
            repeat(abs(lines)) { s.sendMouse(GhosttyNative.MOUSE_ACTION_PRESS, btn, 0, x, y, view.width, view.height) }
        } else if (snap != null && snap.isAltScreen) {
            val key = if (lines > 0) GhosttyNative.KEY_ARROW_DOWN else GhosttyNative.KEY_ARROW_UP
            repeat(abs(lines)) { s.sendKey(GhosttyNative.KEY_ACTION_PRESS, key, 0) }
        } else {
            s.scrollDelta(lines)
            getSnapshot()?.let { onScrolledOffChanged(it.isScrolledOffBottom) }
        }
    }

    private fun toCell(x: Float, y: Float): Pair<Int, Int> {
        val snap = getSnapshot()
        val (gridCols, gridRows) = getGridSize()
        val cols = snap?.cols?.takeIf { it > 0 } ?: gridCols
        val rows = snap?.rows?.takeIf { it > 0 } ?: gridRows
        val (cw, ch) = getCellSize()
        val col = (x / max(1f, cw)).toInt().coerceIn(0, max(0, cols - 1))
        val row = ((y - getGridOriginY()) / max(1f, ch)).toInt().coerceIn(0, max(0, rows - 1))
        return col to row
    }

    companion object {
        internal fun resolveTrackedPointerCoords(event: MotionEvent, trackedPointerId: Int): Pair<Float, Float>? {
            if (trackedPointerId == MotionEvent.INVALID_POINTER_ID) return event.x to event.y
            val idx = event.findPointerIndex(trackedPointerId)
            return if (idx >= 0) event.getX(idx) to event.getY(idx) else null
        }
    }
}
