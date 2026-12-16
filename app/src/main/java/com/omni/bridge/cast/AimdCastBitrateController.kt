package com.omni.bridge.cast

import kotlin.math.roundToInt

/**
 * Additive-Increase / Multiplicative-Decrease (AIMD) adaptive video bitrate controller
 * for low-latency H.264 screen & camera casting.
 *
 * - **Additive Increase**: Gently ramps bitrate upward by `+350 kbps` every 2 seconds
 *   when link RTT is healthy (`<= 40 ms`) and send queue depth is low (`<= 2` frames).
 * - **Multiplicative Decrease**: Immediately cuts bitrate by `0.65x` when frame drops,
 *   high queue pressure (`>= 5`), or elevated RTT (`>= 85 ms`) occur, preventing receiver stalls.
 */
class AimdCastBitrateController(
    val minBitrateBps: Int = 1_200_000,
    val maxBitrateBps: Int = 12_000_000,
    initialBitrateBps: Int = 5_000_000,
    private val additiveStepBps: Int = 350_000,
    private val multiplicativeFactor: Double = 0.65,
    private val increaseCooldownMs: Long = 2_000L,
    private val decreaseCooldownMs: Long = 800L,
    private val onBitrateUpdated: (Int) -> Unit = {}
) {
    @Volatile
    private var currentBitrateBps: Int = initialBitrateBps.coerceIn(minBitrateBps, maxBitrateBps)
    private var lastIncreaseMs: Long = 0L
    private var lastDecreaseMs: Long = 0L

    fun currentBitrate(): Int = currentBitrateBps

    fun reset(targetBitrateBps: Int = 5_000_000) {
        currentBitrateBps = targetBitrateBps.coerceIn(minBitrateBps, maxBitrateBps)
        lastIncreaseMs = 0L
        lastDecreaseMs = 0L
    }

    /**
     * Evaluates latest link congestion sample and returns the resulting bitrate in bps.
     * Invokes [onBitrateUpdated] whenever the encoder target bitrate changes.
     */
    fun onTelemetrySample(
        rttMs: Long,
        pendingQueueFrames: Int,
        droppedFramesSinceLast: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val congested = droppedFramesSinceLast > 0 || pendingQueueFrames >= 5 || rttMs >= 85L
        if (congested) {
            if (nowMs - lastDecreaseMs >= decreaseCooldownMs) {
                val next = (currentBitrateBps * multiplicativeFactor)
                    .roundToInt()
                    .coerceIn(minBitrateBps, maxBitrateBps)
                lastDecreaseMs = nowMs
                if (next != currentBitrateBps) {
                    currentBitrateBps = next
                    onBitrateUpdated(next)
                }
            }
            return currentBitrateBps
        }

        val healthy = rttMs in 1L..40L && pendingQueueFrames <= 2
        if (healthy && nowMs - lastIncreaseMs >= increaseCooldownMs && nowMs - lastDecreaseMs >= increaseCooldownMs) {
            val next = (currentBitrateBps + additiveStepBps).coerceIn(minBitrateBps, maxBitrateBps)
            lastIncreaseMs = nowMs
            if (next != currentBitrateBps) {
                currentBitrateBps = next
                onBitrateUpdated(next)
            }
        }
        return currentBitrateBps
    }
}
