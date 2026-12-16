package com.omni.bridge.audio

import android.os.Build
import com.omni.bridge.AudioEngineState
import com.omni.bridge.AudioShareMode
import com.omni.bridge.AudioTransportMode
import com.omni.bridge.StudioStreamType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cross-version (Android 8 / API 26 through Android 16 / API 36) Bluetooth Speaker Mode bridge.
 *
 * On Android 8/9 (`Build.VERSION.SDK_INT < Q`), `AudioPlaybackCaptureConfiguration` is unavailable,
 * so Bluetooth Speaker Mode is selected by default under Audio Share. It is also available on all
 * newer Android versions as a low-power alternative to Wi-Fi system audio capture.
 *
 * When active, decoded PCM16 frames from [SpatialAudioProcessor] (Media3 ExoPlayer local audio/video)
 * are resampled in-place to 16 kHz mono 20 ms packets (640 bytes) and streamed over the active
 * Bluetooth RFCOMM audio channel (encrypted via [com.omni.bridge.security.PasswordStreamCrypto]
 * when password lock is enabled) so the companion phone acts as a low-latency wireless speaker.
 */
class BluetoothSpeakerAudioBridge(
    private val scope: CoroutineScope,
    private val transport: UdpAndBtAudioTransport,
    private val stateReader: () -> AudioEngineState,
    private val stateUpdater: (AudioEngineState.() -> AudioEngineState) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val active = AtomicBoolean(false)
    private val frameSequence = AtomicInteger(0)
    private val lock = Any()
    private val audioCodec = OpusOrAdpcmAudioCodec(
        sampleRateHz = TARGET_SAMPLE_RATE_HZ,
        channelCount = 1,
        opusBitrateBps = 32_000
    )

    // Reusable 20 ms 16 kHz mono PCM16 accumulator (320 samples = 640 bytes)
    private val monoFrameBuffer = ByteArray(FRAME_BYTES_16K_MONO_20MS)
    private var monoFrameOffset = 0
    private var samplePhaseAccumulator = 0.0

    fun isActive(): Boolean = active.get()
    fun activeCodecLabel(): String = audioCodec.encoderCodec.label

    fun start(mediaTitle: String? = null) {
        synchronized(lock) {
            monoFrameOffset = 0
            samplePhaseAccumulator = 0.0
        }
        val selectedCodec = audioCodec.startEncoder()
        frameSequence.set(0)
        active.set(true)
        stateUpdater {
            copy(
                audioShareMode = AudioShareMode.BLUETOOTH_SPEAKER,
                isBluetoothSpeakerModeActive = true,
                isCapturing = true,
                activeStreamType = StudioStreamType.LOCAL_AUDIO,
                activeTransportMode = AudioTransportMode.BLUETOOTH_RFCOMM_MONO16,
                statusMessage = buildString {
                    append("BT Speaker (${selectedCodec.label})")
                    if (!mediaTitle.isNullOrBlank()) append(" • ").append(mediaTitle)
                }
            )
        }
    }

    fun stop() {
        val wasActive = active.getAndSet(false)
        synchronized(lock) {
            monoFrameOffset = 0
            samplePhaseAccumulator = 0.0
        }
        audioCodec.releaseEncoder()
        if (wasActive) {
            stateUpdater {
                copy(
                    isBluetoothSpeakerModeActive = false,
                    isCapturing = if (activeStreamType == StudioStreamType.LOCAL_AUDIO) false else isCapturing,
                    activeTransportMode = if (isPlayingLocalMedia || isReceiving) activeTransportMode else AudioTransportMode.IDLE,
                    statusMessage = "Bluetooth Speaker Mode stopped"
                )
            }
        }
    }

    /**
     * Allows Android 10+ System Audio capture (48 kHz stereo PCM) to also route over
     * compressed Bluetooth Speaker Mode whenever the user selects Bluetooth Speaker output.
     */
    fun feedSystemAudioPcm(pcm48kStereo: ByteArray) {
        if (!active.get() || pcm48kStereo.isEmpty()) return
        onDecodedPcmTap(
            pcm16Bytes = pcm48kStereo,
            length = pcm48kStereo.size,
            sampleRateHz = 48_000,
            channelCount = 2
        )
    }

    /**
     * Receives decoded PCM16 audio directly from [SpatialAudioProcessor] on the Media3 audio thread,
     * downsamples cleanly to 16 kHz mono, and emits 20 ms frames to [UdpAndBtAudioTransport].
     */
    fun onDecodedPcmTap(
        pcm16Bytes: ByteArray,
        length: Int,
        sampleRateHz: Int,
        channelCount: Int
    ) {
        if (!active.get() || length < 2 || sampleRateHz <= 0) return
        val channels = channelCount.coerceIn(1, 2)
        val bytesPerFrame = channels * 2
        val totalInputFrames = length / bytesPerFrame
        if (totalInputFrames <= 0) return

        val step = sampleRateHz.toDouble() / TARGET_SAMPLE_RATE_HZ.toDouble()
        val readyFrames = ArrayList<ByteArray>(2)

        synchronized(lock) {
            var pos = samplePhaseAccumulator
            while (pos < totalInputFrames) {
                val frameIdx = pos.toInt().coerceIn(0, totalInputFrames - 1)
                val byteIdx = frameIdx * bytesPerFrame
                val sampleInt = if (channels == 2 && byteIdx + 3 < length) {
                    val left = ((pcm16Bytes[byteIdx + 1].toInt() shl 8) or (pcm16Bytes[byteIdx].toInt() and 0xFF)).toShort().toInt()
                    val right = ((pcm16Bytes[byteIdx + 3].toInt() shl 8) or (pcm16Bytes[byteIdx + 2].toInt() and 0xFF)).toShort().toInt()
                    (left + right) / 2
                } else {
                    ((pcm16Bytes[byteIdx + 1].toInt() shl 8) or (pcm16Bytes[byteIdx].toInt() and 0xFF)).toShort().toInt()
                }
                monoFrameBuffer[monoFrameOffset] = (sampleInt and 0xFF).toByte()
                monoFrameBuffer[monoFrameOffset + 1] = ((sampleInt shr 8) and 0xFF).toByte()
                monoFrameOffset += 2
                if (monoFrameOffset >= FRAME_BYTES_16K_MONO_20MS) {
                    readyFrames.add(monoFrameBuffer.copyOf())
                    monoFrameOffset = 0
                }
                pos += step
            }
            samplePhaseAccumulator = pos - totalInputFrames
        }

        if (readyFrames.isEmpty()) return
        val basePlayAtMs = transport.getSyncedTimeMs() + stateReader().masterSpeakerDelayMs.coerceAtLeast(35L)
        scope.launch(ioDispatcher) {
            for (i in readyFrames.indices) {
                if (!active.get()) break
                val seq = frameSequence.getAndIncrement()
                val compressedPayload = audioCodec.encodeFrame(readyFrames[i])
                transport.sendBluetoothSpeakerMono16kFrame(
                    basePlayAtSyncedMs = basePlayAtMs + (i * FRAME_DURATION_MS),
                    sequence = seq,
                    mono16kPcmBytes = compressedPayload
                )
            }
        }
    }

    companion object {
        const val TARGET_SAMPLE_RATE_HZ = 16_000
        const val FRAME_DURATION_MS = 20L
        const val FRAME_BYTES_16K_MONO_20MS = 640

        /**
         * Defaults to [AudioShareMode.BLUETOOTH_SPEAKER] on Android 8/9 (API 26–28) where
         * `AudioPlaybackCapture` is unavailable, and [AudioShareMode.SYSTEM_AUDIO] on Android 10+
         * while still keeping Bluetooth Speaker Mode selectable on every Android version.
         */
        fun defaultAudioShareMode(sdkInt: Int = Build.VERSION.SDK_INT): AudioShareMode =
            if (sdkInt < Build.VERSION_CODES.Q) {
                AudioShareMode.BLUETOOTH_SPEAKER
            } else {
                AudioShareMode.SYSTEM_AUDIO
            }
    }
}
