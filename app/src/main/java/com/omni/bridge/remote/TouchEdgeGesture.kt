package com.omni.bridge.remote

import android.accessibilityservice.AccessibilityService
import kotlin.math.abs

/**
 * Classifies inward bezel swipe gestures on remote screens and maps them to system global actions.
 * Works on both Android 8 (SDK 26..27) and Android 9+ (SDK 28..35).
 */
object TouchEdgeGesture {

    enum class BezelAction(val globalActionId: Int, val label: String) {
        BACK(AccessibilityService.GLOBAL_ACTION_BACK, "Back"),
        HOME(AccessibilityService.GLOBAL_ACTION_HOME, "Home"),
        RECENTS(AccessibilityService.GLOBAL_ACTION_RECENTS, "Recents"),
        NOTIFICATIONS(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "Notifications")
    }

    private const val EDGE_ZONE_RATIO = 0.045f       // Outer 4.5% of screen width/height triggers bezel check
    private const val MIN_SWIPE_TRAVEL_RATIO = 0.09f // Must travel at least 9% inward

    /**
     * Evaluates a gesture from normalized (startX, startY) in [0..1] to (endX, endY) in [0..1].
     * Returns a BezelAction if the gesture started on the screen bezel and swiped inward cleanly,
     * or null if it is a regular in-content touch/drag.
     */
    fun classifyNormalizedEdgeSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): BezelAction? {
        if (durationMs > 900L) return null // Slow hold-drags are content drags, not bezel swipes
        val dx = endX - startX
        val dy = endY - startY

        // 1. Left bezel inward swipe -> BACK
        if (startX <= EDGE_ZONE_RATIO && dx >= MIN_SWIPE_TRAVEL_RATIO && abs(dx) > abs(dy) * 1.2f) {
            return BezelAction.BACK
        }
        // 2. Right bezel inward swipe -> BACK
        if (startX >= (1f - EDGE_ZONE_RATIO) && -dx >= MIN_SWIPE_TRAVEL_RATIO && abs(dx) > abs(dy) * 1.2f) {
            return BezelAction.BACK
        }
        // 3. Bottom bezel upward swipe -> HOME (fast swipe) or RECENTS (longer hold/mid-travel swipe)
        if (startY >= (1f - EDGE_ZONE_RATIO) && -dy >= MIN_SWIPE_TRAVEL_RATIO && abs(dy) > abs(dx) * 1.2f) {
            return if (durationMs >= 360L || -dy >= 0.28f) {
                BezelAction.RECENTS
            } else {
                BezelAction.HOME
            }
        }
        // 4. Top bezel downward swipe -> NOTIFICATIONS
        if (startY <= EDGE_ZONE_RATIO && dy >= MIN_SWIPE_TRAVEL_RATIO && abs(dy) > abs(dx) * 1.2f) {
            return BezelAction.NOTIFICATIONS
        }
        return null
    }
}
