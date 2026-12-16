package com.omni.bridge.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.content.ContextCompat
import com.omni.bridge.AudioEngineState
import com.omni.bridge.AudioTransportMode
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.SenderAudioRingBuffer
import com.omni.bridge.StudioStreamType
import com.omni.bridge.TimestampedAudioFrame
import com.omni.bridge.security.BankingAppPauseGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.pow

/**
 * Handles `SYSTEM_AUDIO` (`MediaProjection` + `AudioPlaybackCaptureConfiguration` on Android 10+) and
 * `LIVE_MIC` (`AudioRecord` on Android 8+) capture, Host local delay ring-buffer playout,
 * software Mic Gain Boost (+0 to +12 dB) with Silence Noise Gate, and automatic
 * `CHANNEL_IN_STEREO` -> `CHANNEL_IN_MONO` fallback with mono-to-stereo sample duplication.
 */
internal class LiveMicAndSystemCaptureEngine(
    private val context: Context,
    private val localDeviceId: String,
    private val scope: CoroutineScope,
    private val groupCoordinator: StudioGroupCoordinator,
    private val transport: UdpAndBtAudioTransport,
    private val stateReader: () -> AudioEngineState,
    private val stateUpdater: (AudioEngineState.() -> AudioEngineState) -> Unit,
    private val audioFocusCoordinator: BridgeAudioFocusCoordinator = BridgeAudioFocusCoordinator.getShared(context)
) {
    private val frameSequence = AtomicInteger(0)
    private val senderRingBuffer = SenderAudioRingBuffer(capacityFrames = 80)
    private val senderFrameSignal = Channel<Unit>(Channel.CONFLATED)

    /**
     * Dedicated DSP runtime state for the Host local delayed monitor track so it never races
     * with [UdpAndBtAudioTransport.mixerRuntimeState] used by the Receiver playout loop.
     */
    private val localMonitorMixerState = SpatialMixer.MixerRuntimeState()

    private var captureRecord: AudioRecord? = null
    private var senderLocalTrack: AudioTrack? = null
    private var acousticEchoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var captureJob: Job? = null
    private var senderLocalPlayoutJob: Job? = null

    @Volatile
    private var localMonitorPreference: Boolean = true

    @Volatile
    private var isPaModeActive: Boolean = false

    @Volatile
    private var pausedByAudioFocus: Boolean = false

    @Volatile
    private var isDuckedByAudioFocus: Boolean = false

    @Volatile
    private var activeFocusClient: BridgeAudioFocusCoordinator.FocusClient? = null

    private var howlConsecutiveHotFrames: Int = 0
    private var howlGain: Float = 1.0f

    private val focusCallbacks = object : BridgeAudioFocusCoordinator.FocusCallbacks {
        override fun onPauseForFocusLoss(isPermanent: Boolean) {
            pausedByAudioFocus = true
            runCatching {
                captureRecord?.let { rec ->
                    if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        rec.stop()
                    }
                }
            }
            senderRingBuffer.clear()
            runCatching { senderLocalTrack?.setVolume(0f) }
            if (isPermanent) {
                scope.launch(Dispatchers.Main.immediate) {
                    stopSystemAudioCapture()
                }
            }
        }

        override fun onResumeFromFocusGain() {
            pausedByAudioFocus = false
            runCatching {
                captureRecord?.let { rec ->
                    if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        rec.startRecording()
                    }
                }
            }
            updateLocalTrackVolume()
        }

        override fun onDuckChanged(isDucked: Boolean) {
            isDuckedByAudioFocus = isDucked
            updateLocalTrackVolume()
        }
    }

    private fun updateLocalTrackVolume() {
        val track = senderLocalTrack ?: return
        val allowMonitor = localMonitorPreference &&
            !groupCoordinator.isLocalMuted() &&
            (isPaModeActive || stateReader().localSpeakerMonitorEnabled) &&
            !pausedByAudioFocus
        val vol = when {
            !allowMonitor -> 0f
            isDuckedByAudioFocus -> 0.25f
            else -> 1f
        }
        runCatching { track.setVolume(vol) }
    }

    fun setLocalMonitorMuted(muted: Boolean) {
        val track = senderLocalTrack ?: return
        val allowMonitor = localMonitorPreference && !muted && (isPaModeActive || stateReader().localSpeakerMonitorEnabled) && !pausedByAudioFocus
        val vol = when {
            !allowMonitor -> 0f
            isDuckedByAudioFocus -> 0.25f
            else -> 1f
        }
        runCatching { track.setVolume(vol) }
    }

    fun onBankingGuardPauseChanged(paused: Boolean) {
        val record = captureRecord ?: return
        if (paused) {
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }
            senderRingBuffer.clear()
        } else {
            runCatching {
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    record.startRecording()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startSystemAudioCapture(mediaProjection: MediaProjection, engineEnabled: Boolean): Boolean {
        if (!engineEnabled) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            stateUpdater { copy(statusMessage = "Cast Audio requires Android 10+ (use Sync Play or Live Mic on Android 8/9)") }
            return false
        }
        stopLiveMicCapture()
        stopSystemAudioCapture()

        return runCatching {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(MultiSpeakerAudioEngine.PCM_FRAME_BYTES_48K_STEREO * 4)

            val record = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                stateUpdater { copy(statusMessage = "Failed to initialize AudioPlaybackCapture") }
                return false
            }

            localMonitorPreference = stateReader().localSpeakerMonitorEnabled
            isPaModeActive = false
            pausedByAudioFocus = false
            isDuckedByAudioFocus = false
            activeFocusClient = BridgeAudioFocusCoordinator.FocusClient.SYSTEM_AUDIO
            audioFocusCoordinator.requestFocus(BridgeAudioFocusCoordinator.FocusClient.SYSTEM_AUDIO, focusCallbacks)
            localMonitorMixerState.reset()
            val localTrack = transport.createLowLatencyAudioTrack(
                sampleRateHz = MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ,
                channelOutMask = AudioFormat.CHANNEL_OUT_STEREO,
                frameBytes = MultiSpeakerAudioEngine.PCM_FRAME_BYTES_48K_STEREO
            )
            localTrack.setVolume(if (localMonitorPreference && !groupCoordinator.isLocalMuted()) 1f else 0f)
            localTrack.play()
            record.startRecording()

            captureRecord = record
            senderLocalTrack = localTrack
            senderRingBuffer.clear()
            transport.openTxSocket()

            startSenderCaptureAndBroadcastLoop(record, isMonoInput = false, isMicCapture = false, isPaMode = false)
            startSenderDelayedLocalPlayoutLoop(localTrack)

            stateUpdater {
                copy(
                    isCapturing = true,
                    isLiveMicCapturing = false,
                    activeStreamType = StudioStreamType.SYSTEM_AUDIO,
                    activeTransportMode = transport.resolveActiveTransportMode(),
                    statusMessage = "Capturing 48kHz Stereo system audio & broadcasting 10ms frames"
                )
            }
            true
        }.getOrElse { e ->
            val msg = if (e is SecurityException && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                "Screen capture token expired (Android 14+ single-use). Tap Cast Audio to grant fresh consent."
            } else {
                "Audio capture error: ${e.message}"
            }
            stateUpdater { copy(statusMessage = msg) }
            false
        }
    }

    /**
     * Starts Mic-to-Bluetooth Loudspeaker PA mode with hardware [AcousticEchoCanceler],
     * [NoiseSuppressor], anti-howl feedback suppression gate, and shared audio focus coordination.
     */
    fun startMicToBtPaMode(engineEnabled: Boolean): Boolean {
        return startLiveMicCapture(
            enableLocalMonitor = true,
            engineEnabled = engineEnabled,
            enablePaMode = true
        )
    }

    fun stopMicToBtPaMode() {
        stopLiveMicCapture()
    }

    fun isMicToBtPaModeActive(): Boolean = isPaModeActive

    /**
     * Starts Live Microphone broadcast with automatic single-mic fallback:
     * tries `CHANNEL_IN_STEREO` (48kHz) first, and if unsupported or fails initialization,
     * falls back cleanly to `CHANNEL_IN_MONO` (48kHz) and duplicates mono samples into stereo frames.
     *
     * When [enablePaMode] is `true`, enables Mic-to-BT Loudspeaker PA mode with
     * [AcousticEchoCanceler], [NoiseSuppressor], and an anti-howl feedback gate.
     */
    @SuppressLint("MissingPermission")
    fun startLiveMicCapture(
        enableLocalMonitor: Boolean,
        engineEnabled: Boolean,
        enablePaMode: Boolean = false
    ): Boolean {
        if (!engineEnabled) return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            stateUpdater { copy(statusMessage = "Grant Microphone permission to start Live Mic broadcast") }
            return false
        }
        stopSystemAudioCapture()
        stopLiveMicCapture()

        return runCatching {
            val micHandle = openLiveMicAudioRecordWithFallback(preferVoiceCommunication = enablePaMode)
            if (micHandle == null) {
                stateUpdater { copy(statusMessage = "Failed to initialize Microphone AudioRecord (Stereo & Mono)") }
                return false
            }

            if (enablePaMode) {
                attachPaAudioEffects(micHandle.record.audioSessionId)
            }

            isPaModeActive = enablePaMode
            howlConsecutiveHotFrames = 0
            howlGain = 1.0f
            pausedByAudioFocus = false
            isDuckedByAudioFocus = false
            val focusClient = if (enablePaMode) {
                BridgeAudioFocusCoordinator.FocusClient.MIC_PA
            } else {
                BridgeAudioFocusCoordinator.FocusClient.MIC_PA
            }
            activeFocusClient = focusClient
            audioFocusCoordinator.requestFocus(focusClient, focusCallbacks)

            localMonitorPreference = if (enablePaMode) true else (enableLocalMonitor && stateReader().localSpeakerMonitorEnabled)
            localMonitorMixerState.reset()
            val localTrack = transport.createLowLatencyAudioTrack(
                sampleRateHz = MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ,
                channelOutMask = AudioFormat.CHANNEL_OUT_STEREO,
                frameBytes = MultiSpeakerAudioEngine.PCM_FRAME_BYTES_48K_STEREO
            )
            localTrack.setVolume(if (localMonitorPreference && !groupCoordinator.isLocalMuted()) 1f else 0f)
            localTrack.play()
            micHandle.record.startRecording()

            captureRecord = micHandle.record
            senderLocalTrack = localTrack
            senderRingBuffer.clear()
            transport.openTxSocket()

            startSenderCaptureAndBroadcastLoop(
                record = micHandle.record,
                isMonoInput = micHandle.isMonoFallback,
                isMicCapture = true,
                isPaMode = enablePaMode
            )
            startSenderDelayedLocalPlayoutLoop(localTrack)

            val micModeLabel = if (micHandle.isMonoFallback) "48kHz Mono->Stereo" else "48kHz Stereo"
            val status = if (enablePaMode) {
                "Mic-to-BT Loudspeaker PA active ($micModeLabel + AEC/NS)"
            } else {
                "Broadcasting Live Microphone ($micModeLabel PCM) to Studio Group"
            }
            stateUpdater {
                copy(
                    isCapturing = true,
                    isLiveMicCapturing = true,
                    activeStreamType = StudioStreamType.LIVE_MIC,
                    activeTransportMode = transport.resolveActiveTransportMode(),
                    statusMessage = status
                )
            }
            true
        }.getOrElse { e ->
            releasePaAudioEffects()
            isPaModeActive = false
            stateUpdater { copy(statusMessage = "Live Mic error: ${e.message}") }
            false
        }
    }

    fun stopLiveMicCapture() {
        if (!stateReader().isLiveMicCapturing) return
        stopSystemAudioCapture()
        stateUpdater {
            copy(
                isCapturing = false,
                isLiveMicCapturing = false,
                statusMessage = "Live Microphone broadcast stopped"
            )
        }
    }

    fun stopSystemAudioCapture() {
        captureJob?.cancel()
        senderLocalPlayoutJob?.cancel()
        captureJob = null
        senderLocalPlayoutJob = null

        releasePaAudioEffects()
        isPaModeActive = false
        pausedByAudioFocus = false
        isDuckedByAudioFocus = false
        activeFocusClient?.let { client ->
            audioFocusCoordinator.abandonFocus(client)
        }
        activeFocusClient = null

        runCatching { captureRecord?.stop() }
        runCatching { captureRecord?.release() }
        captureRecord = null

        runCatching { senderLocalTrack?.stop() }
        runCatching { senderLocalTrack?.release() }
        senderLocalTrack = null

        transport.closeTxSocket()
        senderRingBuffer.clear()

        stateUpdater {
            copy(
                isCapturing = false,
                isLiveMicCapturing = false,
                activeTransportMode = if (isReceiving) activeTransportMode else AudioTransportMode.IDLE,
                statusMessage = "Audio capture stopped"
            )
        }
    }

    private fun attachPaAudioEffects(audioSessionId: Int) {
        releasePaAudioEffects()
        if (AcousticEchoCanceler.isAvailable()) {
            acousticEchoCanceler = runCatching {
                AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = runCatching {
                NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        }
    }

    private fun releasePaAudioEffects() {
        runCatching { acousticEchoCanceler?.release() }
        acousticEchoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
    }

    private data class MicRecordHandle(
        val record: AudioRecord,
        val isMonoFallback: Boolean
    )

    @SuppressLint("MissingPermission")
    private fun openLiveMicAudioRecordWithFallback(preferVoiceCommunication: Boolean = false): MicRecordHandle? {
        val sources = if (preferVoiceCommunication) {
            listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)
        } else {
            listOf(MediaRecorder.AudioSource.MIC)
        }
        for (source in sources) {
            tryOpenMicRecord(
                audioSource = source,
                channelMask = AudioFormat.CHANNEL_IN_STEREO,
                minFrameBytes = MultiSpeakerAudioEngine.PCM_FRAME_BYTES_48K_STEREO * 4
            )?.let { return MicRecordHandle(it, isMonoFallback = false) }

            tryOpenMicRecord(
                audioSource = source,
                channelMask = AudioFormat.CHANNEL_IN_MONO,
                minFrameBytes = PCM_FRAME_BYTES_48K_MONO * 4
            )?.let { return MicRecordHandle(it, isMonoFallback = true) }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun tryOpenMicRecord(audioSource: Int, channelMask: Int, minFrameBytes: Int): AudioRecord? {
        return runCatching {
            val rawMinBuf = AudioRecord.getMinBufferSize(
                MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (rawMinBuf <= 0) return null
            val bufferSize = rawMinBuf.coerceAtLeast(minFrameBytes)
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ)
                .setChannelMask(channelMask)
                .build()
            val record = AudioRecord.Builder()
                .setAudioSource(audioSource)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .build()
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                record
            } else {
                record.release()
                null
            }
        }.getOrNull()
    }

    private fun startSenderCaptureAndBroadcastLoop(
        record: AudioRecord,
        isMonoInput: Boolean,
        isMicCapture: Boolean,
        isPaMode: Boolean = false
    ) {
        captureJob?.cancel()
        val readBufSize = if (isMonoInput) {
            PCM_FRAME_BYTES_48K_MONO
        } else {
            MultiSpeakerAudioEngine.PCM_FRAME_BYTES_48K_STEREO
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val readBuf = ByteArray(readBufSize)
            var consecutiveSilentFrames = 0
            var warnedRestrictedCapture = false
            while (isActive) {
                val isSensitiveStream = stateReader().activeStreamType == StudioStreamType.SYSTEM_AUDIO ||
                    stateReader().activeStreamType == StudioStreamType.LIVE_MIC
                if ((BankingAppPauseGuard.isPaused.value && isSensitiveStream) || pausedByAudioFocus) {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        runCatching { record.stop() }
                    }
                    delay(60L)
                    continue
                } else if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { record.startRecording() }
                }

                var offset = 0
                while (offset < readBuf.size && isActive) {
                    val read = record.read(readBuf, offset, readBuf.size - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset < readBuf.size || !isActive) continue

                val rawStereo = if (isMonoInput) {
                    duplicateMonoToStereo48k(readBuf)
                } else {
                    readBuf
                }

                // Detect sustained zero-amplitude silence (>2.5s) on Android System Audio Capture
                if (!isMicCapture) {
                    var nonZeroFound = false
                    var idx = 0
                    while (idx + 1 < rawStereo.size) {
                        if (rawStereo[idx].toInt() != 0 || rawStereo[idx + 1].toInt() != 0) {
                            nonZeroFound = true
                            break
                        }
                        idx += 16
                    }
                    if (!nonZeroFound) {
                        consecutiveSilentFrames++
                        if (consecutiveSilentFrames == 250 && !warnedRestrictedCapture) {
                            warnedRestrictedCapture = true
                            stateUpdater {
                                copy(statusMessage = "App restricts system audio capture — try Sync Play or local media")
                            }
                        }
                    } else {
                        consecutiveSilentFrames = 0
                        if (warnedRestrictedCapture) {
                            warnedRestrictedCapture = false
                            stateUpdater {
                                copy(statusMessage = "Streaming System Audio (48kHz Stereo)")
                            }
                        }
                    }
                }

                val gainedStereo = if (isMicCapture) {
                    applyMicGainAndNoiseGate(rawStereo, stateReader().micGainBoostDb)
                } else {
                    rawStereo
                }
                val pcmStereo = if (isPaMode) {
                    applyAntiHowlGate(gainedStereo)
                } else {
                    gainedStereo
                }

                val seq = frameSequence.incrementAndGet()
                val masterDelay = stateReader().masterSpeakerDelayMs
                val localOffset = transport.getPerDeviceOffsetMs(localDeviceId)
                val basePlayAt = transport.getSyncedTimeMs() + masterDelay

                val localFrame = TimestampedAudioFrame(
                    playAtSyncedTimestampMs = basePlayAt + localOffset,
                    sequence = seq,
                    pcmBytes = pcmStereo.copyOf(),
                    sampleRateHz = MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ,
                    channelCount = 2
                )
                senderRingBuffer.offer(localFrame)
                senderFrameSignal.trySend(Unit)

                transport.broadcastCapturedAudioFrame(
                    basePlayAtSyncedMs = basePlayAt,
                    sequence = seq,
                    pcm48kStereoBytes = pcmStereo
                )
            }
        }
    }

    private fun applyMicGainAndNoiseGate(pcmBytes: ByteArray, gainDb: Float): ByteArray {
        if (gainDb <= 0.1f) return pcmBytes
        val linearGain = 10.0.pow(gainDb.toDouble() / 20.0).toFloat()
        val out = ByteArray(pcmBytes.size)
        val inBuf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val count = pcmBytes.size / 2
        val gateThreshold = 140
        for (i in 0 until count) {
            val s = inBuf.short.toInt()
            val gated = if (abs(s) < gateThreshold) (s / 2) else s
            val boosted = (gated * linearGain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            outBuf.putShort(boosted)
        }
        return out
    }

    /**
     * Anti-howl acoustic feedback gate for Mic-to-BT Loudspeaker PA mode.
     * Detects sustained high-energy oscillation (>= 3 consecutive hot 10ms frames)
     * and smoothly attenuates output gain to prevent feedback howling, recovering
     * gradually once input energy subsides.
     */
    private fun applyAntiHowlGate(pcmBytes: ByteArray): ByteArray {
        val sampleCount = pcmBytes.size / 2
        if (sampleCount <= 0) return pcmBytes

        val inBuf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        var peak = 0
        var sumSq = 0.0
        for (i in 0 until sampleCount) {
            val s = inBuf.short.toInt()
            val a = abs(s)
            if (a > peak) peak = a
            sumSq += s.toDouble() * s.toDouble()
        }
        val rms = kotlin.math.sqrt(sumSq / sampleCount).toFloat()

        if (peak >= PA_HOWL_PEAK_THRESHOLD || rms >= PA_HOWL_RMS_THRESHOLD) {
            howlConsecutiveHotFrames++
            if (howlConsecutiveHotFrames >= 3) {
                howlGain = (howlGain * 0.55f).coerceAtLeast(0.18f)
            }
        } else {
            howlConsecutiveHotFrames = 0
            if (rms < PA_HOWL_RECOVERY_RMS && howlGain < 1.0f) {
                howlGain = (howlGain + 0.03f).coerceAtMost(1.0f)
            }
        }

        if (howlGain >= 0.995f && rms >= PA_NOISE_FLOOR_RMS) {
            return pcmBytes
        }

        val out = ByteArray(pcmBytes.size)
        inBuf.rewind()
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val floorGate = rms < PA_NOISE_FLOOR_RMS
        for (i in 0 until sampleCount) {
            val s = inBuf.short.toInt()
            val gated = if (floorGate && abs(s) < 180) (s / 3) else s
            val scaled = (gated * howlGain).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            outBuf.putShort(scaled)
        }
        return out
    }

    private fun startSenderDelayedLocalPlayoutLoop(track: AudioTrack) {
        senderLocalPlayoutJob?.cancel()
        senderLocalPlayoutJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val nowSynced = transport.getSyncedTimeMs()
                val dueFrame = senderRingBuffer.pollDueFrame(nowSynced)
                if (dueFrame != null) {
                    val localCfg = groupCoordinator.getLocalSpeakerConfig()
                    val allowLocalMonitor = localMonitorPreference &&
                        (isPaModeActive || stateReader().localSpeakerMonitorEnabled) &&
                        !localCfg.isMuted &&
                        !groupCoordinator.isLocalMuted() &&
                        !pausedByAudioFocus
                    if (allowLocalMonitor) {
                        localMonitorMixerState.spatialStageMultiplier = transport.mixerRuntimeState.spatialStageMultiplier
                        localMonitorMixerState.eqPreset = stateReader().audioEqPreset
                        val frameLen = dueFrame.pcmBytes.size
                        val mixed = SpatialMixer.processPcm16FrameInto(
                            pcmBytes = dueFrame.pcmBytes,
                            length = frameLen,
                            channelCount = dueFrame.channelCount,
                            config = localCfg,
                            runtimeState = localMonitorMixerState
                        )
                        track.write(mixed, 0, frameLen)
                    }
                } else {
                    if (senderRingBuffer.size() == 0) {
                        senderFrameSignal.receive()
                    } else {
                        withTimeoutOrNull(10L) { senderFrameSignal.receive() }
                    }
                }
            }
        }
    }

    companion object {
        const val PCM_FRAME_BYTES_48K_MONO = 960
        private const val PA_HOWL_PEAK_THRESHOLD = 29_500
        private const val PA_HOWL_RMS_THRESHOLD = 12_000f
        private const val PA_HOWL_RECOVERY_RMS = 7_500f
        private const val PA_NOISE_FLOOR_RMS = 220f

        fun duplicateMonoToStereo48k(monoPcm: ByteArray): ByteArray {
            val sampleCount = monoPcm.size / 2
            if (sampleCount <= 0) return ByteArray(0)
            val stereo = ByteArray(sampleCount * 4)
            var outIdx = 0
            var inIdx = 0
            while (inIdx + 1 < monoPcm.size) {
                val lo = monoPcm[inIdx]
                val hi = monoPcm[inIdx + 1]
                stereo[outIdx++] = lo
                stereo[outIdx++] = hi
                stereo[outIdx++] = lo
                stereo[outIdx++] = hi
                inIdx += 2
            }
            return stereo
        }
    }
}
