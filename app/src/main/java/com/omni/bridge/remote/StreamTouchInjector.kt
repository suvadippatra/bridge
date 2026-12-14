package com.omni.bridge.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlin.math.hypot

/**
 * Continuous Gesture Stream Touch Injector for Bridge remote control.
 *
 * - Runs on a dedicated HandlerThread ("BridgeTouchInjectThread") to keep gesture dispatch latency ultra-low.
 * - Uses StrokeDescription(path, 0, duration, willContinue = true) and StrokeDescription.continueStroke(...)
 *   (API 26+) so multi-second drags, long-presses, and smooth scrolling work continuously.
 * - Automatic 500ms hold refresh when pointer is stationary during a drag/long-press.
 * - Adaptive SDK window:
 *   - Android 9+ (SDK >= 28): 60,000ms continuous hold window with seamless continueStroke chaining.
 *   - Android 8.0/8.1 (SDK 26..27): 15,000ms Oreo-safe stroke window with automatic fallback to discrete
 *     stroke dispatch if the OEM Accessibility controller rejects a continued stroke.
 */
class StreamTouchInjector(
    private val service: AccessibilityService,
    private val cursorController: HostCursorController? = null,
    private val resolveScreenSize: () -> Pair<Int, Int>
) {
    companion object {
        private const val TAG = "StreamTouchInjector"
        private const val MOVE_SEGMENT_DURATION_MS = 18L
        private const val HOLD_REFRESH_INTERVAL_MS = 500L
        private const val HOLD_DURATION_ANDROID_9_PLUS_MS = 60_000L
        private const val HOLD_DURATION_ANDROID_8_MS = 15_000L
    }

    private val handlerThread = HandlerThread("BridgeTouchInjectThread").apply { start() }
    private val handler = Handler(handlerThread.looper)

    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastPxX: Float = 0f
    private var lastPxY: Float = 0f
    private var startNormX: Float = 0f
    private var startNormY: Float = 0f
    private var touchDownTimestamp: Long = 0L
    private var isPointerDown: Boolean = false

    private val holdRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isPointerDown) return
            val current = activeStroke ?: return
            runCatching {
                val holdPath = Path().apply {
                    moveTo(lastPxX, lastPxY)
                    lineTo(lastPxX + 0.1f, lastPxY + 0.1f)
                }
                val holdWindow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HOLD_DURATION_ANDROID_9_PLUS_MS
                } else {
                    HOLD_DURATION_ANDROID_8_MS
                }
                val nextStroke = current.continueStroke(holdPath, 0L, holdWindow, true)
                activeStroke = nextStroke
                dispatchStroke(nextStroke, onRejectedFallback = {
                    // Android 8 fallback: restart discrete hold if continueStroke is rejected
                    restartDiscreteHoldAtCurrentPoint()
                })
                handler.postDelayed(this, HOLD_REFRESH_INTERVAL_MS)
            }.onFailure {
                Log.w(TAG, "Hold refresh error: ${it.message}")
            }
        }
    }

    /**
     * Entry point for remote stream touch events ("down", "move", "up", "cancel")
     * with normalized coordinates in [0f..1f] or direct pixel coordinates.
     */
    fun onStreamTouchEvent(
        phase: String,
        rawX: Float,
        rawY: Float
    ) {
        handler.post {
            val (screenW, screenH) = resolveScreenSize()
            val normX = if (rawX <= 1.0f) rawX.coerceIn(0f, 1f) else (rawX / screenW.toFloat()).coerceIn(0f, 1f)
            val normY = if (rawY <= 1.0f) rawY.coerceIn(0f, 1f) else (rawY / screenH.toFloat()).coerceIn(0f, 1f)
            val pxX = (normX * screenW).coerceIn(1f, (screenW - 1).toFloat())
            val pxY = (normY * screenH).coerceIn(1f, (screenH - 1).toFloat())

            when (phase.lowercase()) {
                "down", "start" -> handleTouchDown(normX, normY, pxX, pxY)
                "move", "drag" -> handleTouchMove(pxX, pxY)
                "up", "end" -> handleTouchUp(normX, normY, pxX, pxY)
                "cancel" -> handleTouchCancel()
            }
        }
    }

    private fun handleTouchDown(normX: Float, normY: Float, pxX: Float, pxY: Float) {
        handler.removeCallbacks(holdRefreshRunnable)
        startNormX = normX
        startNormY = normY
        lastPxX = pxX
        lastPxY = pxY
        touchDownTimestamp = System.currentTimeMillis()
        isPointerDown = true

        val downPath = Path().apply {
            moveTo(pxX, pxY)
            lineTo(pxX + 0.1f, pxY + 0.1f)
        }
        val holdWindow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HOLD_DURATION_ANDROID_9_PLUS_MS
        } else {
            HOLD_DURATION_ANDROID_8_MS
        }

        runCatching {
            val stroke = GestureDescription.StrokeDescription(
                downPath,
                0L,
                MOVE_SEGMENT_DURATION_MS,
                true
            )
            activeStroke = stroke
            dispatchStroke(stroke, onRejectedFallback = {
                // Fallback if device does not support willContinue=true on initial down
                val fallbackTap = GestureDescription.StrokeDescription(downPath, 0L, 45L, false)
                dispatchStroke(fallbackTap, onRejectedFallback = null)
            })
            handler.postDelayed(holdRefreshRunnable, HOLD_REFRESH_INTERVAL_MS.coerceAtMost(holdWindow / 2))
        }.onFailure {
            Log.w(TAG, "handleTouchDown error: ${it.message}")
        }
    }

    private fun handleTouchMove(pxX: Float, pxY: Float) {
        if (!isPointerDown) return
        val dist = hypot(pxX - lastPxX, py = pxY - lastPxY)
        if (dist < 1.5f) return

        handler.removeCallbacks(holdRefreshRunnable)
        val current = activeStroke
        val segmentPath = Path().apply {
            moveTo(lastPxX, lastPxY)
            lineTo(pxX, pxY)
        }
        val prevX = lastPxX
        val prevY = lastPxY
        lastPxX = pxX
        lastPxY = pxY

        if (current != null) {
            runCatching {
                val continued = current.continueStroke(
                    segmentPath,
                    0L,
                    MOVE_SEGMENT_DURATION_MS,
                    true
                )
                activeStroke = continued
                dispatchStroke(continued, onRejectedFallback = {
                    // Android 8 fallback: dispatch discrete segment stroke
                    val discrete = GestureDescription.StrokeDescription(
                        Path().apply {
                            moveTo(prevX, prevY)
                            lineTo(pxX, pxY)
                        },
                        0L,
                        40L,
                        false
                    )
                    dispatchStroke(discrete, onRejectedFallback = null)
                })
                handler.postDelayed(holdRefreshRunnable, HOLD_REFRESH_INTERVAL_MS)
            }.onFailure {
                Log.w(TAG, "handleTouchMove continueStroke error: ${it.message}")
            }
        }
    }

    private fun handleTouchUp(normX: Float, normY: Float, pxX: Float, pxY: Float) {
        handler.removeCallbacks(holdRefreshRunnable)
        val wasDown = isPointerDown
        isPointerDown = false
        val current = activeStroke
        activeStroke = null

        val elapsedMs = (System.currentTimeMillis() - touchDownTimestamp).coerceAtLeast(1L)

        // Check if this gesture was an inward bezel swipe (Back / Home / Recents / Notifications)
        val bezelAction = TouchEdgeGesture.classifyNormalizedEdgeSwipe(
            startX = startNormX,
            startY = startNormY,
            endX = normX,
            endY = normY,
            durationMs = elapsedMs
        )
        if (bezelAction != null) {
            service.performGlobalAction(bezelAction.globalActionId)
            return
        }

        if (!wasDown || current == null) return

        val endPath = Path().apply {
            moveTo(lastPxX, lastPxY)
            lineTo(pxX, pxY)
        }
        lastPxX = pxX
        lastPxY = pxY

        runCatching {
            val finalStroke = current.continueStroke(
                endPath,
                0L,
                MOVE_SEGMENT_DURATION_MS,
                false
            )
            dispatchStroke(finalStroke, onRejectedFallback = null)
        }.onFailure {
            Log.w(TAG, "handleTouchUp error: ${it.message}")
        }
    }

    private fun handleTouchCancel() {
        handler.removeCallbacks(holdRefreshRunnable)
        val current = activeStroke
        activeStroke = null
        isPointerDown = false
        if (current != null) {
            runCatching {
                val releasePath = Path().apply {
                    moveTo(lastPxX, lastPxY)
                    lineTo(lastPxX, lastPxY)
                }
                val endStroke = current.continueStroke(releasePath, 0L, 10L, false)
                dispatchStroke(endStroke, onRejectedFallback = null)
            }
        }
    }

    private fun restartDiscreteHoldAtCurrentPoint() {
        if (!isPointerDown) return
        runCatching {
            val holdPath = Path().apply {
                moveTo(lastPxX, lastPxY)
                lineTo(lastPxX + 0.1f, lastPxY + 0.1f)
            }
            val newStroke = GestureDescription.StrokeDescription(
                holdPath,
                0L,
                MOVE_SEGMENT_DURATION_MS,
                true
            )
            activeStroke = newStroke
            dispatchStroke(newStroke, onRejectedFallback = null)
        }
    }

    private fun dispatchStroke(
        stroke: GestureDescription.StrokeDescription,
        onRejectedFallback: (() -> Unit)?
    ) {
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        val accepted = service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onRejectedFallback?.invoke()
                }
            },
            handler
        )
        if (!accepted) {
            onRejectedFallback?.invoke()
        }
    }

    private fun hypot(pxX: Float, py: Float): Float = kotlin.math.hypot(pxX, py)

    fun onCursorWake(): Boolean =
        cursorController?.wakeCursor() ?: false

    fun onCursorHide(): Boolean =
        cursorController?.hideCursorNow() ?: false

    fun onCursorMove(dxPx: Float, dyPx: Float): Boolean =
        cursorController?.moveCursorBy(dxPx, dyPx) ?: false

    fun onCursorMoveDp(dxDp: Float, dyDp: Float): Boolean =
        cursorController?.moveCursorByDp(dxDp, dyDp) ?: false

    fun onCursorClick(button: String = "left"): Boolean =
        cursorController?.dispatchCursorClick(button) ?: false

    fun onCursorDrag(phase: String, dxPx: Float = 0f, dyPx: Float = 0f): Boolean =
        cursorController?.dispatchCursorDrag(phase, dxPx, dyPx) ?: false

    fun onCursorDragDp(phase: String, dxDp: Float = 0f, dyDp: Float = 0f): Boolean =
        cursorController?.dispatchCursorDragDp(phase, dxDp, dyDp) ?: false

    fun onTrackpadScroll(phase: String, dxPx: Float, dyPx: Float): Boolean =
        cursorController?.dispatchTrackpadScroll(phase, dxPx, dyPx) ?: false

    fun onTrackpadScrollDp(phase: String, dxDp: Float, dyDp: Float): Boolean =
        cursorController?.dispatchTrackpadScrollDp(phase, dxDp, dyDp) ?: false

    fun onTrackpadFlingDp(flingDxDp: Float, flingDyDp: Float): Boolean =
        cursorController?.dispatchTrackpadFlingDp(flingDxDp, flingDyDp) ?: false

    fun onTwoFingerPinch(phase: String, scaleFactor: Float = 1.0f): Boolean =
        cursorController?.dispatchTwoFingerPinch(phase, scaleFactor) ?: false

    fun onThreeFingerAction(direction: String): Boolean =
        cursorController?.dispatchThreeFingerAction(direction) ?: false

    fun shutdown() {
        handler.removeCallbacksAndMessages(null)
        runCatching { handlerThread.quitSafely() }
        cursorController?.shutdown()
    }
}
