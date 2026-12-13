package com.omni.bridge.desktop

data class SmartWebcamFaceBox(
    val centerX: Float,
    val centerY: Float,
    val widthNorm: Float,
    val heightNorm: Float
)

data class SmartWebcamFrameTransform(
    val zoom: Float = 1.0f,
    val panX: Float = 0.5f,
    val panY: Float = 0.5f,
    val faceDetected: Boolean = false
)

/**
 * Pure-Kotlin EMA (`alpha = 0.15f`) Smart Webcam Auto-Framing & Auto-Zoom engine.
 * Smoothly tracks a detected subject face box and clamps zoom strictly within `[1.0x, 3.0x]`.
 */
class SmartWebcamTracker(
    private val alpha: Float = 0.15f,
    private val targetFaceFraction: Float = 0.35f,
    private val minZoom: Float = 1.0f,
    private val maxZoom: Float = 3.0f
) {
    private var currentZoom = 1.0f
    private var currentPanX = 0.5f
    private var currentPanY = 0.5f

    fun reset(): SmartWebcamFrameTransform {
        currentZoom = minZoom
        currentPanX = 0.5f
        currentPanY = 0.5f
        return SmartWebcamFrameTransform(currentZoom, currentPanX, currentPanY, false)
    }

    fun update(faceBox: SmartWebcamFaceBox?): SmartWebcamFrameTransform {
        if (faceBox == null) {
            currentZoom += (minZoom - currentZoom) * (alpha * 0.5f)
            currentPanX += (0.5f - currentPanX) * (alpha * 0.5f)
            currentPanY += (0.5f - currentPanY) * (alpha * 0.5f)
            return SmartWebcamFrameTransform(
                zoom = currentZoom.coerceIn(minZoom, maxZoom),
                panX = currentPanX.coerceIn(0f, 1f),
                panY = currentPanY.coerceIn(0f, 1f),
                faceDetected = false
            )
        }

        val faceSize = maxOf(faceBox.widthNorm, faceBox.heightNorm).coerceIn(0.08f, 1.0f)
        val desiredZoom = (targetFaceFraction / faceSize).coerceIn(minZoom, maxZoom)
        val halfSpan = 0.5f / desiredZoom
        val desiredPanX = faceBox.centerX.coerceIn(halfSpan, 1f - halfSpan)
        val desiredPanY = faceBox.centerY.coerceIn(halfSpan, 1f - halfSpan)

        currentZoom += (desiredZoom - currentZoom) * alpha
        currentPanX += (desiredPanX - currentPanX) * alpha
        currentPanY += (desiredPanY - currentPanY) * alpha

        return SmartWebcamFrameTransform(
            zoom = currentZoom.coerceIn(minZoom, maxZoom),
            panX = currentPanX.coerceIn(0f, 1f),
            panY = currentPanY.coerceIn(0f, 1f),
            faceDetected = true
        )
    }
}
