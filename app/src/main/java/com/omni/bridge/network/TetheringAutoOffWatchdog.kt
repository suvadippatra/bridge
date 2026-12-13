package com.omni.bridge.network

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Idle & manual-trigger watchdog for internet sharing / tethering sessions.
 *
 * Tracks [activeStreams] and [lastActivityMs], invoking [onAutoOff] when [activeStreams] remains
 * `0` for [idleTimeoutMs] (default `180_000L` = 3 minutes) or immediately when [triggerNow] is called.
 */
class TetheringAutoOffWatchdog(
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onAutoOff: (reason: String) -> Unit
) {
    val activeStreams = AtomicInteger(0)
    val lastActivityMs = AtomicLong(clockMs())
    val totalBytesTransferred = AtomicLong(0L)

    private val triggered = AtomicBoolean(false)
    private var monitorJob: Job? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start() {
        stop()
        triggered.set(false)
        recordActivity()
        isRunning = true
        monitorJob = scope.launch {
            while (isActive && isRunning) {
                delay(checkIntervalMs)
                if (!isRunning) break
                val streams = activeStreams.get()
                val idleElapsed = clockMs() - lastActivityMs.get()
                if (streams <= 0 && idleElapsed >= idleTimeoutMs) {
                    triggerNow("idle_timeout_${idleTimeoutMs / 1000}s")
                    break
                }
            }
        }
        Log.i(TAG, "Watchdog started (idleTimeoutMs=$idleTimeoutMs)")
    }

    fun stop() {
        isRunning = false
        monitorJob?.cancel()
        monitorJob = null
    }

    fun onStreamOpened() {
        activeStreams.incrementAndGet()
        recordActivity()
    }

    fun onStreamClosed() {
        activeStreams.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        recordActivity()
    }

    fun onBytesTransferred(bytes: Long) {
        if (bytes > 0L) {
            totalBytesTransferred.addAndGet(bytes)
            recordActivity()
        }
    }

    fun recordActivity() {
        lastActivityMs.set(clockMs())
    }

    fun triggerNow(reason: String) {
        if (!triggered.compareAndSet(false, true)) return
        stop()
        Log.i(TAG, "Auto-off triggered: $reason (bytes=${totalBytesTransferred.get()})")
        runCatching { onAutoOff(reason) }
            .onFailure { e -> Log.w(TAG, "onAutoOff callback failed: ${e.message}") }
    }

    companion object {
        private const val TAG = "TetheringWatchdog"
        const val DEFAULT_IDLE_TIMEOUT_MS = 180_000L
        const val DEFAULT_CHECK_INTERVAL_MS = 10_000L
    }
}
