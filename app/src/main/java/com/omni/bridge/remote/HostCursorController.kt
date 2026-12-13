package com.omni.bridge.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.omni.bridge.security.BankingAppPauseGuard
import kotlin.math.roundToInt

/**
 * Controls a real on-screen cursor overlay (`TYPE_ACCESSIBILITY_OVERLAY`) on the host device
 * and dispatches continuous accessibility gestures for cursor clicks, drags, 2-finger scroll,
 * 2-finger pinch zoom, and 3-finger system navigation.
 *
 * Automatically hides the cursor whenever [BankingAppPauseGuard.isPaused] is active or after
 * 4 seconds of cursor inactivity.
 */
class HostCursorController(
    private val service: AccessibilityService,
    private val resolveScreenSize: () -> Pair<Int, Int>
) {
    companion object {
        private const val TAG = "HostCursorController"
        private const val CURSOR_GUARD_LISTENER_ID = "host_cursor_controller_guard"
        private const val IDLE_HIDE_DELAY_MS = 4_000L
        private const val CLICK_DURATION_MS = 45L
        private const val RIGHT_CLICK_LONG_PRESS_MS = 600L
        private const val LONG_PRESS_DURATION_MS = 750L
        private const val DRAG_SEGMENT_DURATION_MS = 18L
        private const val SCROLL_SEGMENT_DURATION_MS = 24L
        private const val PINCH_SEGMENT_DURATION_MS = 22L
        private const val HOLD_REFRESH_INTERVAL_MS = 500L
        private const val HOLD_DURATION_ANDROID_9_PLUS_MS = 60_000L
        private const val HOLD_DURATION_ANDROID_8_MS = 15_000L
        private const val CURSOR_SIZE_DP = 28f
        private const val TIP_OFFSET_PX = 2
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gestureThread = HandlerThread("BridgeCursorGestureThread").apply { start() }
    private val gestureHandler = Handler(gestureThread.looper)

    private val windowManager: WindowManager? =
        runCatching { service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()

    private var cursorView: CursorArrowView? = null
    private var cursorLayoutParams: WindowManager.LayoutParams? = null
    private var isOverlayAttached: Boolean = false

    @Volatile
    var cursorPxX: Float = 0f
        private set

    @Volatile
    var cursorPxY: Float = 0f
        private set

    private var cursorInitialized: Boolean = false

    // Active drag stroke state
    private var activeDragStroke: GestureDescription.StrokeDescription? = null
    private var isDragging: Boolean = false
    private var dragLastX: Float = 0f
    private var dragLastY: Float = 0f

    // Active scroll stroke state
    private var activeScrollStroke: GestureDescription.StrokeDescription? = null
    private var scrollAnchorX: Float = 0f
    private var scrollAnchorY: Float = 0f

    // Active two-finger pinch state (persists prevRadius across start -> move -> end)
    private var pinchStrokeA: GestureDescription.StrokeDescription? = null
    private var pinchStrokeB: GestureDescription.StrokeDescription? = null
    private var pinchCenterX: Float = 0f
    private var pinchCenterY: Float = 0f
    private var prevRadius: Float = 0f

    private val hideIdleRunnable = Runnable {
        hideCursorOnMainThread()
    }

    private val dragHoldRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isDragging || BankingAppPauseGuard.isPaused.value) return
            val current = activeDragStroke ?: return
            runCatching {
                val holdPath = Path().apply {
                    moveTo(dragLastX, dragLastY)
                    lineTo(dragLastX + 0.1f, dragLastY + 0.1f)
                }
                val holdWindow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HOLD_DURATION_ANDROID_9_PLUS_MS
                } else {
                    HOLD_DURATION_ANDROID_8_MS
                }
                val next = current.continueStroke(holdPath, 0L, holdWindow, true)
                activeDragStroke = next
                dispatchSingleStroke(next, onCancelled = { resetDragState() })
                gestureHandler.postDelayed(this, HOLD_REFRESH_INTERVAL_MS)
            }.onFailure {
                Log.w(TAG, "Drag hold refresh failed: ${it.message}")
                resetDragState()
            }
        }
    }

    init {
        BankingAppPauseGuard.addProjectionPauseListener(CURSOR_GUARD_LISTENER_ID) { paused ->
            if (paused) {
                onPrivacyPaused()
            }
        }
    }

    fun onPrivacyPaused() {
        mainHandler.post {
            mainHandler.removeCallbacks(hideIdleRunnable)
            hideCursorOnMainThread()
        }
        gestureHandler.post {
            resetDragState()
            resetScrollState()
            resetPinchState()
        }
    }

    fun moveCursorBy(dxPx: Float, dyPx: Float): Boolean {
        if (BankingAppPauseGuard.isPaused.value) {
            onPrivacyPaused()
            return false
        }
        val (screenW, screenH) = safeScreenSize()
        ensureCursorInitialized(screenW, screenH)
        cursorPxX = (cursorPxX + dxPx).coerceIn(1f, (screenW - 1).toFloat())
        cursorPxY = (cursorPxY + dyPx).coerceIn(1f, (screenH - 1).toFloat())
        showAndUpdateCursor()
        return true
    }

    fun setCursorPosition(rawX: Float, rawY: Float): Boolean {
        if (BankingAppPauseGuard.isPaused.value) {
            onPrivacyPaused()
            return false
        }
        val (screenW, screenH) = safeScreenSize()
        val pxX = if (rawX in 0f..1f) rawX * screenW else rawX
        val pxY = if (rawY in 0f..1f) rawY * screenH else rawY
        cursorPxX = pxX.coerceIn(1f, (screenW - 1).toFloat())
        cursorPxY = pxY.coerceIn(1f, (screenH - 1).toFloat())
        cursorInitialized = true
        showAndUpdateCursor()
        return true
    }

    fun dispatchCursorClick(button: String = "left"): Boolean {
        if (BankingAppPauseGuard.isPaused.value) {
            onPrivacyPaused()
            return false
        }
        val (screenW, screenH) = safeScreenSize()
        ensureCursorInitialized(screenW, screenH)
        showAndUpdateCursor()

        val durationMs = when (button.lowercase().trim()) {
            "right" -> RIGHT_CLICK_LONG_PRESS_MS
            "long" -> LONG_PRESS_DURATION_MS
            else -> CLICK_DURATION_MS
        }
        val clickX = cursorPxX
        val clickY = cursorPxY

        gestureHandler.post {
            runCatching {
                val path = Path().apply { moveTo(clickX, clickY) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
                dispatchSingleStroke(stroke, onCancelled = null)
            }.onFailure {
                Log.w(TAG, "dispatchCursorClick error: ${it.message}")
            }
        }
        return true
    }

    fun dispatchCursorDrag(phase: String, dxPx: Float = 0f, dyPx: Float = 0f): Boolean {
        if (BankingAppPauseGuard.isPaused.value) {
            onPrivacyPaused()
            return false
        }
        val (screenW, screenH) = safeScreenSize()
        ensureCursorInitialized(screenW, screenH)
        if (dxPx != 0f || dyPx != 0f) {
            cursorPxX = (cursorPxX + dxPx).coerceIn(1f, (screenW - 1).toFloat())
            cursorPxY = (cursorPxY + dyPx).coerceIn(1f, (screenH - 1).toFloat())
        }
        showAndUpdateCursor()

        val targetX = cursorPxX
        val targetY = cursorPxY
        val normalizedPhase = phase.lowercase().trim()

        gestureHandler.post {
            when (normalizedPhase) {
                "start", "down" -> {
                    gestureHandler.removeCallbacks(dragHoldRefreshRunnable)
                    isDragging = true
                    dragLastX = targetX
                    dragLastY = targetY
                    runCatching {
                        val path = Path().apply {
                            moveTo(targetX, targetY)
                            lineTo(targetX + 0.1f, targetY + 0.1f)
                        }
                        val stroke = GestureDescription.StrokeDescription(path, 0L, DRAG_SEGMENT_DURATION_MS, true)
                        activeDragStroke = stroke
                        dispatchSingleStroke(stroke, onCancelled = { resetDragState() })
                        gestureHandler.postDelayed(dragHoldRefreshRunnable, HOLD_REFRESH_INTERVAL_MS)
                    }.onFailure {
                        Log.w(TAG, "cursor_drag start error: ${it.message}")
                        resetDragState()
                    }
                }

                "move", "drag" -> {
                    if (!isDragging || activeDragStroke == null) return@post
                    gestureHandler.removeCallbacks(dragHoldRefreshRunnable)
                    val current = activeDragStroke ?: return@post
                    runCatching {
                        val path = Path().apply {
                            moveTo(dragLastX, dragLastY)
                            lineTo(targetX, targetY)
                        }
                        dragLastX = targetX
                        dragLastY = targetY
                        val next = current.continueStroke(path, 0L, DRAG_SEGMENT_DURATION_MS, true)
                        activeDragStroke = next
                        dispatchSingleStroke(next, onCancelled = { resetDragState() })
                        gestureHandler.postDelayed(dragHoldRefreshRunnable, HOLD_REFRESH_INTERVAL_MS)
                    }.onFailure {
                        Log.w(TAG, "cursor_drag move error: ${it.message}")
                        resetDragState()
                    }
                }

                "end", "up", "cancel" -> {
                    gestureHandler.removeCallbacks(dragHoldRefreshRunnable)
                    val current = activeDragStroke
                    if (isDragging && current != null) {
                        runCatching {
                            val path = Path().apply {
                                moveTo(dragLastX, dragLastY)
                                lineTo(targetX, targetY)
                            }
                            val endStroke = current.continueStroke(path, 0L, DRAG_SEGMENT_DURATION_MS, false)
                            dispatchSingleStroke(endStroke, onCancelled = null)
                        }.onFailure {
                            Log.w(TAG, "cursor_drag end error: ${it.message}")
                        }
                    }
                    resetDragState()
                }
            }
        }
        return true
    }

    fun dispatchTrackpadScroll(phase: String, dxPx: Float, dyPx: Float): Boolean {
        if (BankingAppPauseGuard.isPaused.value) {
            onPrivacyPaused()
            return false
        }
        val (screenW, screenH) = safeScreenSize()
        ensureCursorInitialized(screenW, screenH)
        showAndUpdateCursor()

        val anchorX = cursorPxX.coerceIn(2f, (screenW - 2).toFloat())
        val anchorY = cursorPxY.coerceIn(2f, (screenH - 2).toFloat())
        val normalizedPhase = phase.lowercase().trim()

        gestureHandler.post {
            when (normalizedPhase) {
                "start", "down" -> {
                    scrollAnchorX = anchorX
                    scrollAnchorY = anchorY
                    runCatching {
                        val path = Path().apply {
                            moveTo(scrollAnchorX, scrollAnchorY)
                            lineTo(scrollAnchorX + 0.1f, scrollAnchorY + 0.1f)
                        }
                        val stroke = GestureDescription.StrokeDescription(path, 0L, SCROLL_SEGMENT_DURATION_MS, true)
                        activeScrollStroke = stroke
                        dispatchSingleStroke(stroke, onCancelled = { resetScrollState() })
                    }.onFailure {
                        Log.w(TAG, "trackpad_scroll start error: ${it.message}")
                        resetScrollState()
                    }
                }

                "move", "drag" -> {
                    var current = activeScrollStroke
                    if (current == null) {
                        scrollAnchorX = anchorX
                        scrollAnchorY = anchorY
                        val initPath = Path().apply {
                            moveTo(scrollAnchorX, scrollAnchorY)
                            lineTo(scrollAnchorX + 0.1f, scrollAnchorY + 0.1f)
                        }
                        current = GestureDescription.StrokeDescription(initPath, 0L, SCROLL_SEGMENT_DURATION_MS, true)
                        activeScrollStroke = current
                        dispatchSingleStroke(current, onCancelled = { resetScrollState() })
                    }
                    val nextX = (scrollAnchorX + dxPx).coerceIn(2f, (screenW - 2).toFloat())
                    val nextY = (scrollAnchorY + dyPx).coerceIn(2f, (screenH - 2).toFloat())
                    runCatching {
                        val path = Path().apply {
                            moveTo(scrollAnchorX, scrollAnchorY)
                            lineTo(nextX, nextY)
                        }
                        scrollAnchorX = nextX
                        scrollAnchorY = nextY
                        val nextStroke = current.continueStroke(path, 0L, SCROLL_SEGMENT_DURATION_MS, true)
                        activeScrollStroke = nextStroke
                        dispatchSingleStroke(nextStroke, onCancelled = { resetScrollState() })
                    }.onFailure {
                        Log.w(TAG, "trackpad_scroll move error: ${it.message}")
                        resetScrollState()
                    }
                }

                "end", "up", "cancel" -> {
                    val current = activeScrollStroke
                    if (current != null) {
                        runCatching {
                            val path = Path().apply {
                                moveTo(scrollAnchorX, scrollAnchorY)
                                lineTo(scrollAnchorX, scrollAnchorY)
                            }
                            val endStroke = current.continueStroke(path, 0L, SCROLL_SEGMENT_DURATION_MS, false)
                            dispatchSingleStroke(endStroke, onCancelled = null)
                        }.onFailure {
                            Log.w(TAG, "trackpad_scroll end error: ${it.message}")
                        }
                    }
                    resetScrollState()
                }
            }
        }
        return true
    }

    /**
     * Dispatches a continuous two-finger pinch gesture centered at the current cursor position.
     * Persists [prevRadius] across `"start" -> "move" -> "end"` so `continueStroke()` paths stay
     * continuous, and resets cleanly on `"end"` or `onCancelled`.
     */
    fun dispatchTwoFingerPinch(phase: String, scaleFactor: Float = 1.0f): Boolean {
        if (BankingAppPauseGuard.isPaused.value) {
            onPrivacyPaused()
            return false
        }
        val (screenW, screenH) = safeScreenSize()
        ensureCursorInitialized(screenW, screenH)
        showAndUpdateCursor()

        val margin = 48f
        val maxW = (screenW - 1).toFloat()
        val maxH = (screenH - 1).toFloat()
        val minRadius = 24f
        val maxRadius = (minOf(screenW, screenH) * 0.45f).coerceAtLeast(minRadius + 8f)
        val normalizedPhase = phase.lowercase().trim()

        gestureHandler.post {
            when (normalizedPhase) {
                "start", "down" -> {
                    resetPinchState()
                    pinchCenterX = cursorPxX.coerceIn(margin, (maxW - margin).coerceAtLeast(margin))
                    pinchCenterY = cursorPxY.coerceIn(margin, (maxH - margin).coerceAtLeast(margin))
                    val initRadius = (minOf(screenW, screenH) * 0.16f).coerceIn(60f, 180f)
                    prevRadius = initRadius

                    val ax = (pinchCenterX - initRadius).coerceIn(1f, maxW)
                    val bx = (pinchCenterX + initRadius).coerceIn(1f, maxW)
                    val cy = pinchCenterY.coerceIn(1f, maxH)

                    runCatching {
                        val pathA = Path().apply {
                            moveTo(ax, cy)
                            lineTo(ax - 0.1f, cy)
                        }
                        val pathB = Path().apply {
                            moveTo(bx, cy)
                            lineTo(bx + 0.1f, cy)
                        }
                        val strokeA = GestureDescription.StrokeDescription(pathA, 0L, PINCH_SEGMENT_DURATION_MS, true)
                        val strokeB = GestureDescription.StrokeDescription(pathB, 0L, PINCH_SEGMENT_DURATION_MS, true)
                        pinchStrokeA = strokeA
                        pinchStrokeB = strokeB
                        dispatchTwoStrokes(strokeA, strokeB, onCancelled = { resetPinchState() })
                    }.onFailure {
                        Log.w(TAG, "two_finger_pinch start error: ${it.message}")
                        resetPinchState()
                    }
                }

                "move", "drag" -> {
                    if (pinchStrokeA == null || pinchStrokeB == null || prevRadius <= 0f) {
                        pinchCenterX = cursorPxX.coerceIn(margin, (maxW - margin).coerceAtLeast(margin))
                        pinchCenterY = cursorPxY.coerceIn(margin, (maxH - margin).coerceAtLeast(margin))
                        val initRadius = (minOf(screenW, screenH) * 0.16f).coerceIn(60f, 180f)
                        prevRadius = initRadius
                        val ax = (pinchCenterX - initRadius).coerceIn(1f, maxW)
                        val bx = (pinchCenterX + initRadius).coerceIn(1f, maxW)
                        val cy = pinchCenterY.coerceIn(1f, maxH)
                        val sA = GestureDescription.StrokeDescription(
                            Path().apply { moveTo(ax, cy); lineTo(ax, cy) },
                            0L,
                            PINCH_SEGMENT_DURATION_MS,
                            true
                        )
                        val sB = GestureDescription.StrokeDescription(
                            Path().apply { moveTo(bx, cy); lineTo(bx, cy) },
                            0L,
                            PINCH_SEGMENT_DURATION_MS,
                            true
                        )
                        pinchStrokeA = sA
                        pinchStrokeB = sB
                        dispatchTwoStrokes(sA, sB, onCancelled = { resetPinchState() })
                    }

                    val currentA = pinchStrokeA ?: return@post
                    val currentB = pinchStrokeB ?: return@post
                    val clampedScale = scaleFactor.coerceIn(0.75f, 1.35f)
                    val nextRadius = (prevRadius * clampedScale).coerceIn(minRadius, maxRadius)

                    val prevAx = (pinchCenterX - prevRadius).coerceIn(1f, maxW)
                    val prevBx = (pinchCenterX + prevRadius).coerceIn(1f, maxW)
                    val nextAx = (pinchCenterX - nextRadius).coerceIn(1f, maxW)
                    val nextBx = (pinchCenterX + nextRadius).coerceIn(1f, maxW)
                    val cy = pinchCenterY.coerceIn(1f, maxH)

                    runCatching {
                        val pathA = Path().apply {
                            moveTo(prevAx, cy)
                            lineTo(nextAx, cy)
                        }
                        val pathB = Path().apply {
                            moveTo(prevBx, cy)
                            lineTo(nextBx, cy)
                        }
                        val nextA = currentA.continueStroke(pathA, 0L, PINCH_SEGMENT_DURATION_MS, true)
                        val nextB = currentB.continueStroke(pathB, 0L, PINCH_SEGMENT_DURATION_MS, true)
                        pinchStrokeA = nextA
                        pinchStrokeB = nextB
                        prevRadius = nextRadius
                        dispatchTwoStrokes(nextA, nextB, onCancelled = { resetPinchState() })
                    }.onFailure {
                        Log.w(TAG, "two_finger_pinch move error: ${it.message}")
                        resetPinchState()
                    }
                }

                "end", "up", "cancel" -> {
                    val currentA = pinchStrokeA
                    val currentB = pinchStrokeB
                    if (currentA != null && currentB != null && prevRadius > 0f) {
                        val ax = (pinchCenterX - prevRadius).coerceIn(1f, maxW)
                        val bx = (pinchCenterX + prevRadius).coerceIn(1f, maxW)
                        val cy = pinchCenterY.coerceIn(1f, maxH)
                        runCatching {
                            val endA = currentA.continueStroke(
                                Path().apply { moveTo(ax, cy); lineTo(ax, cy) },
                                0L,
                                PINCH_SEGMENT_DURATION_MS,
                                false
                            )
                            val endB = currentB.continueStroke(
                                Path().apply { moveTo(bx, cy); lineTo(bx, cy) },
                                0L,
                                PINCH_SEGMENT_DURATION_MS,
                                false
                            )
                            dispatchTwoStrokes(endA, endB, onCancelled = null)
                        }.onFailure {
                            Log.w(TAG, "two_finger_pinch end error: ${it.message}")
                        }
                    }
                    resetPinchState()
                }
            }
        }
        return true
    }

    /**
     * Dispatches 3-finger global navigation actions:
     * `"up"` = HOME, `"down"` = RECENTS, `"left"` = BACK, `"right"` = app_switch (RECENTS).
     */
    fun dispatchThreeFingerAction(direction: String): Boolean {
        if (BankingAppPauseGuard.isPaused.value) {
            onPrivacyPaused()
            return false
        }
        return when (direction.lowercase().trim()) {
            "up" -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "down" -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            "left" -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "right", "app_switch" -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            else -> false
        }
    }

    fun shutdown() {
        BankingAppPauseGuard.removeProjectionPauseListener(CURSOR_GUARD_LISTENER_ID)
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            detachOverlayOnMainThread()
        }
        gestureHandler.removeCallbacksAndMessages(null)
        runCatching { gestureThread.quitSafely() }
    }

    private fun safeScreenSize(): Pair<Int, Int> {
        val (w, h) = resolveScreenSize()
        return w.coerceAtLeast(100) to h.coerceAtLeast(100)
    }

    private fun ensureCursorInitialized(screenW: Int, screenH: Int) {
        if (!cursorInitialized) {
            cursorPxX = screenW * 0.5f
            cursorPxY = screenH * 0.5f
            cursorInitialized = true
        }
    }

    private fun showAndUpdateCursor() {
        val targetX = cursorPxX
        val targetY = cursorPxY
        mainHandler.post {
            if (BankingAppPauseGuard.isPaused.value) {
                hideCursorOnMainThread()
                return@post
            }
            ensureOverlayAttachedOnMainThread()
            val view = cursorView ?: return@post
            val params = cursorLayoutParams ?: return@post
            params.x = (targetX - TIP_OFFSET_PX).roundToInt()
            params.y = (targetY - TIP_OFFSET_PX).roundToInt()
            view.visibility = View.VISIBLE
            runCatching { windowManager?.updateViewLayout(view, params) }

            mainHandler.removeCallbacks(hideIdleRunnable)
            mainHandler.postDelayed(hideIdleRunnable, IDLE_HIDE_DELAY_MS)
        }
    }

    private fun ensureOverlayAttachedOnMainThread() {
        if (isOverlayAttached) return
        val wm = windowManager ?: return
        val density = service.resources.displayMetrics.density.coerceAtLeast(1f)
        val sizePx = (CURSOR_SIZE_DP * density).roundToInt().coerceAtLeast(24)

        val view = CursorArrowView(service)
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (cursorPxX - TIP_OFFSET_PX).roundToInt()
            y = (cursorPxY - TIP_OFFSET_PX).roundToInt()
        }

        runCatching {
            wm.addView(view, params)
            cursorView = view
            cursorLayoutParams = params
            isOverlayAttached = true
        }.onFailure {
            Log.w(TAG, "Unable to attach CursorArrowView overlay: ${it.message}")
        }
    }

    private fun hideCursorOnMainThread() {
        cursorView?.visibility = View.GONE
    }

    private fun detachOverlayOnMainThread() {
        val view = cursorView
        if (isOverlayAttached && view != null) {
            runCatching { windowManager?.removeView(view) }
        }
        cursorView = null
        cursorLayoutParams = null
        isOverlayAttached = false
    }

    private fun resetDragState() {
        gestureHandler.removeCallbacks(dragHoldRefreshRunnable)
        activeDragStroke = null
        isDragging = false
    }

    private fun resetScrollState() {
        activeScrollStroke = null
    }

    private fun resetPinchState() {
        pinchStrokeA = null
        pinchStrokeB = null
        prevRadius = 0f
    }

    private fun dispatchSingleStroke(
        stroke: GestureDescription.StrokeDescription,
        onCancelled: (() -> Unit)?
    ) {
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onCancelled?.invoke()
                }
            },
            gestureHandler
        )
        if (!accepted) {
            onCancelled?.invoke()
        }
    }

    private fun dispatchTwoStrokes(
        strokeA: GestureDescription.StrokeDescription,
        strokeB: GestureDescription.StrokeDescription,
        onCancelled: (() -> Unit)?
    ) {
        val gesture = GestureDescription.Builder()
            .addStroke(strokeA)
            .addStroke(strokeB)
            .build()
        val accepted = service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onCancelled?.invoke()
                }
            },
            gestureHandler
        )
        if (!accepted) {
            onCancelled?.invoke()
        }
    }

    private class CursorArrowView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#111827")
            style = Paint.Style.STROKE
            strokeWidth = 3f
            strokeJoin = Paint.Join.ROUND
        }
        private val arrowPath = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat().coerceAtLeast(24f)
            val h = height.toFloat().coerceAtLeast(24f)
            val ox = TIP_OFFSET_PX.toFloat()
            val oy = TIP_OFFSET_PX.toFloat()

            arrowPath.reset()
            arrowPath.moveTo(ox, oy)
            arrowPath.lineTo(ox, oy + h * 0.72f)
            arrowPath.lineTo(ox + w * 0.22f, oy + h * 0.54f)
            arrowPath.lineTo(ox + w * 0.40f, oy + h * 0.86f)
            arrowPath.lineTo(ox + w * 0.54f, oy + h * 0.79f)
            arrowPath.lineTo(ox + w * 0.36f, oy + h * 0.48f)
            arrowPath.lineTo(ox + w * 0.62f, oy + h * 0.46f)
            arrowPath.close()

            canvas.drawPath(arrowPath, fillPaint)
            canvas.drawPath(arrowPath, strokePaint)
        }
    }
}
