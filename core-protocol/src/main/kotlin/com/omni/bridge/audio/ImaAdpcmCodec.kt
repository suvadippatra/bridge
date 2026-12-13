package com.omni.bridge.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin 4-bit IMA-ADPCM audio codec for compact 8 kHz mono offline mesh Push-to-Talk clips.
 * Achieves a 4:1 compression ratio over 16-bit PCM (3 seconds of 8 kHz voice = ~12 KB),
 * fitting comfortably inside BLE L2CAP CoC frames and ephemeral Wi-Fi Aware Data Paths.
 *
 * Wire format:
 * - `[0..1]` Little-endian initial 16-bit predictor sample
 * - `[2]` Initial IMA step table index (0..88)
 * - `[3]` Reserved flags (0x01 = 8 kHz mono)
 * - `[4..N]` Packed 4-bit ADPCM nibbles (low nibble first, high nibble second)
 */
object ImaAdpcmCodec {

    const val MESH_VOICE_SAMPLE_RATE_HZ = 8_000
    private const val HEADER_BYTES = 4

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    fun encodePcm16Le(pcm16Le: ByteArray): ByteArray {
        val sampleCount = pcm16Le.size / 2
        if (sampleCount <= 0) return ByteArray(0)
        val bb = ByteBuffer.wrap(pcm16Le).order(ByteOrder.LITTLE_ENDIAN)
        val firstSample = bb.short.toInt()
        var predictor = firstSample
        var index = 0
        val remainingSamples = sampleCount - 1
        val nibbleBytes = (remainingSamples + 1) / 2
        val out = ByteArray(HEADER_BYTES + nibbleBytes)
        out[0] = (firstSample and 0xFF).toByte()
        out[1] = ((firstSample ushr 8) and 0xFF).toByte()
        out[2] = index.toByte()
        out[3] = 0x01

        var outPos = HEADER_BYTES
        var lowNibble = true
        var packed = 0
        for (i in 1 until sampleCount) {
            val sample = bb.short.toInt()
            val step = STEP_TABLE[index]
            var diff = sample - predictor
            var code = 0
            if (diff < 0) {
                code = 8
                diff = -diff
            }
            var delta = step shr 3
            if (diff >= step) {
                code = code or 4
                diff -= step
                delta += step
            }
            val stepHalf = step shr 1
            if (diff >= stepHalf) {
                code = code or 2
                diff -= stepHalf
                delta += stepHalf
            }
            val stepQuarter = step shr 2
            if (diff >= stepQuarter) {
                code = code or 1
                delta += stepQuarter
            }
            predictor = if ((code and 8) != 0) predictor - delta else predictor + delta
            predictor = predictor.coerceIn(-32768, 32767)
            index = (index + INDEX_TABLE[code]).coerceIn(0, STEP_TABLE.lastIndex)

            if (lowNibble) {
                packed = code and 0x0F
                lowNibble = false
            } else {
                packed = packed or ((code and 0x0F) shl 4)
                out[outPos++] = packed.toByte()
                lowNibble = true
            }
        }
        if (!lowNibble && outPos < out.size) {
            out[outPos] = packed.toByte()
        }
        return out
    }

    fun decodeToPcm16Le(adpcm: ByteArray): ByteArray {
        if (adpcm.size < HEADER_BYTES) return ByteArray(0)
        var predictor = (adpcm[0].toInt() and 0xFF) or (adpcm[1].toInt() shl 8)
        var index = (adpcm[2].toInt() and 0xFF).coerceIn(0, STEP_TABLE.lastIndex)
        val nibbleByteCount = adpcm.size - HEADER_BYTES
        val totalSamples = 1 + nibbleByteCount * 2
        val out = ByteArray(totalSamples * 2)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(predictor.toShort())

        for (i in HEADER_BYTES until adpcm.size) {
            val byteVal = adpcm[i].toInt() and 0xFF
            for (shift in 0..4 step 4) {
                val code = (byteVal ushr shift) and 0x0F
                val step = STEP_TABLE[index]
                var delta = step shr 3
                if ((code and 4) != 0) delta += step
                if ((code and 2) != 0) delta += step shr 1
                if ((code and 1) != 0) delta += step shr 2
                predictor = if ((code and 8) != 0) predictor - delta else predictor + delta
                predictor = predictor.coerceIn(-32768, 32767)
                index = (index + INDEX_TABLE[code]).coerceIn(0, STEP_TABLE.lastIndex)
                bb.putShort(predictor.toShort())
            }
        }
        return out
    }

    fun estimateDurationMs(adpcmBytes: Int, sampleRateHz: Int = MESH_VOICE_SAMPLE_RATE_HZ): Int {
        if (adpcmBytes <= HEADER_BYTES || sampleRateHz <= 0) return 0
        val samples = 1 + (adpcmBytes - HEADER_BYTES) * 2
        return ((samples * 1000L) / sampleRateHz).toInt()
    }
}
