package com.omni.bridge.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.omni.bridge.AudioEqPreset
import com.omni.bridge.SpeakerConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Media3 [AudioProcessor] that applies Bridge's [SpatialMixer] (per-device volume,
 * L / C / R / Surround matrixing, 12ms Haas psychoacoustic surround delay, BeatSync 2D Virtual
 * Room Stage attenuation, 8D Orbit panning, and EQ preset) directly to local and HTTP-streamed
 * music and video playback in [androidx.media3.exoplayer.ExoPlayer].
 */
@OptIn(UnstableApi::class)
class SpatialAudioProcessor(
    private val configProvider: () -> SpeakerConfig,
    private val stageMultiplierProvider: () -> Float,
    private val eqPresetProvider: () -> AudioEqPreset,
    private val customEqBandsProvider: () -> List<Float> = { emptyList() },
    private val onPcmTap: ((pcm16Bytes: ByteArray, length: Int, sampleRateHz: Int, channelCount: Int) -> Unit)? = null
) : AudioProcessor {

    private var inputAudioFormat: AudioFormat = AudioFormat.NOT_SET
    private var outputAudioFormat: AudioFormat = AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var buffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded: Boolean = false
    private val runtimeState = SpatialMixer.MixerRuntimeState()
    private var scratchInBytes = ByteArray(4096)

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        this.inputAudioFormat = inputAudioFormat
        this.outputAudioFormat = inputAudioFormat
        return outputAudioFormat
    }

    override fun isActive(): Boolean {
        return inputAudioFormat != AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        if (scratchInBytes.size < remaining) {
            scratchInBytes = ByteArray(remaining)
        }
        inputBuffer.get(scratchInBytes, 0, remaining)

        runtimeState.spatialStageMultiplier = stageMultiplierProvider()
        runtimeState.eqPreset = eqPresetProvider()
        val customBands = customEqBandsProvider()
        for (i in 0 until 5) {
            runtimeState.customEqBandsDb[i] = customBands.getOrNull(i) ?: 0f
        }
        val processed = SpatialMixer.processPcm16FrameInto(
            pcmBytes = scratchInBytes,
            length = remaining,
            channelCount = inputAudioFormat.channelCount.coerceIn(1, 2),
            config = configProvider(),
            runtimeState = runtimeState
        )
        onPcmTap?.invoke(
            processed,
            remaining,
            inputAudioFormat.sampleRate,
            inputAudioFormat.channelCount.coerceIn(1, 2)
        )

        if (buffer.capacity() < remaining) {
            buffer = ByteBuffer.allocateDirect(remaining).order(ByteOrder.nativeOrder())
        } else {
            buffer.clear()
        }
        buffer.put(processed, 0, remaining)
        buffer.flip()
        outputBuffer = buffer
    }

    override fun queueEndOfStream() {
        inputEnded = true
    }

    override fun getOutput(): ByteBuffer {
        val out = outputBuffer
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        return out
    }

    override fun isEnded(): Boolean {
        return inputEnded && outputBuffer === AudioProcessor.EMPTY_BUFFER
    }

    override fun flush() {
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        inputEnded = false
    }

    override fun reset() {
        flush()
        buffer = AudioProcessor.EMPTY_BUFFER
        inputAudioFormat = AudioFormat.NOT_SET
        outputAudioFormat = AudioFormat.NOT_SET
    }
}
