package com.omni.bridge.audio

import com.omni.bridge.AudioEqPreset
import com.omni.bridge.SpeakerConfig
import com.omni.bridge.SpeakerPosition
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure Kotlin DSP Spatial Audio Mixer & BeatSync 2D Virtual Stage Engine.
 *
 * Implements:
 * 1. Per-device smooth gain ramping (10ms frame crossfade to eliminate volume-slider clicks).
 * 2. Channel matrixing (`STEREO`, `LEFT`, `CENTER` vocal mid-mix `(L+R)/2`, `RIGHT`, and
 *    `SURROUND` side-difference `(L-R)*0.75` with a 12ms Haas psychoacoustic surround delay).
 * 3. BeatSync (`beatsync.gg`) 2D Virtual Room Stage distance attenuation & 8D Orbit rotation.
 * 4. One-pole low/mid shelving EQ preset (`FLAT`, `BASS_BOOST`, `CINEMA_DIALOGUE`, `VOCAL_CLARITY`).
 */
object SpatialMixer {

    /** 48kHz * 0.012s = 576 samples (1,152 stereo shorts) for 12ms Haas surround delay. */
    private const val HAAS_DELAY_SAMPLES = 576

    class MixerRuntimeState {
        var currentGain: Float = 1.0f
        var spatialStageMultiplier: Float = 1.0f
        var eqPreset: AudioEqPreset = AudioEqPreset.FLAT
        val customEqBandsDb = FloatArray(5)
        val haasRingBuffer = ShortArray(HAAS_DELAY_SAMPLES)
        var haasWriteIdx: Int = 0
        var lowPassLeft: Float = 0f
        var lowPassRight: Float = 0f
        var midLowPassLeft: Float = 0f
        var midLowPassRight: Float = 0f
        var midHighPassLeft: Float = 0f
        var midHighPassRight: Float = 0f
        var highShelfLeft: Float = 0f
        var highShelfRight: Float = 0f
        var scratchOutBytes: ByteArray = ByteArray(1920)
        internal var eqOutLeft: Int = 0
        internal var eqOutRight: Int = 0

        fun ensureScratchOut(requiredBytes: Int): ByteArray {
            if (scratchOutBytes.size < requiredBytes) {
                scratchOutBytes = ByteArray(requiredBytes)
            }
            return scratchOutBytes
        }

        fun hasCustomEqAdjustment(): Boolean {
            for (b in customEqBandsDb) {
                if (kotlin.math.abs(b) >= 0.25f) return true
            }
            return false
        }

        fun reset() {
            currentGain = 1.0f
            spatialStageMultiplier = 1.0f
            eqPreset = AudioEqPreset.FLAT
            customEqBandsDb.fill(0f)
            haasRingBuffer.fill(0)
            haasWriteIdx = 0
            lowPassLeft = 0f
            lowPassRight = 0f
            midLowPassLeft = 0f
            midLowPassRight = 0f
            midHighPassLeft = 0f
            midHighPassRight = 0f
            highShelfLeft = 0f
            highShelfRight = 0f
        }
    }

    /**
     * Automatically assigns surround positions across a list of device IDs (Host + connected peers).
     */
    fun autoAssignPositions(deviceIds: List<String>): Map<String, SpeakerPosition> {
        if (deviceIds.isEmpty()) return emptyMap()
        return when (deviceIds.size) {
            1 -> mapOf(deviceIds[0] to SpeakerPosition.STEREO)
            2 -> mapOf(
                deviceIds[0] to SpeakerPosition.LEFT,
                deviceIds[1] to SpeakerPosition.RIGHT
            )
            3 -> mapOf(
                deviceIds[0] to SpeakerPosition.LEFT,
                deviceIds[1] to SpeakerPosition.CENTER,
                deviceIds[2] to SpeakerPosition.RIGHT
            )
            else -> {
                val pattern = listOf(
                    SpeakerPosition.LEFT,
                    SpeakerPosition.CENTER,
                    SpeakerPosition.RIGHT,
                    SpeakerPosition.SURROUND
                )
                deviceIds.mapIndexed { idx, id ->
                    id to pattern[idx % pattern.size]
                }.toMap()
            }
        }
    }

    /**
     * Computes the BeatSync 2D Virtual Room Stage distance gain (`0.12f..1.0f`) for a speaker
     * positioned at angle `speakerIndex / totalSpeakers` around the unit circle relative to
     * the draggable virtual listening source `(sourceX, sourceY)` in `-1f..1f`.
     */
    fun computeSpatialStageGain(
        speakerIndex: Int,
        totalSpeakers: Int,
        sourceX: Float,
        sourceY: Float
    ): Float {
        if (totalSpeakers <= 0) return 1.0f
        if (sourceX == 0f && sourceY == 0f) return 1.0f
        val angleRad = (2.0 * Math.PI * speakerIndex.toDouble() / totalSpeakers.coerceAtLeast(1)) - (Math.PI / 2.0)
        val spkX = (cos(angleRad) * 0.78).toFloat()
        val spkY = (sin(angleRad) * 0.78).toFloat()
        val dx = spkX - sourceX.coerceIn(-1f, 1f)
        val dy = spkY - sourceY.coerceIn(-1f, 1f)
        val distSq = dx * dx + dy * dy
        return (1f / (1f + 2.2f * distSq)).coerceIn(0.12f, 1.0f)
    }

    /**
     * Processes a 16-bit Little-Endian PCM frame (mono or stereo) into a new buffer,
     * applying per-device volume, mute, BeatSync 2D stage multiplier, EQ preset, and L/C/R/Surround matrixing.
     */
    fun processPcm16Frame(
        pcmBytes: ByteArray,
        channelCount: Int,
        config: SpeakerConfig,
        runtimeState: MixerRuntimeState
    ): ByteArray {
        if (pcmBytes.isEmpty()) return pcmBytes
        val out = processPcm16FrameInto(
            pcmBytes = pcmBytes,
            length = pcmBytes.size,
            channelCount = channelCount,
            config = config,
            runtimeState = runtimeState
        )
        return if (out === pcmBytes) {
            pcmBytes
        } else {
            out.copyOf(pcmBytes.size)
        }
    }

    /**
     * Zero-allocation variant of [processPcm16Frame] that writes [length] bytes into
     * [MixerRuntimeState.scratchOutBytes] (pre-allocated and reused across 100Hz 10ms frames).
     * On the unity fast-path when [length] == `pcmBytes.size`, returns [pcmBytes] directly.
     */
    fun processPcm16FrameInto(
        pcmBytes: ByteArray,
        length: Int = pcmBytes.size,
        channelCount: Int,
        config: SpeakerConfig,
        runtimeState: MixerRuntimeState
    ): ByteArray {
        val frameLen = length.coerceAtMost(pcmBytes.size)
        if (frameLen <= 0) return pcmBytes
        val targetGain = if (config.isMuted) {
            0f
        } else {
            (config.volume.coerceIn(0f, 1f) * runtimeState.spatialStageMultiplier.coerceIn(0.1f, 1.2f)).coerceIn(0f, 1f)
        }

        // Fast path: unmuted full stereo at 100% volume and Flat EQ with no custom band gains
        if (frameLen == pcmBytes.size &&
            config.position == SpeakerPosition.STEREO &&
            runtimeState.eqPreset == AudioEqPreset.FLAT &&
            !runtimeState.hasCustomEqAdjustment() &&
            kotlin.math.abs(targetGain - 1.0f) < 0.01f &&
            kotlin.math.abs(runtimeState.currentGain - 1.0f) < 0.01f
        ) {
            runtimeState.currentGain = 1.0f
            return pcmBytes
        }

        val outBytes = runtimeState.ensureScratchOut(frameLen)

        if (channelCount <= 1) {
            val sampleCount = frameLen / 2
            val step = if (sampleCount > 0) (targetGain - runtimeState.currentGain) / sampleCount else 0f
            var g = runtimeState.currentGain
            var byteIdx = 0
            for (i in 0 until sampleCount) {
                g += step
                val s = readLeShort(pcmBytes, byteIdx)
                val eqSample = applySingleChannelEq(s, runtimeState)
                val scaled = (eqSample * g).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                writeLeShort(outBytes, byteIdx, scaled)
                byteIdx += 2
            }
            runtimeState.currentGain = targetGain
            return outBytes
        }

        // Stereo (2-channel) frame processing
        val stereoFrames = frameLen / 4
        val step = if (stereoFrames > 0) (targetGain - runtimeState.currentGain) / stereoFrames else 0f
        var g = runtimeState.currentGain
        var byteIdx = 0

        for (i in 0 until stereoFrames) {
            g += step
            val rawLeft = readLeShort(pcmBytes, byteIdx)
            val rawRight = readLeShort(pcmBytes, byteIdx + 2)
            applyStereoEq(rawLeft, rawRight, runtimeState)
            val leftIn = runtimeState.eqOutLeft
            val rightIn = runtimeState.eqOutRight

            val outL: Int
            val outR: Int

            when (config.position) {
                SpeakerPosition.LEFT -> {
                    val v = (leftIn * g).toInt()
                    outL = v
                    outR = v
                }
                SpeakerPosition.RIGHT -> {
                    val v = (rightIn * g).toInt()
                    outL = v
                    outR = v
                }
                SpeakerPosition.CENTER -> {
                    val mid = (((leftIn + rightIn) * 0.5f) * g).toInt()
                    outL = mid
                    outR = mid
                }
                SpeakerPosition.SURROUND -> {
                    val sideNow = ((leftIn - rightIn) * 0.65f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    val delayed = runtimeState.haasRingBuffer[runtimeState.haasWriteIdx].toInt()
                    runtimeState.haasRingBuffer[runtimeState.haasWriteIdx] = sideNow
                    runtimeState.haasWriteIdx = (runtimeState.haasWriteIdx + 1) % HAAS_DELAY_SAMPLES
                    val mixL = (((sideNow.toInt() * 0.6f) + (delayed * 0.5f)) * g).toInt()
                    val mixR = (((-sideNow.toInt() * 0.6f) + (delayed * 0.5f)) * g).toInt()
                    outL = mixL
                    outR = mixR
                }
                SpeakerPosition.STEREO -> {
                    outL = (leftIn * g).toInt()
                    outR = (rightIn * g).toInt()
                }
            }

            writeLeShort(outBytes, byteIdx, outL.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()))
            writeLeShort(outBytes, byteIdx + 2, outR.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()))
            byteIdx += 4
        }

        runtimeState.currentGain = targetGain
        return outBytes
    }

    private inline fun readLeShort(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) or (buf[offset + 1].toInt() shl 8)).toShort().toInt()
    }

    private inline fun writeLeShort(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun dbToLinearDelta(db: Float): Float = (db / 12f).coerceIn(-0.55f, 0.75f)

    private fun applySingleChannelEq(sample: Int, state: MixerRuntimeState): Int {
        val hasCustom = state.hasCustomEqAdjustment()
        if (state.eqPreset == AudioEqPreset.FLAT && !hasCustom) return sample
        state.lowPassLeft += 0.018f * (sample - state.lowPassLeft)
        val low = state.lowPassLeft
        val high = sample - low
        var out = when (state.eqPreset) {
            AudioEqPreset.BASS_BOOST -> sample + (low * 0.55f)
            AudioEqPreset.CINEMA_DIALOGUE -> (low * 0.85f) + (high * 1.25f)
            AudioEqPreset.VOCAL_CLARITY -> (low * 0.65f) + (high * 1.35f)
            AudioEqPreset.GAMING -> (low * 1.22f) + (high * 1.30f)
            AudioEqPreset.FLAT -> sample.toFloat()
        }
        if (hasCustom) {
            state.midLowPassLeft += 0.055f * (out - state.midLowPassLeft)
            state.midHighPassLeft += 0.16f * (out - state.midHighPassLeft)
            state.highShelfLeft += 0.38f * (out - state.highShelfLeft)
            val b0 = low
            val b1 = state.midLowPassLeft - low
            val b2 = state.midHighPassLeft - state.midLowPassLeft
            val b3 = state.highShelfLeft - state.midHighPassLeft
            val b4 = out - state.highShelfLeft
            val bands = state.customEqBandsDb
            out += b0 * dbToLinearDelta(bands[0]) +
                b1 * dbToLinearDelta(bands[1]) +
                b2 * dbToLinearDelta(bands[2]) +
                b3 * dbToLinearDelta(bands[3]) +
                b4 * dbToLinearDelta(bands[4])
        }
        return out.toInt()
    }

    private fun applyStereoEq(left: Int, right: Int, state: MixerRuntimeState) {
        val hasCustom = state.hasCustomEqAdjustment()
        if (state.eqPreset == AudioEqPreset.FLAT && !hasCustom) {
            state.eqOutLeft = left
            state.eqOutRight = right
            return
        }
        state.lowPassLeft += 0.018f * (left - state.lowPassLeft)
        state.lowPassRight += 0.018f * (right - state.lowPassRight)
        val lowL = state.lowPassLeft
        val lowR = state.lowPassRight
        val highL = left - lowL
        val highR = right - lowR
        var outL: Float
        var outR: Float
        when (state.eqPreset) {
            AudioEqPreset.BASS_BOOST -> {
                outL = left + (lowL * 0.55f)
                outR = right + (lowR * 0.55f)
            }
            AudioEqPreset.CINEMA_DIALOGUE -> {
                val mid = (highL + highR) * 0.2f
                outL = (lowL * 0.85f) + highL + mid
                outR = (lowR * 0.85f) + highR + mid
            }
            AudioEqPreset.VOCAL_CLARITY -> {
                outL = (lowL * 0.65f) + (highL * 1.35f)
                outR = (lowR * 0.65f) + (highR * 1.35f)
            }
            AudioEqPreset.GAMING -> {
                val sideBoost = (highL - highR) * 0.14f
                outL = (lowL * 1.22f) + (highL * 1.28f) + sideBoost
                outR = (lowR * 1.22f) + (highR * 1.28f) - sideBoost
            }
            AudioEqPreset.FLAT -> {
                outL = left.toFloat()
                outR = right.toFloat()
            }
        }
        if (hasCustom) {
            state.midLowPassLeft += 0.055f * (outL - state.midLowPassLeft)
            state.midLowPassRight += 0.055f * (outR - state.midLowPassRight)
            state.midHighPassLeft += 0.16f * (outL - state.midHighPassLeft)
            state.midHighPassRight += 0.16f * (outR - state.midHighPassRight)
            state.highShelfLeft += 0.38f * (outL - state.highShelfLeft)
            state.highShelfRight += 0.38f * (outR - state.highShelfRight)
            val bands = state.customEqBandsDb
            val g0 = dbToLinearDelta(bands[0])
            val g1 = dbToLinearDelta(bands[1])
            val g2 = dbToLinearDelta(bands[2])
            val g3 = dbToLinearDelta(bands[3])
            val g4 = dbToLinearDelta(bands[4])
            outL += lowL * g0 +
                (state.midLowPassLeft - lowL) * g1 +
                (state.midHighPassLeft - state.midLowPassLeft) * g2 +
                (state.highShelfLeft - state.midHighPassLeft) * g3 +
                (outL - state.highShelfLeft) * g4
            outR += lowR * g0 +
                (state.midLowPassRight - lowR) * g1 +
                (state.midHighPassRight - state.midLowPassRight) * g2 +
                (state.highShelfRight - state.midHighPassRight) * g3 +
                (outR - state.highShelfRight) * g4
        }
        state.eqOutLeft = outL.toInt()
        state.eqOutRight = outR.toInt()
    }

    /**
     * Attenuates a PCM frame by -6 dB (0.5x) for Packet-Loss Concealment (PLC) when a frame arrives late.
     */
    fun attenuateFrameForPlc(pcmBytes: ByteArray): ByteArray {
        if (pcmBytes.isEmpty()) return pcmBytes
        val out = ByteArray(pcmBytes.size)
        return attenuateFrameForPlcInto(pcmBytes, pcmBytes.size, out)
    }

    /**
     * Zero-allocation variant of [attenuateFrameForPlc] writing into [outBuffer].
     */
    fun attenuateFrameForPlcInto(
        pcmBytes: ByteArray,
        length: Int = pcmBytes.size,
        outBuffer: ByteArray
    ): ByteArray {
        val frameLen = length.coerceAtMost(pcmBytes.size).coerceAtMost(outBuffer.size)
        val count = frameLen / 2
        var byteIdx = 0
        for (i in 0 until count) {
            val s = readLeShort(pcmBytes, byteIdx) / 2
            writeLeShort(outBuffer, byteIdx, s)
            byteIdx += 2
        }
        return outBuffer
    }
}
