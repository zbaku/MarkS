package com.marks.terminal.ui.terminal

import android.content.Context
import android.util.TypedValue
import android.view.GestureDetector
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.TerminalSnapshot
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Arbitrates terminal touch, pinch-zoom, left-edge drawer swipe, fling scrollback,
 * mouse wheel / mouse-tracking dispatch, and waterdrop selection dragging.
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
    private val onRefreshFrame: (forceFull: Boolean) -> Unit,
    private val onScrolledOffChanged: (Boolean) -> Unit,
) {
    var isScaling: Boolean = false
        private set

    private var edgeStartX = 0f
    private var edgeStartY = 0f
    private var trackingLeftEdge = false
    private var edgeTriggered = false
    private var scrollAccumY = 0f
    private val flingScroller = OverScroller(context)
    private var lastFlingY = 0

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                scrollAccumY = 0f
                flingScroller.forceFinished(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setFontSizeSp((getFontSizeSp() * detector.scaleFactor).coerceIn(10f, 20f), true)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
                scrollAccumY = 0f
                onScaleEnded()
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                flingScroller.forceFinished(true)
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (selection.isActive) {
                    selection.clear(getSession())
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
                    onShowKeyboard()
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                val s = getSession() ?: return
                val (col, row) = toCell(e.x, e.y)
                selection.startLongPress(s, col, row, e.x, e.y, view.height)
                onRefreshFrame(true)
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                val s = getSession() ?: return false
                if (selection.isActive) {
                    val (col, row) = toCell(e2.x, e2.y)
                    selection.updateDrag(s, col, row, e2.x, e2.y, view.height)
                    onRefreshFrame(true)
                    return true
                }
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
                if (selection.isActive || isScaling) return false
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
        val s = getSession()
        if (s == null) {
            flingScroller.forceFinished(true)
            return false
        }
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
            val snap = getSnapshot()
            if (snap != null) onScrolledOffChanged(snap.isScrolledOffBottom)
        }
        return true
    }

    fun onTouchEvent(event: MotionEvent, superTouch: (MotionEvent) -> Boolean): Boolean {
        val dp = context.resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                edgeStartX = event.x
                edgeStartY = event.y
                edgeTriggered = false
                if (selection.anchor.hasSelection) {
                    val hit = TerminalSelectionController.hitTestHandle(
                        touchX = event.x,
                        touchY = event.y,
                        anchor = selection.anchor,
                        hitRadiusPx = 36f * dp,
                        dpScale = dp,
                    )
                    if (hit != SelectionHandleHit.NONE) {
                        selection.beginHandleDrag(hit)
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
                trackingLeftEdge = event.pointerCount == 1 && event.x < 24f * dp
                if (!trackingLeftEdge) view.parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                trackingLeftEdge = false
                view.parent?.requestDisallowInterceptTouchEvent(true)
            }
        }

        if (selection.activeHandle != SelectionHandleHit.NONE) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val (col, row) = toCell(event.x, event.y)
                    selection.updateDrag(getSession(), col, row, event.x, event.y, view.height)
                    onRefreshFrame(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val (col, row) = toCell(event.x, event.y)
                    selection.endDrag(getSession(), col, row, event.x, event.y, view.height)
                    onRefreshFrame(true)
                }
            }
            return true
        }

        scaleDetector.onTouchEvent(event)
        if (isScaling || scaleDetector.isInProgress) {
            trackingLeftEdge = false
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (trackingLeftEdge && !edgeTriggered && event.pointerCount == 1) {
                    val dx = event.x - edgeStartX
                    val dy = event.y - edgeStartY
                    val trigger = 36f * dp
                    if (dx > trigger && abs(dx) > abs(dy) * 1.5f) {
                        edgeTriggered = true
                        trackingLeftEdge = false
                        onOpenDrawer()
                        return true
                    }
                    if (abs(dy) > trigger && abs(dy) > abs(dx)) trackingLeftEdge = false
                }
                if (edgeTriggered) return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (edgeTriggered) {
                    edgeTriggered = false; trackingLeftEdge = false; scrollAccumY = 0f
                    return true
                }
                trackingLeftEdge = false
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    scrollAccumY = 0f
                    if (selection.isActive) {
                        val (col, row) = toCell(event.x, event.y)
                        selection.endDrag(getSession(), col, row, event.x, event.y, view.height)
                        onRefreshFrame(true)
                    }
                }
            }
        }
        return gestureDetector.onTouchEvent(event) || superTouch(event)
    }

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
            repeat(abs(lines)) {
                s.sendMouse(GhosttyNative.MOUSE_ACTION_PRESS, btn, 0, x, y, view.width, view.height)
            }
        } else if (snap != null && snap.isAltScreen) {
            val key = if (lines > 0) GhosttyNative.KEY_ARROW_DOWN else GhosttyNative.KEY_ARROW_UP
            repeat(abs(lines)) { s.sendKey(GhosttyNative.KEY_ACTION_PRESS, key, 0) }
        } else {
            s.scrollDelta(lines)
            val updated = getSnapshot()
            if (updated != null) onScrolledOffChanged(updated.isScrolledOffBottom)
        }
    }

    private fun toCell(x: Float, y: Float): Pair<Int, Int> {
        val (cols, rows) = getGridSize()
        val (cw, ch) = getCellSize()
        val col = (x / max(1f, cw)).toInt().coerceIn(0, max(0, cols - 1))
        val row = (y / max(1f, ch)).toInt().coerceIn(0, max(0, rows - 1))
        return col to row
    }
}
