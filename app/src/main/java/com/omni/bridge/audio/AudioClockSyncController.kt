package com.omni.bridge.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.omni.bridge.AudioEngineState
import com.omni.bridge.ControlPacket
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.PeerClockSyncResult
import com.omni.bridge.TransportType
import com.omni.bridge.transport.TransportRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Controller dedicated to NTP 5-ping round-trip clock offset measurement,
 * automatic periodic 30-second clock drift re-alignment during active streams,
 * hardware output latency detection (`PROPERTY_OUTPUT_LATENCY` + Bluetooth A2DP compensation),
 * and per-device acoustic delay calibration.
 */
class AudioClockSyncController(
    private val routerProvider: () -> TransportRouter?,
    private val stateUpdater: (AudioEngineState.() -> AudioEngineState) -> Unit
) {
    val clockOffsetAtomicMs = AtomicLong(0L)
    val bestRttAtomicMs = AtomicLong(0L)
    val perDeviceOffsetsMs = ConcurrentHashMap<String, Long>()
    val peerClockOffsets = ConcurrentHashMap<String, PeerClockSyncResult>()
    private var periodicSyncJob: Job? = null

    fun getSyncedTimeMs(): Long = System.currentTimeMillis() + clockOffsetAtomicMs.get()

    fun getPerDeviceOffsetMs(deviceId: String): Long = perDeviceOffsetsMs[deviceId] ?: 0L

    fun startPeriodicClockSync(scope: CoroutineScope, intervalMs: Long = 30_000L) {
        if (periodicSyncJob?.isActive == true) return
        periodicSyncJob = scope.launch {
            while (isActive) {
                delay(intervalMs)
                val router = routerProvider()
                if (router != null && router.peers.value.isNotEmpty()) {
                    syncClocksWithPeers(pingCount = 4)
                }
            }
        }
    }

    fun stopPeriodicClockSync() {
        periodicSyncJob?.cancel()
        periodicSyncJob = null
    }

    /**
     * Queries Android's hardware audio output latency and detects if a Bluetooth A2DP speaker
     * or headset is active so the engine can automatically compensate for hardware buffer lag.
     */
    fun detectLocalHardwareOutputLatencyMs(context: Context): Long {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 45L
        val propLatency = runCatching {
            am.getProperty("android.media.property.OUTPUT_LATENCY")?.toLongOrNull()
        }.getOrNull() ?: 45L

        val isBtAudioOutput = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                }
            } else {
                @Suppress("DEPRECATION")
                am.isBluetoothA2dpOn
            }
        }.getOrDefault(false)

        return if (isBtAudioOutput) {
            (propLatency + 140L).coerceIn(120L, 260L)
        } else {
            propLatency.coerceIn(20L, 90L)
        }
    }

    fun setMasterSpeakerDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(0L, MultiSpeakerAudioEngine.MAX_MASTER_DELAY_MS)
        stateUpdater {
            copy(
                masterSpeakerDelayMs = clamped,
                statusMessage = "Master speaker delay: ${clamped}ms"
            )
        }
    }

    fun setActionDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(50L, 1_000L)
        stateUpdater { copy(actionDelayMs = clamped) }
    }

    fun setPerDeviceAcousticOffsetMs(deviceId: String, offsetMs: Long) {
        val clamped = offsetMs.coerceIn(
            -MultiSpeakerAudioEngine.MAX_PER_DEVICE_OFFSET_MS,
            MultiSpeakerAudioEngine.MAX_PER_DEVICE_OFFSET_MS
        )
        perDeviceOffsetsMs[deviceId] = clamped
        stateUpdater {
            copy(
                perDeviceOffsetsMs = this@AudioClockSyncController.perDeviceOffsetsMs.toMap(),
                statusMessage = "Offset for $deviceId: ${clamped}ms"
            )
        }
    }

    fun applyCalibrationSettings(
        actionDelayMs: Long,
        masterSpeakerDelayMs: Long,
        perDeviceOffsetMap: Map<String, Long>
    ) {
        val clampedAction = actionDelayMs.coerceIn(50L, 1_000L)
        val clampedMaster = masterSpeakerDelayMs.coerceIn(0L, MultiSpeakerAudioEngine.MAX_MASTER_DELAY_MS)
        perDeviceOffsetsMs.clear()
        perDeviceOffsetMap.forEach { (id, offset) ->
            perDeviceOffsetsMs[id] = offset.coerceIn(
                -MultiSpeakerAudioEngine.MAX_PER_DEVICE_OFFSET_MS,
                MultiSpeakerAudioEngine.MAX_PER_DEVICE_OFFSET_MS
            )
        }
        stateUpdater {
            copy(
                actionDelayMs = clampedAction,
                masterSpeakerDelayMs = clampedMaster,
                perDeviceOffsetsMs = this@AudioClockSyncController.perDeviceOffsetsMs.toMap()
            )
        }
    }

    suspend fun syncClocksWithPeers(pingCount: Int = MultiSpeakerAudioEngine.NTP_PING_COUNT): Map<String, PeerClockSyncResult> {
        val router = routerProvider() ?: return emptyMap()
        val connectedPeers = router.peers.value
        if (connectedPeers.isEmpty()) {
            stateUpdater { copy(statusMessage = "No peers connected for NTP clock sync") }
            return emptyMap()
        }

        stateUpdater { copy(isClockSyncing = true, statusMessage = "Syncing clocks ($pingCount pings per peer)...") }
        val results = LinkedHashMap<String, PeerClockSyncResult>()

        for (peer in connectedPeers) {
            val samples = mutableListOf<ControlPacket.ClockPingPong>()
            repeat(pingCount) {
                val t1 = System.currentTimeMillis()
                val preferBt = peer.activeTransport == TransportType.BLUETOOTH_RFCOMM
                router.sendPacket(
                    packet = ControlPacket.ClockPingPong(t1 = t1),
                    targetDeviceId = peer.deviceId,
                    preferLowPowerBt = preferBt
                )
                val pongPair = withTimeoutOrNull(MultiSpeakerAudioEngine.NTP_PING_TIMEOUT_MS) {
                    router.incomingPongs
                        .filter { (peerKey, pong) ->
                            (peerKey == peer.deviceId || pong.t1 == t1) && pong.t1 == t1 && pong.t4 > 0L
                        }
                        .first()
                }
                if (pongPair != null) {
                    samples.add(pongPair.second)
                }
                delay(MultiSpeakerAudioEngine.NTP_INTER_PING_DELAY_MS)
            }

            if (samples.isNotEmpty()) {
                val bestSample = samples.minByOrNull { sample ->
                    val rtt = sample.roundTripDelayMs
                    if (rtt > 0L) rtt else Long.MAX_VALUE
                } ?: samples.first()

                val syncResult = PeerClockSyncResult(
                    peerId = peer.deviceId,
                    bestRttMs = bestSample.roundTripDelayMs.coerceAtLeast(1L),
                    clockOffsetMs = bestSample.clockOffsetMs,
                    sampleCount = samples.size
                )
                peerClockOffsets[peer.deviceId] = syncResult
                results[peer.deviceId] = syncResult
            }
        }

        if (results.isNotEmpty()) {
            val primaryBest = results.values.minByOrNull { it.bestRttMs } ?: results.values.first()
            clockOffsetAtomicMs.set(primaryBest.clockOffsetMs)
            bestRttAtomicMs.set(primaryBest.bestRttMs)
            val autoMasterDelay = AdaptiveSyncTuner.computeMasterSpeakerDelayMs(
                bestRttMs = primaryBest.bestRttMs,
                isBluetooth = false
            )
            val autoActionLead = AdaptiveSyncTuner.computeActionLeadTimeMs(
                bestRttMs = primaryBest.bestRttMs,
                isBluetooth = false
            )
            stateUpdater {
                copy(
                    isClockSyncing = false,
                    syncedClockOffsetMs = primaryBest.clockOffsetMs,
                    bestRttMs = primaryBest.bestRttMs,
                    masterSpeakerDelayMs = autoMasterDelay,
                    actionDelayMs = autoActionLead,
                    peerClockResults = peerClockOffsets.toMap(),
                    statusMessage = "Auto-synced (${results.size} peer(s), RTT ${primaryBest.bestRttMs}ms)"
                )
            }
        } else {
            stateUpdater {
                copy(
                    isClockSyncing = false,
                    statusMessage = "Clock sync timed out — using last offset ${clockOffsetAtomicMs.get()}ms"
                )
            }
        }
        return results
    }

    fun applyMeasuredClockOffset(offsetMs: Long, rttMs: Long = 0L) {
        clockOffsetAtomicMs.set(offsetMs)
        bestRttAtomicMs.set(rttMs)
        stateUpdater {
            copy(
                syncedClockOffsetMs = offsetMs,
                bestRttMs = rttMs
            )
        }
    }
}
