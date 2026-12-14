package com.omni.bridge.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.util.Log

/**
 * Callback-paced continuous gesture state machine for Android [AccessibilityService.dispatchGesture].
 *
 * Android cancels an in-flight continuous stroke (`willContinue = true`) if a second
 * `dispatchGesture()` call arrives before the previous segment invokes
 * `GestureResultCallback.onCompleted()`.
 *
 * [ContinuousGesturePacer] guarantees strict single-flight pacing:
 * - While a segment is in flight, incoming `(dx, dy)` moves coalesce into a pending accumulator.
 * - The next `continueStroke()` segment is dispatched ONLY inside `onCompleted()`.
 * - If `"end"` arrives while a segment is still in flight, it sets `pendingEnd = true` and
 *   cleanly lifts the virtual finger (`willContinue = false`) as soon as the current segment finishes.
 */
class ContinuousGesturePacer(
    private val segmentDurationMs: Long = 16L,
    private val dispatcher: SegmentDispatcher
) {
    interface SegmentDispatcher {
        fun dispatchStart(
            startX: Float,
            startY: Float,
            durationMs: Long,
            onCompleted: () -> Unit,
            onCancelled: () -> Unit
        ): Boolean

        fun dispatchContinue(
            fromX: Float,
            fromY: Float,
            toX: Float,
            toY: Float,
            durationMs: Long,
            willContinue: Boolean,
            onCompleted: () -> Unit,
            onCancelled: () -> Unit
        ): Boolean

        fun resetInternalStroke()
    }

    private var isActive: Boolean = false
    private var isInFlight: Boolean = false
    private var currentX: Float = 0f
    private var currentY: Float = 0f
    private var minX: Float = 1f
    private var maxX: Float = 1079f
    private var minY: Float = 1f
    private var maxY: Float = 2399f

    private var pendingDx: Float = 0f
    private var pendingDy: Float = 0f
    private var pendingEnd: Boolean = false

    @Volatile
    var completedSegments: Int = 0
        private set

    @Volatile
    var cancelledCount: Int = 0
        private set

    fun isGestureActive(): Boolean = isActive

    fun start(anchorX: Float, anchorY: Float, screenW: Int, screenH: Int) {
        cancelAndReset()
        minX = 2f
        minY = 2f
        maxX = (screenW - 2).coerceAtLeast(4).toFloat()
        maxY = (screenH - 2).coerceAtLeast(4).toFloat()
        currentX = anchorX.coerceIn(minX, maxX)
        currentY = anchorY.coerceIn(minY, maxY)
        isActive = true
        isInFlight = true
        pendingDx = 0f
        pendingDy = 0f
        pendingEnd = false

        val ok = dispatcher.dispatchStart(
            startX = currentX,
            startY = currentY,
            durationMs = segmentDurationMs,
            onCompleted = { onSegmentCompleted() },
            onCancelled = { onSegmentCancelled() }
        )
        if (!ok) {
            onSegmentCancelled()
        }
    }

    fun enqueueMoveDelta(dx: Float, dy: Float, screenW: Int, screenH: Int, fallbackAnchorX: Float, fallbackAnchorY: Float) {
        if (!isActive) {
            start(fallbackAnchorX, fallbackAnchorY, screenW, screenH)
        }
        pendingDx += dx
        pendingDy += dy
        if (!isInFlight) {
            flushNextSegment()
        }
    }

    fun enqueueAbsoluteTarget(targetX: Float, targetY: Float, screenW: Int, screenH: Int) {
        if (!isActive) {
            start(targetX, targetY, screenW, screenH)
            return
        }
        val clampedX = targetX.coerceIn(minX, maxX)
        val clampedY = targetY.coerceIn(minY, maxY)
        pendingDx = clampedX - currentX
        pendingDy = clampedY - currentY
        if (!isInFlight) {
            flushNextSegment()
        }
    }

    fun requestEnd() {
        if (!isActive) return
        pendingEnd = true
        if (!isInFlight) {
            flushNextSegment()
        }
    }

    fun refreshHoldIfIdle() {
        if (!isActive || isInFlight || pendingEnd) return
        isInFlight = true
        val ok = dispatcher.dispatchContinue(
            fromX = currentX,
            fromY = currentY,
            toX = (currentX + 0.1f).coerceIn(minX, maxX),
            toY = (currentY + 0.1f).coerceIn(minY, maxY),
            durationMs = segmentDurationMs,
            willContinue = true,
            onCompleted = { onSegmentCompleted() },
            onCancelled = { onSegmentCancelled() }
        )
        if (!ok) onSegmentCancelled()
    }

    fun cancelAndReset() {
        isActive = false
        isInFlight = false
        pendingDx = 0f
        pendingDy = 0f
        pendingEnd = false
        dispatcher.resetInternalStroke()
    }

    private fun onSegmentCompleted() {
        completedSegments++
        isInFlight = false
        if (!isActive) return
        if (pendingEnd || pendingDx != 0f || pendingDy != 0f) {
            flushNextSegment()
        }
    }

    private fun onSegmentCancelled() {
        cancelledCount++
        cancelAndReset()
    }

    private fun flushNextSegment() {
        if (!isActive || isInFlight) return
        val dx = pendingDx
        val dy = pendingDy
        pendingDx = 0f
        pendingDy = 0f

        val nextX = (currentX + dx).coerceIn(minX, maxX)
        val nextY = (currentY + dy).coerceIn(minY, maxY)
        val fromX = currentX
        val fromY = currentY
        currentX = nextX
        currentY = nextY

        val willContinue = !pendingEnd
        if (!willContinue) {
            isActive = false
        }
        isInFlight = true
        val ok = dispatcher.dispatchContinue(
            fromX = fromX,
            fromY = fromY,
            toX = nextX,
            toY = nextY,
            durationMs = segmentDurationMs,
            willContinue = willContinue,
            onCompleted = { onSegmentCompleted() },
            onCancelled = { onSegmentCancelled() }
        )
        if (!ok) {
            onSegmentCancelled()
        } else if (!willContinue) {
            dispatcher.resetInternalStroke()
        }
    }

    /**
     * Android [AccessibilityService] implementation of [SegmentDispatcher] using
     * `StrokeDescription.continueStroke()` strictly serialized on `gestureHandler`.
     */
    class AndroidAccessibilityDispatcher(
        private val service: AccessibilityService,
        private val gestureHandler: Handler
    ) : SegmentDispatcher {
        private var currentStroke: GestureDescription.StrokeDescription? = null

        override fun dispatchStart(
            startX: Float,
            startY: Float,
            durationMs: Long,
            onCompleted: () -> Unit,
            onCancelled: () -> Unit
        ): Boolean = runCatching {
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(startX + 0.1f, startY + 0.1f)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(10L), true)
            currentStroke = stroke
            dispatch(stroke, onCompleted, onCancelled)
        }.getOrElse {
            Log.w("GesturePacer", "dispatchStart error: ${it.message}")
            false
        }

        override fun dispatchContinue(
            fromX: Float,
            fromY: Float,
            toX: Float,
            toY: Float,
            durationMs: Long,
            willContinue: Boolean,
            onCompleted: () -> Unit,
            onCancelled: () -> Unit
        ): Boolean = runCatching {
            val prev = currentStroke ?: return false
            val path = Path().apply {
                moveTo(fromX, fromY)
                if (fromX == toX && fromY == toY) {
                    lineTo(toX + 0.05f, toY + 0.05f)
                } else {
                    lineTo(toX, toY)
                }
            }
            val next = prev.continueStroke(path, 0L, durationMs.coerceAtLeast(10L), willContinue)
            currentStroke = if (willContinue) next else null
            dispatch(next, onCompleted, onCancelled)
        }.getOrElse {
            Log.w("GesturePacer", "dispatchContinue error: ${it.message}")
            false
        }

        override fun resetInternalStroke() {
            currentStroke = null
        }

        private fun dispatch(
            stroke: GestureDescription.StrokeDescription,
            onCompleted: () -> Unit,
            onCancelled: () -> Unit
        ): Boolean {
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            return service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onCompleted()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onCancelled()
                    }
                },
                gestureHandler
            )
        }
    }
}
