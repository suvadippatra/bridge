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
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.omni.bridge.security.BankingAppPauseGuard
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Controls a real laptop-grade on-screen cursor overlay (`TYPE_ACCESSIBILITY_OVERLAY`) on the
 * host device and dispatches callback-paced continuous accessibility gestures for clicks, drags,
 * 2-finger smooth scrolling + ballistic fling inertia, 2-finger pinch zoom, and 3-finger nav.
 *
 * Uses [ContinuousGesturePacer] so continuous `continueStroke()` segments never overlap and get
 * cancelled by Android, and aligns WindowManager cursor updates with [Choreographer] VSync.
 */
class HostCursorController(
    private val service: AccessibilityService,
    private val resolveScreenSize: () -> Pair<Int, Int>
) {
    companion object {
        private const val TAG = "HostCursorController"
        private const val CURSOR_GUARD_LISTENER_ID = "host_cursor_controller_guard"
        private const val IDLE_HIDE_DELAY_MS = 6_000L
        private const val CLICK_DURATION_MS = 40L
        private const val RIGHT_CLICK_LONG_PRESS_MS = 560L
        private const val LONG_PRESS_DURATION_MS = 720L
        private const val DRAG_SEGMENT_DURATION_MS = 16L
        private const val SCROLL_SEGMENT_DURATION_MS = 18L
        private const val PINCH_SEGMENT_DURATION_MS = 20L
        private const val HOLD_REFRESH_INTERVAL_MS = 450L
        private const val CURSOR_SIZE_DP = 34f
        private const val TIP_OFFSET_PX = 4
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gestureThread = HandlerThread("BridgeCursorGestureThread").apply { start() }
    private val gestureHandler = Handler(gestureThread.looper)

    private val windowManager: WindowManager? =
        runCatching { service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()

    private var cursorView: CursorArrowView? = null
    private var cursorLayoutParams: WindowManager.LayoutParams? = null
    private var isOverlayAttached: Boolean = false
    private val vsyncScheduled = AtomicBoolean(false)

    @Volatile
    var cursorPxX: Float = 0f
        private set

    @Volatile
    var cursorPxY: Float = 0f
        private set

    private var cursorInitialized: Boolean = false

    private val dragPacer = ContinuousGesturePacer(
        segmentDurationMs = DRAG_SEGMENT_DURATION_MS,
        dispatcher = ContinuousGesturePacer.AndroidAccessibilityDispatcher(service, gestureHandler)
    )

    private val scrollPacer = ContinuousGesturePacer(
        segmentDurationMs = SCROLL_SEGMENT_DURATION_MS,
        dispatcher = ContinuousGesturePacer.AndroidAccessibilityDispatcher(service, gestureHandler)
    )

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
            if (!dragPacer.isGestureActive() || BankingAppPauseGuard.isPaused.value) return
            dragPacer.refreshHoldIfIdle()
            gestureHandler.postDelayed(this, HOLD_REFRESH_INTERVAL_MS)
        }
    }

    private val vsyncFrameCallback = Choreographer.FrameCallback {
        vsyncScheduled.set(false)
        applyCursorLayoutOnMainThread()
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
            cursorView?.setDragRingActive(false)
            hideCursorOnMainThread()
        }
        gestureHandler.post {
            resetDragState()
            resetScrollState()
            resetPinchState()
        }
    }

    fun wakeCursor(): Boolean {
        if (BankingAppPauseGuard.isPaused.value) {
            onPrivacyPaused()
            return false
        }
        val (screenW, screenH) = safeScreenSize()
        ensureCursorInitialized(screenW, screenH)
        showAndUpdateCursor()
        return true
    }

    fun hideCursorNow(): Boolean {
        mainHandler.post {
            mainHandler.removeCallbacks(hideIdleRunnable)
            cursorView?.setDragRingActive(false)
            hideCursorOnMainThread()
        }
        gestureHandler.post {
            resetDragState()
            resetScrollState()
            resetPinchState()
        }
        return true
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

    fun moveCursorByDp(dxDp: Float, dyDp: Float): Boolean {
        val density = hostDensity()
        return moveCursorBy(dxDp * density, dyDp * density)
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
        mainHandler.post { cursorView?.triggerClickRipple(isSecondary = button.equals("right", ignoreCase = true)) }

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
                    mainHandler.post { cursorView?.setDragRingActive(true) }
                    dragPacer.start(targetX, targetY, screenW, screenH)
                    gestureHandler.postDelayed(dragHoldRefreshRunnable, HOLD_REFRESH_INTERVAL_MS)
                }

                "move", "drag" -> {
                    gestureHandler.removeCallbacks(dragHoldRefreshRunnable)
                    dragPacer.enqueueAbsoluteTarget(targetX, targetY, screenW, screenH)
                    gestureHandler.postDelayed(dragHoldRefreshRunnable, HOLD_REFRESH_INTERVAL_MS)
                }

                "end", "up", "cancel" -> {
                    gestureHandler.removeCallbacks(dragHoldRefreshRunnable)
                    mainHandler.post { cursorView?.setDragRingActive(false) }
                    dragPacer.requestEnd()
                }
            }
        }
        return true
    }

    fun dispatchCursorDragDp(phase: String, dxDp: Float = 0f, dyDp: Float = 0f): Boolean {
        val density = hostDensity()
        return dispatchCursorDrag(phase, dxDp * density, dyDp * density)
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
                    scrollPacer.start(anchorX, anchorY, screenW, screenH)
                }

                "move", "drag" -> {
                    scrollPacer.enqueueMoveDelta(dxPx, dyPx, screenW, screenH, anchorX, anchorY)
                }

                "end", "up", "cancel" -> {
                    scrollPacer.requestEnd()
                }
            }
        }
        return true
    }

    fun dispatchTrackpadScrollDp(phase: String, dxDp: Float, dyDp: Float): Boolean {
        val density = hostDensity()
        return dispatchTrackpadScroll(phase, dxDp * density, dyDp * density)
    }

    /**
     * Dispatches a ballistic decelerating scroll fling centered at the current cursor position
     * after a fast two-finger trackpad release.
     */
    fun dispatchTrackpadFlingDp(flingDxDp: Float, flingDyDp: Float): Boolean {
        if (BankingAppPauseGuard.isPaused.value) {
            onPrivacyPaused()
            return false
        }
        val (screenW, screenH) = safeScreenSize()
        ensureCursorInitialized(screenW, screenH)
        showAndUpdateCursor()

        val density = hostDensity()
        val dxPx = (flingDxDp * density).coerceIn(-screenW * 0.65f, screenW * 0.65f)
        val dyPx = (flingDyDp * density).coerceIn(-screenH * 0.65f, screenH * 0.65f)
        val distPx = hypot(dxPx.toDouble(), dyPx.toDouble()).toFloat()
        if (distPx < 16f) return false

        val startX = cursorPxX.coerceIn(8f, (screenW - 8).toFloat())
        val startY = cursorPxY.coerceIn(8f, (screenH - 8).toFloat())
        val endX = (startX + dxPx).coerceIn(8f, (screenW - 8).toFloat())
        val endY = (startY + dyPx).coerceIn(8f, (screenH - 8).toFloat())
        val durationMs = (140L + (distPx / 4f).toLong()).coerceIn(140L, 380L)

        gestureHandler.post {
            scrollPacer.cancelAndReset()
            runCatching {
                val path = Path().apply {
                    moveTo(startX, startY)
                    lineTo(endX, endY)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs, false)
                dispatchSingleStroke(stroke, onCancelled = null)
            }.onFailure {
                Log.w(TAG, "trackpad_fling error: ${it.message}")
            }
        }
        return true
    }

    /**
     * Dispatches a continuous two-finger pinch gesture centered at the current cursor position.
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

    private fun hostDensity(): Float =
        runCatching { service.resources.displayMetrics.density.coerceAtLeast(1f) }.getOrDefault(2f)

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
        mainHandler.post {
            if (BankingAppPauseGuard.isPaused.value) {
                hideCursorOnMainThread()
                return@post
            }
            if (vsyncScheduled.compareAndSet(false, true)) {
                runCatching {
                    Choreographer.getInstance().postFrameCallback(vsyncFrameCallback)
                }.onFailure {
                    vsyncScheduled.set(false)
                    applyCursorLayoutOnMainThread()
                }
            }
        }
    }

    private fun applyCursorLayoutOnMainThread() {
        if (BankingAppPauseGuard.isPaused.value) {
            hideCursorOnMainThread()
            return
        }
        ensureOverlayAttachedOnMainThread()
        val view = cursorView ?: return
        val params = cursorLayoutParams ?: return
        params.x = (cursorPxX - TIP_OFFSET_PX).roundToInt()
        params.y = (cursorPxY - TIP_OFFSET_PX).roundToInt()
        view.visibility = View.VISIBLE
        runCatching { windowManager?.updateViewLayout(view, params) }

        mainHandler.removeCallbacks(hideIdleRunnable)
        mainHandler.postDelayed(hideIdleRunnable, IDLE_HIDE_DELAY_MS)
    }

    private fun ensureOverlayAttachedOnMainThread() {
        if (isOverlayAttached) return
        val wm = windowManager ?: return
        val density = hostDensity()
        val sizePx = (CURSOR_SIZE_DP * density).roundToInt().coerceAtLeast(28)

        val view = CursorArrowView(service)
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (cursorPxX - TIP_OFFSET_PX).roundToInt()
            y = (cursorPxY - TIP_OFFSET_PX).roundToInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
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
        dragPacer.cancelAndReset()
        mainHandler.post { cursorView?.setDragRingActive(false) }
    }

    private fun resetScrollState() {
        scrollPacer.cancelAndReset()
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
        private var dragRingActive = false
        private var clickRippleAlpha = 0
        private var clickRippleColor = Color.parseColor("#3B82F6")

        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(72, 0, 0, 0)
            style = Paint.Style.FILL
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            style = Paint.Style.STROKE
            strokeWidth = 3.2f
            strokeJoin = Paint.Join.ROUND
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val arrowPath = Path()
        private val shadowPath = Path()

        private val clearRippleRunnable = Runnable {
            clickRippleAlpha = 0
            invalidate()
        }

        fun triggerClickRipple(isSecondary: Boolean = false) {
            removeCallbacks(clearRippleRunnable)
            clickRippleColor = if (isSecondary) Color.parseColor("#A855F7") else Color.parseColor("#3B82F6")
            clickRippleAlpha = 190
            invalidate()
            postDelayed(clearRippleRunnable, 160L)
        }

        fun setDragRingActive(active: Boolean) {
            if (dragRingActive != active) {
                dragRingActive = active
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat().coerceAtLeast(28f)
            val h = height.toFloat().coerceAtLeast(28f)
            val ox = TIP_OFFSET_PX.toFloat()
            val oy = TIP_OFFSET_PX.toFloat()

            if (clickRippleAlpha > 0) {
                ringPaint.color = Color.argb(
                    clickRippleAlpha,
                    Color.red(clickRippleColor),
                    Color.green(clickRippleColor),
                    Color.blue(clickRippleColor)
                )
                canvas.drawCircle(ox + 2f, oy + 2f, w * 0.24f, ringPaint)
            }
            if (dragRingActive) {
                ringPaint.color = Color.parseColor("#0EA5E9")
                canvas.drawCircle(ox + 2f, oy + 2f, w * 0.20f, ringPaint)
            }

            arrowPath.reset()
            arrowPath.moveTo(ox, oy)
            arrowPath.lineTo(ox, oy + h * 0.64f)
            arrowPath.lineTo(ox + w * 0.19f, oy + h * 0.48f)
            arrowPath.lineTo(ox + w * 0.35f, oy + h * 0.78f)
            arrowPath.lineTo(ox + w * 0.47f, oy + h * 0.72f)
            arrowPath.lineTo(ox + w * 0.31f, oy + h * 0.43f)
            arrowPath.lineTo(ox + w * 0.54f, oy + h * 0.41f)
            arrowPath.close()

            shadowPath.set(arrowPath)
            shadowPath.offset(2f, 2.5f)
            canvas.drawPath(shadowPath, shadowPaint)
            canvas.drawPath(arrowPath, fillPaint)
            canvas.drawPath(arrowPath, strokePaint)
        }
    }
}
