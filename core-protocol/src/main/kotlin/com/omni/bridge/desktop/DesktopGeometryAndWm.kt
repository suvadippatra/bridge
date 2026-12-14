package com.omni.bridge.desktop

import kotlin.math.hypot

data class DesktopPoint(val x: Float, val y: Float)

data class DesktopRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height

    fun contains(px: Float, py: Float): Boolean =
        px in left..right && py in top..bottom
}

enum class ResizeZone {
    NONE,
    LEFT,
    RIGHT,
    TOP,
    BOTTOM,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT
}

enum class WindowSnapZone {
    NONE,
    LEFT_HALF,
    RIGHT_HALF,
    TOP_HALF,
    BOTTOM_HALF,
    MAXIMIZE
}

enum class PointerShape {
    ARROW,
    HORIZONTAL_RESIZE,
    VERTICAL_RESIZE,
    DIAGONAL_NW_SE,
    DIAGONAL_NE_SW
}

data class DesktopWindowState(
    val id: String,
    val title: String,
    val appTag: String,
    val bounds: DesktopRect,
    val zIndex: Int,
    val isMinimized: Boolean = false,
    val isMaximized: Boolean = false,
    val preMaximizeBounds: DesktopRect? = null
)

data class DesktopWorkspaceState(
    val canvasWidth: Float = 1280f,
    val canvasHeight: Float = 720f,
    val dockHeight: Float = 56f,
    val windows: List<DesktopWindowState> = defaultStarterWindows(),
    val activeWindowId: String? = "win_files",
    val activeSnapPreview: WindowSnapZone = WindowSnapZone.NONE,
    val cursorPosition: DesktopPoint = DesktopPoint(640f, 360f),
    val pointerShape: PointerShape = PointerShape.ARROW
) {
    companion object {
        fun defaultStarterWindows(): List<DesktopWindowState> = listOf(
            DesktopWindowState(
                id = "win_files",
                title = "Files",
                appTag = "files",
                bounds = DesktopRect(48f, 44f, 440f, 320f),
                zIndex = 2
            ),
            DesktopWindowState(
                id = "win_comms",
                title = "Comms & Clipboard",
                appTag = "comms",
                bounds = DesktopRect(520f, 76f, 420f, 300f),
                zIndex = 1
            ),
            DesktopWindowState(
                id = "win_audio",
                title = "Bluetooth Audio",
                appTag = "audio",
                bounds = DesktopRect(260f, 210f, 390f, 260f),
                zIndex = 0
            )
        )
    }
}

/**
 * Pure-Kotlin Floating Window Manager:
 * handles hit-testing, edge snapping, minimum bounds clamping, Z-ordering, minimize/maximize, and resize zones.
 */
object DesktopWindowManager {
    private const val MIN_WIDTH = 240f
    private const val MIN_HEIGHT = 180f
    private const val EDGE_HIT_SLOP = 16f
    private const val SNAP_THRESHOLD = 28f

    fun hitTestResizeZone(bounds: DesktopRect, point: DesktopPoint): ResizeZone {
        val nearLeft = point.x in (bounds.left - EDGE_HIT_SLOP)..(bounds.left + EDGE_HIT_SLOP)
        val nearRight = point.x in (bounds.right - EDGE_HIT_SLOP)..(bounds.right + EDGE_HIT_SLOP)
        val nearTop = point.y in (bounds.top - EDGE_HIT_SLOP)..(bounds.top + EDGE_HIT_SLOP)
        val nearBottom = point.y in (bounds.bottom - EDGE_HIT_SLOP)..(bounds.bottom + EDGE_HIT_SLOP)
        return when {
            nearTop && nearLeft -> ResizeZone.TOP_LEFT
            nearTop && nearRight -> ResizeZone.TOP_RIGHT
            nearBottom && nearLeft -> ResizeZone.BOTTOM_LEFT
            nearBottom && nearRight -> ResizeZone.BOTTOM_RIGHT
            nearLeft && point.y in bounds.top..bounds.bottom -> ResizeZone.LEFT
            nearRight && point.y in bounds.top..bounds.bottom -> ResizeZone.RIGHT
            nearTop && point.x in bounds.left..bounds.right -> ResizeZone.TOP
            nearBottom && point.x in bounds.left..bounds.right -> ResizeZone.BOTTOM
            else -> ResizeZone.NONE
        }
    }

    fun pointerShapeFor(zone: ResizeZone): PointerShape = when (zone) {
        ResizeZone.LEFT, ResizeZone.RIGHT -> PointerShape.HORIZONTAL_RESIZE
        ResizeZone.TOP, ResizeZone.BOTTOM -> PointerShape.VERTICAL_RESIZE
        ResizeZone.TOP_LEFT, ResizeZone.BOTTOM_RIGHT -> PointerShape.DIAGONAL_NW_SE
        ResizeZone.TOP_RIGHT, ResizeZone.BOTTOM_LEFT -> PointerShape.DIAGONAL_NE_SW
        ResizeZone.NONE -> PointerShape.ARROW
    }

    fun detectSnapZone(cursor: DesktopPoint, canvasWidth: Float, canvasHeight: Float): WindowSnapZone {
        val quarterW = canvasWidth * 0.25f
        val threeQuarterW = canvasWidth * 0.75f
        return when {
            cursor.y <= SNAP_THRESHOLD && cursor.x in quarterW..threeQuarterW -> WindowSnapZone.MAXIMIZE
            cursor.y <= SNAP_THRESHOLD -> WindowSnapZone.TOP_HALF
            cursor.y >= (canvasHeight - SNAP_THRESHOLD) -> WindowSnapZone.BOTTOM_HALF
            cursor.x <= SNAP_THRESHOLD -> WindowSnapZone.LEFT_HALF
            cursor.x >= (canvasWidth - SNAP_THRESHOLD) -> WindowSnapZone.RIGHT_HALF
            else -> WindowSnapZone.NONE
        }
    }

    fun snapBounds(zone: WindowSnapZone, canvasWidth: Float, canvasHeight: Float, dockHeight: Float): DesktopRect? {
        val usableH = (canvasHeight - dockHeight).coerceAtLeast(MIN_HEIGHT)
        val halfH = (usableH / 2f).coerceAtLeast(MIN_HEIGHT)
        return when (zone) {
            WindowSnapZone.LEFT_HALF -> DesktopRect(0f, 0f, canvasWidth / 2f, usableH)
            WindowSnapZone.RIGHT_HALF -> DesktopRect(canvasWidth / 2f, 0f, canvasWidth / 2f, usableH)
            WindowSnapZone.TOP_HALF -> DesktopRect(0f, 0f, canvasWidth, halfH)
            WindowSnapZone.BOTTOM_HALF -> DesktopRect(0f, usableH - halfH, canvasWidth, halfH)
            WindowSnapZone.MAXIMIZE -> DesktopRect(0f, 0f, canvasWidth, usableH)
            WindowSnapZone.NONE -> null
        }
    }

    fun focusWindow(state: DesktopWorkspaceState, windowId: String): DesktopWorkspaceState {
        val topZ = (state.windows.maxOfOrNull { it.zIndex } ?: 0) + 1
        return state.copy(
            activeWindowId = windowId,
            windows = state.windows.map { win ->
                if (win.id == windowId) win.copy(zIndex = topZ, isMinimized = false) else win
            }
        )
    }

    fun moveWindow(state: DesktopWorkspaceState, windowId: String, dx: Float, dy: Float): DesktopWorkspaceState {
        val usableH = (state.canvasHeight - state.dockHeight).coerceAtLeast(MIN_HEIGHT)
        return state.copy(
            windows = state.windows.map { win ->
                if (win.id != windowId) win else {
                    val newLeft = (win.bounds.left + dx).coerceIn(-win.bounds.width * 0.5f, state.canvasWidth - 64f)
                    val newTop = (win.bounds.top + dy).coerceIn(0f, usableH - 48f)
                    win.copy(
                        bounds = win.bounds.copy(left = newLeft, top = newTop),
                        isMaximized = false
                    )
                }
            }
        )
    }

    fun resizeWindow(
        state: DesktopWorkspaceState,
        windowId: String,
        zone: ResizeZone,
        dx: Float,
        dy: Float
    ): DesktopWorkspaceState {
        return state.copy(
            windows = state.windows.map { win ->
                if (win.id != windowId) win else {
                    var l = win.bounds.left
                    var t = win.bounds.top
                    var w = win.bounds.width
                    var h = win.bounds.height
                    when (zone) {
                        ResizeZone.RIGHT -> w = (w + dx).coerceAtLeast(MIN_WIDTH)
                        ResizeZone.BOTTOM -> h = (h + dy).coerceAtLeast(MIN_HEIGHT)
                        ResizeZone.LEFT -> {
                            val nextW = (w - dx).coerceAtLeast(MIN_WIDTH)
                            l += (w - nextW)
                            w = nextW
                        }
                        ResizeZone.TOP -> {
                            val nextH = (h - dy).coerceAtLeast(MIN_HEIGHT)
                            t += (h - nextH)
                            h = nextH
                        }
                        ResizeZone.BOTTOM_RIGHT -> {
                            w = (w + dx).coerceAtLeast(MIN_WIDTH)
                            h = (h + dy).coerceAtLeast(MIN_HEIGHT)
                        }
                        ResizeZone.BOTTOM_LEFT -> {
                            val nextW = (w - dx).coerceAtLeast(MIN_WIDTH)
                            l += (w - nextW)
                            w = nextW
                            h = (h + dy).coerceAtLeast(MIN_HEIGHT)
                        }
                        ResizeZone.TOP_RIGHT -> {
                            w = (w + dx).coerceAtLeast(MIN_WIDTH)
                            val nextH = (h - dy).coerceAtLeast(MIN_HEIGHT)
                            t += (h - nextH)
                            h = nextH
                        }
                        ResizeZone.TOP_LEFT -> {
                            val nextW = (w - dx).coerceAtLeast(MIN_WIDTH)
                            l += (w - nextW)
                            w = nextW
                            val nextH = (h - dy).coerceAtLeast(MIN_HEIGHT)
                            t += (h - nextH)
                            h = nextH
                        }
                        ResizeZone.NONE -> Unit
                    }
                    win.copy(bounds = DesktopRect(l, t.coerceAtLeast(0f), w, h), isMaximized = false)
                }
            }
        )
    }

    fun toggleMaximize(state: DesktopWorkspaceState, windowId: String): DesktopWorkspaceState {
        val usableH = (state.canvasHeight - state.dockHeight).coerceAtLeast(MIN_HEIGHT)
        return state.copy(
            windows = state.windows.map { win ->
                if (win.id != windowId) win else if (win.isMaximized) {
                    win.copy(
                        bounds = win.preMaximizeBounds ?: DesktopRect(64f, 64f, 440f, 320f),
                        isMaximized = false,
                        preMaximizeBounds = null
                    )
                } else {
                    win.copy(
                        preMaximizeBounds = win.bounds,
                        bounds = DesktopRect(0f, 0f, state.canvasWidth, usableH),
                        isMaximized = true,
                        isMinimized = false
                    )
                }
            }
        )
    }

    fun toggleMinimize(state: DesktopWorkspaceState, windowId: String): DesktopWorkspaceState {
        return state.copy(
            windows = state.windows.map { win ->
                if (win.id == windowId) win.copy(isMinimized = !win.isMinimized) else win
            }
        )
    }
}

sealed interface TouchpadAction {
    data class MoveCursor(val dx: Float, val dy: Float) : TouchpadAction
    data object PrimaryClick : TouchpadAction
    data object SecondaryClick : TouchpadAction
    data object LongPressClick : TouchpadAction
    data class DragStart(val dx: Float = 0f, val dy: Float = 0f) : TouchpadAction
    data class DragMove(val dx: Float, val dy: Float) : TouchpadAction
    data object DragEnd : TouchpadAction
    data class Scroll(val dx: Float, val dy: Float) : TouchpadAction
    data class PinchZoom(val scaleFactor: Float) : TouchpadAction
    data object ThreeFingerRecents : TouchpadAction
    data object ThreeFingerHome : TouchpadAction
    data object ThreeFingerBack : TouchpadAction
    data object ThreeFingerAppSwitch : TouchpadAction
    data class ThreeFingerDrag(val dx: Float, val dy: Float) : TouchpadAction
}

/**
 * Laptop-grade Virtual Trackpad gesture recognizer tuned for 60Hz/90Hz/120Hz/144Hz screens.
 *
 * Uses DPI-normalized 3-zone libinput-style acceleration (precision slow zone, linear cruise zone,
 * ballistic flick zone) with sub-pixel remainder accumulation so slow precision movements never
 * stall against a sticky deadzone, plus 2-finger scroll fling velocity computation.
 */
class TouchpadGestureRecognizer(
    var sensitivity: Float = 1.35f,
    var accelerationExponent: Float = 1.28f,
    var naturalScroll: Boolean = true
) {
    companion object {
        const val DEADZONE_PX = 0.35f
        const val PRECISION_SPEED_DP_PER_MS = 0.08f
        const val CRUISE_SPEED_DP_PER_MS = 0.45f
        const val TAP_MAX_TRAVEL_PX = 14f
        const val TAP_MAX_DURATION_MS = 240L
        const val LONG_PRESS_MIN_DURATION_MS = 450L
        const val DOUBLE_TAP_WINDOW_MS = 280L
        const val TWO_FINGER_TAP_MAX_TRAVEL_PX = 20f
        const val TWO_FINGER_TAP_MAX_DURATION_MS = 280L
        const val THREE_FINGER_FLICK_THRESHOLD_PX = 68f
        const val SCROLL_FLING_MIN_VELOCITY_DP_PER_SEC = 180f
    }

    private var remainderX: Float = 0f
    private var remainderY: Float = 0f

    fun resetAccumulators() {
        remainderX = 0f
        remainderY = 0f
    }

    /**
     * DPI-normalized 3-zone libinput-style pointer acceleration with sub-pixel remainder carry.
     * Returns accelerated displacement in dp so movement feels identical across phones & tablets.
     */
    fun computeAcceleratedDeltaDp(dxDp: Float, dyDp: Float, dtMs: Float): DesktopPoint {
        val clampedDt = dtMs.coerceIn(4f, 50f)
        val distanceDp = hypot(dxDp.toDouble(), dyDp.toDouble()).toFloat()
        if (distanceDp < 0.01f) return DesktopPoint(0f, 0f)

        val speedDpPerMs = distanceDp / clampedDt
        val curveGain = when {
            speedDpPerMs < PRECISION_SPEED_DP_PER_MS -> {
                // Zone 1: Precision micro-targeting
                0.68f + (speedDpPerMs / PRECISION_SPEED_DP_PER_MS) * 0.27f
            }
            speedDpPerMs < CRUISE_SPEED_DP_PER_MS -> {
                // Zone 2: Smooth linear cruise
                val t = (speedDpPerMs - PRECISION_SPEED_DP_PER_MS) / (CRUISE_SPEED_DP_PER_MS - PRECISION_SPEED_DP_PER_MS)
                0.95f + t * 0.80f
            }
            else -> {
                // Zone 3: Fast cross-screen flick
                val excess = (speedDpPerMs - CRUISE_SPEED_DP_PER_MS).coerceAtMost(2.5f)
                (1.75f + excess * 0.62f).coerceAtMost(3.25f)
            }
        }

        val scale = sensitivity * curveGain
        val rawOutX = dxDp * scale + remainderX
        val rawOutY = dyDp * scale + remainderY

        // Emit quarter-dp quantized increments while preserving exact fractional remainder
        val emitX = kotlin.math.truncate(rawOutX * 4f) / 4f
        val emitY = kotlin.math.truncate(rawOutY * 4f) / 4f
        remainderX = rawOutX - emitX
        remainderY = rawOutY - emitY
        return DesktopPoint(emitX, emitY)
    }

    fun computeAcceleratedDelta(rawDx: Float, rawDy: Float, dtMs: Float, density: Float = 1f): DesktopPoint {
        val safeDensity = density.coerceAtLeast(0.5f)
        val dpResult = computeAcceleratedDeltaDp(rawDx / safeDensity, rawDy / safeDensity, dtMs)
        return DesktopPoint(dpResult.x * safeDensity, dpResult.y * safeDensity)
    }

    fun computeScrollFlingDelta(vxDpPerSec: Float, vyDpPerSec: Float): DesktopPoint? {
        val speed = hypot(vxDpPerSec.toDouble(), vyDpPerSec.toDouble()).toFloat()
        if (speed < SCROLL_FLING_MIN_VELOCITY_DP_PER_SEC) return null
        val sign = if (naturalScroll) 1f else -1f
        val flingX = (vxDpPerSec * 0.24f * sign).coerceIn(-360f, 360f)
        val flingY = (vyDpPerSec * 0.24f * sign).coerceIn(-480f, 480f)
        return DesktopPoint(flingX, flingY)
    }

    fun classifySingleFingerTap(elapsedMs: Long, totalTravelPx: Float): TouchpadAction? {
        if (totalTravelPx > TAP_MAX_TRAVEL_PX) return null
        return when {
            elapsedMs >= LONG_PRESS_MIN_DURATION_MS -> TouchpadAction.LongPressClick
            elapsedMs <= TAP_MAX_DURATION_MS -> TouchpadAction.PrimaryClick
            else -> null
        }
    }

    fun isDoubleTapDragStart(nowMs: Long, lastPrimaryTapUpMs: Long): Boolean {
        val delta = nowMs - lastPrimaryTapUpMs
        return delta in 1L..DOUBLE_TAP_WINDOW_MS
    }

    fun classifyTwoFingerTap(elapsedMs: Long, maxTravelPx: Float): TouchpadAction.SecondaryClick? {
        return if (maxTravelPx <= TWO_FINGER_TAP_MAX_TRAVEL_PX && elapsedMs <= TWO_FINGER_TAP_MAX_DURATION_MS) {
            TouchpadAction.SecondaryClick
        } else {
            null
        }
    }

    fun classifyTwoFingerScroll(rawDx: Float, rawDy: Float, scrollGain: Float = 1.65f): TouchpadAction.Scroll? {
        val distance = hypot(rawDx.toDouble(), rawDy.toDouble()).toFloat()
        if (distance < DEADZONE_PX) return null
        val sign = if (naturalScroll) 1f else -1f
        return TouchpadAction.Scroll(rawDx * scrollGain * sign, rawDy * scrollGain * sign)
    }

    fun classifyPinchZoom(previousSpanPx: Float, currentSpanPx: Float): TouchpadAction.PinchZoom? {
        if (previousSpanPx <= 24f || currentSpanPx <= 24f) return null
        val spanDelta = kotlin.math.abs(currentSpanPx - previousSpanPx)
        if (spanDelta < 5f) return null
        val ratio = (currentSpanPx / previousSpanPx).coerceIn(0.75f, 1.35f)
        return TouchpadAction.PinchZoom(ratio)
    }

    fun classifyThreeFingerSwipe(totalDx: Float, totalDy: Float): TouchpadAction? {
        val absX = kotlin.math.abs(totalDx)
        val absY = kotlin.math.abs(totalDy)
        return if (absY >= absX) {
            when {
                totalDy < -THREE_FINGER_FLICK_THRESHOLD_PX -> TouchpadAction.ThreeFingerRecents
                totalDy > THREE_FINGER_FLICK_THRESHOLD_PX -> TouchpadAction.ThreeFingerHome
                else -> null
            }
        } else {
            when {
                totalDx < -THREE_FINGER_FLICK_THRESHOLD_PX -> TouchpadAction.ThreeFingerBack
                totalDx > THREE_FINGER_FLICK_THRESHOLD_PX -> TouchpadAction.ThreeFingerAppSwitch
                else -> null
            }
        }
    }

    fun classifyThreeFingerDrag(rawDx: Float, rawDy: Float): TouchpadAction.ThreeFingerDrag? {
        val distance = hypot(rawDx.toDouble(), rawDy.toDouble()).toFloat()
        if (distance < DEADZONE_PX) return null
        return TouchpadAction.ThreeFingerDrag(rawDx, rawDy)
    }
}
