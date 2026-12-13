package com.omni.bridge.usb

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Snapshot of active USB transfer throughput and progress emitted every 1,000 ms.
 */
data class UsbTransferTelemetry(
    val sessionId: String,
    val fileName: String,
    val linkMode: String,
    val instantMbPerSec: Double,
    val averageMbPerSec: Double,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val etaSeconds: Long
)

/**
 * Tracks multi-gigabyte USB transfer progress and emits [UsbTransferTelemetry] every 1,000 ms
 * using monotonic [SystemClock.elapsedRealtime] timestamps.
 */
class UsbOneSecondSpeedMonitor(
    private val sessionId: String,
    private val fileName: String,
    private val linkMode: String,
    private val totalBytes: Long,
    private val timeProviderMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val transferredBytes = AtomicLong(0L)
    private val startTimeMs = AtomicLong(0L)
    private val lastTickTimeMs = AtomicLong(0L)
    private val lastTickBytes = AtomicLong(0L)

    private val _telemetry = MutableSharedFlow<UsbTransferTelemetry>(extraBufferCapacity = 16)
    val telemetry: SharedFlow<UsbTransferTelemetry> = _telemetry.asSharedFlow()

    @Volatile
    private var tickerJob: Job? = null

    fun start(
        scope: CoroutineScope,
        initialBytes: Long = 0L,
        onTelemetry: ((UsbTransferTelemetry) -> Unit)? = null
    ): Job {
        stop()
        val now = timeProviderMs()
        transferredBytes.set(initialBytes.coerceAtLeast(0L))
        startTimeMs.set(now)
        lastTickTimeMs.set(now)
        lastTickBytes.set(initialBytes.coerceAtLeast(0L))

        val job = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(TICK_INTERVAL_MS)
                val snapshot = sampleNow()
                _telemetry.tryEmit(snapshot)
                onTelemetry?.invoke(snapshot)
            }
        }
        tickerJob = job
        return job
    }

    fun recordBytes(deltaBytes: Long) {
        if (deltaBytes > 0L) {
            transferredBytes.addAndGet(deltaBytes)
        }
    }

    fun setTransferredBytes(absoluteBytes: Long) {
        transferredBytes.set(absoluteBytes.coerceAtLeast(0L))
    }

    /**
     * Computes a [UsbTransferTelemetry] snapshot at the current monotonic timestamp.
     */
    fun sampleNow(): UsbTransferTelemetry {
        val now = timeProviderMs()
        val currentBytes = transferredBytes.get()
        val start = startTimeMs.get().let { if (it <= 0L) now else it }
        val prevTick = lastTickTimeMs.getAndSet(now).let { if (it <= 0L) start else it }
        val prevBytes = lastTickBytes.getAndSet(currentBytes)

        val tickElapsedMs = max(1L, now - prevTick)
        val totalElapsedMs = max(1L, now - start)
        val deltaBytes = max(0L, currentBytes - prevBytes)

        val instantBytesPerSec = (deltaBytes * 1000.0) / tickElapsedMs.toDouble()
        val avgBytesPerSec = (currentBytes * 1000.0) / totalElapsedMs.toDouble()

        val instantMbPerSec = instantBytesPerSec / BYTES_PER_MB
        val averageMbPerSec = avgBytesPerSec / BYTES_PER_MB

        val remainingBytes = max(0L, totalBytes - currentBytes)
        val etaSeconds = when {
            remainingBytes == 0L -> 0L
            avgBytesPerSec > 0.0 -> (remainingBytes / avgBytesPerSec).roundToLong()
            else -> -1L
        }

        return UsbTransferTelemetry(
            sessionId = sessionId,
            fileName = fileName,
            linkMode = linkMode,
            instantMbPerSec = instantMbPerSec,
            averageMbPerSec = averageMbPerSec,
            bytesTransferred = currentBytes,
            totalBytes = totalBytes,
            etaSeconds = etaSeconds
        )
    }

    fun stop(emitFinal: Boolean = true, onTelemetry: ((UsbTransferTelemetry) -> Unit)? = null) {
        tickerJob?.cancel()
        tickerJob = null
        if (emitFinal) {
            val finalSnapshot = sampleNow()
            _telemetry.tryEmit(finalSnapshot)
            onTelemetry?.invoke(finalSnapshot)
        }
    }

    companion object {
        const val TICK_INTERVAL_MS: Long = 1_000L
        private const val BYTES_PER_MB: Double = 1_000_000.0
    }
}
