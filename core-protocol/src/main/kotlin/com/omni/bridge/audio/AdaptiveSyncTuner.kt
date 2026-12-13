package com.omni.bridge.audio

import com.omni.bridge.AudioTransportMode

/**
 * Automatic Low-Latency Sync & Playout Buffer Tuner.
 *
 * Replaces the old manual Play/Pause Sync Lead Time slider and Wi-Fi/Balanced preset buttons
 * by dynamically computing minimal scheduling lead time and jitter buffer depth from live
 * round-trip time (RTT) and active transport characteristics.
 */
object AdaptiveSyncTuner {

    /**
     * Computes the exact Play/Pause/Seek execution lead time in milliseconds so all devices
     * receive the command and execute at the exact same synchronized instant without artificial lag.
     */
    fun computeActionLeadTimeMs(bestRttMs: Long, jitterMs: Long = 6L, isBluetooth: Boolean = false): Long {
        if (bestRttMs <= 0L) {
            return if (isBluetooth) 110L else 55L
        }
        val halfRtt = bestRttMs / 2L
        val safetyMargin = 3L * jitterMs.coerceIn(2L, 25L) + if (isBluetooth) 35L else 18L
        return (halfRtt + safetyMargin).coerceIn(35L, 220L)
    }

    /**
     * Computes the optimal live capture playout buffer delay in milliseconds.
     */
    fun computeAdaptiveMasterBufferMs(
        transportMode: AudioTransportMode,
        bestRttMs: Long,
        lateFramesDropped: Long
    ): Long {
        val baseMs = when (transportMode) {
            AudioTransportMode.WIFI_UDP_PCM48, AudioTransportMode.IDLE -> 42L
            AudioTransportMode.BLUETOOTH_RFCOMM_MONO16 -> 135L
        }
        val rttBonus = (bestRttMs / 3L).coerceIn(0L, 45L)
        val dropAdaptation = ((lateFramesDropped / 15L) * 5L).coerceIn(0L, 40L)
        return (baseMs + rttBonus + dropAdaptation).coerceIn(35L, 220L)
    }

    fun computeMasterSpeakerDelayMs(bestRttMs: Long, isBluetooth: Boolean = false): Long {
        val mode = if (isBluetooth) {
            AudioTransportMode.BLUETOOTH_RFCOMM_MONO16
        } else {
            AudioTransportMode.WIFI_UDP_PCM48
        }
        return computeAdaptiveMasterBufferMs(
            transportMode = mode,
            bestRttMs = bestRttMs,
            lateFramesDropped = 0L
        )
    }

    /**
     * Produces a concise user-facing latency status hint (suggesting Wi-Fi when on Bluetooth).
     */
    fun buildConnectionLatencyHint(
        transportMode: AudioTransportMode,
        bestRttMs: Long
    ): String {
        val estLatency = if (bestRttMs > 0L) (bestRttMs / 2L + 28L).coerceAtLeast(18L) else 35L
        return when (transportMode) {
            AudioTransportMode.BLUETOOTH_RFCOMM_MONO16 ->
                "Bluetooth Sync Active · Connect via Wi-Fi or Hotspot for ultra-low latency"
            AudioTransportMode.WIFI_UDP_PCM48 ->
                "Wi-Fi Ultra-Low Latency Sync Active (~${estLatency}ms)"
            AudioTransportMode.IDLE ->
                "Automatic Low-Latency Sync Ready (~${estLatency}ms)"
        }
    }
}
