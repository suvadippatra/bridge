package com.omni.bridge.remote

import android.view.Choreographer
import kotlin.math.abs

/**
 * VSync-driven kinetic inertia engine for the Remote Trackpad & two-finger scroll.
 *
 * Uses Android's [Choreographer] frame callbacks on device to emit smooth decaying cursor/scroll
 * deltas after finger lift (`friction = 0.90f` per 60 Hz frame, stopping cleanly below `0.4f px`).
 * Includes pure-Kotlin [stepVelocity] math so decay physics can be unit-tested deterministically.
 */
class TouchpadInertiaEngine(
    private val frictionPerFrame: Float = DEFAULT_FRICTION,
    private val stopThresholdPx: Float = DEFAULT_STOP_THRESHOLD,
    private val onInertiaDelta: (dx: Float, dy: Float, isScroll: Boolean) -> Unit
) {
    private var vx: Float = 0f
    private var vy: Float = 0f
    private var isScrollMode: Boolean = false
    @Volatile
    private var running: Boolean = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val (nextVx, nextVy, active) = stepVelocity(
                vx = vx,
                vy = vy,
                friction = frictionPerFrame,
                stopThreshold = stopThresholdPx
            )
            if (!active) {
                cancel()
                return
            }
            onInertiaDelta(vx, vy, isScrollMode)
            vx = nextVx
            vy = nextVy
            runCatching { Choreographer.getInstance().postFrameCallback(this) }
                .onFailure { cancel() }
        }
    }

    fun isRunning(): Boolean = running

    /**
     * Starts kinetic glide with initial per-frame velocity (`px/frame` at 60 Hz).
     */
    fun fling(initialVxPerFrame: Float, initialVyPerFrame: Float, isScroll: Boolean = false) {
        cancel()
        if (abs(initialVxPerFrame) < stopThresholdPx && abs(initialVyPerFrame) < stopThresholdPx) {
            return
        }
        vx = initialVxPerFrame.coerceIn(-MAX_VELOCITY_PER_FRAME, MAX_VELOCITY_PER_FRAME)
        vy = initialVyPerFrame.coerceIn(-MAX_VELOCITY_PER_FRAME, MAX_VELOCITY_PER_FRAME)
        isScrollMode = isScroll
        running = true
        runCatching { Choreographer.getInstance().postFrameCallback(frameCallback) }
            .onFailure { running = false }
    }

    /**
     * Immediately halts any in-flight inertia glide (called on pointer down or screen exit).
     */
    fun cancel() {
        running = false
        vx = 0f
        vy = 0f
        runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
    }

    companion object {
        const val DEFAULT_FRICTION = 0.90f
        const val DEFAULT_STOP_THRESHOLD = 0.4f
        const val MAX_VELOCITY_PER_FRAME = 140f

        data class InertiaStep(
            val nextVx: Float,
            val nextVy: Float,
            val shouldContinue: Boolean
        )

        fun stepVelocity(
            vx: Float,
            vy: Float,
            friction: Float = DEFAULT_FRICTION,
            stopThreshold: Float = DEFAULT_STOP_THRESHOLD
        ): InertiaStep {
            if (abs(vx) < stopThreshold && abs(vy) < stopThreshold) {
                return InertiaStep(0f, 0f, false)
            }
            val nx = vx * friction
            val ny = vy * friction
            val keepGoing = abs(nx) >= stopThreshold || abs(ny) >= stopThreshold
            return InertiaStep(
                nextVx = if (keepGoing) nx else 0f,
                nextVy = if (keepGoing) ny else 0f,
                shouldContinue = keepGoing
            )
        }
    }
}
