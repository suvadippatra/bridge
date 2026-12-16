package com.omni.bridge.audio

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer

/**
 * Zero-bloat compressed audio codec for Bluetooth Speaker Mode and Low-Bandwidth Audio Share.
 *
 * Uses Android's built-in platform `MediaCodec` (`audio/opus`, ~32 kbps for 16 kHz mono) when
 * available on Android 10+ (API 29+), and falls back automatically and transparently to the
 * pure-Kotlin 4:1 [ImaAdpcmCodec] (~64 kbps for 16 kHz mono, 4x smaller than raw 256 kbps PCM16)
 * on older devices, OEMs without Opus encoders, or JVM unit test environments.
 *
 * Wire frame header (2 bytes):
 * - `[0]` Magic byte `0xB5`
 * - `[1]` Codec tag: `CODEC_OPUS (0x01)`, `CODEC_ADPCM (0x02)`, or `CODEC_PCM16 (0x00)`
 * - `[2..N]` Encoded payload bytes
 */
class OpusOrAdpcmAudioCodec(
    val sampleRateHz: Int = 16_000,
    val channelCount: Int = 1,
    val opusBitrateBps: Int = 32_000,
    private val preferOpus: Boolean = true
) {
    enum class ActiveCodec(val wireTag: Byte, val label: String) {
        PCM16(0x00, "PCM16"),
        OPUS(0x01, "Opus 32kbps"),
        ADPCM(0x02, "ADPCM 4:1")
    }

    private var encoder: MediaCodec? = null
    private var decoder: MediaCodec? = null
    private var activeEncoderCodec: ActiveCodec = ActiveCodec.ADPCM
    private var activeDecoderCodec: ActiveCodec = ActiveCodec.ADPCM
    private var ptsUs: Long = 0L

    val encoderCodec: ActiveCodec get() = activeEncoderCodec
    val decoderCodec: ActiveCodec get() = activeDecoderCodec

    fun startEncoder(): ActiveCodec {
        releaseEncoder()
        if (preferOpus && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val opusCodec = runCatching {
                val fmt = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    sampleRateHz,
                    channelCount
                ).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, opusBitrateBps)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
                    configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }.getOrNull()
            if (opusCodec != null) {
                encoder = opusCodec
                activeEncoderCodec = ActiveCodec.OPUS
                return activeEncoderCodec
            }
        }
        activeEncoderCodec = ActiveCodec.ADPCM
        return activeEncoderCodec
    }

    fun startDecoder(): ActiveCodec {
        releaseDecoder()
        if (preferOpus && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val opusDecoder = runCatching {
                val fmt = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    sampleRateHz,
                    channelCount
                ).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                    // Minimal OpusHead CSD-0 for 16 kHz mono
                    setByteBuffer("csd-0", buildOpusHeadCsd0(sampleRateHz, channelCount))
                    setByteBuffer("csd-1", ByteBuffer.allocate(8))
                    setByteBuffer("csd-2", ByteBuffer.allocate(8))
                }
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
                    configure(fmt, null, null, 0)
                    start()
                }
            }.getOrNull()
            if (opusDecoder != null) {
                decoder = opusDecoder
                activeDecoderCodec = ActiveCodec.OPUS
                return activeDecoderCodec
            }
        }
        activeDecoderCodec = ActiveCodec.ADPCM
        return activeDecoderCodec
    }

    /**
     * Encodes a 16-bit little-endian PCM frame into a self-describing compressed wire frame.
     */
    fun encodeFrame(pcm16Le: ByteArray): ByteArray {
        if (pcm16Le.isEmpty()) return ByteArray(0)
        val enc = encoder
        if (enc != null && activeEncoderCodec == ActiveCodec.OPUS) {
            val opusBytes = encodeViaMediaCodec(enc, pcm16Le)
            if (opusBytes != null && opusBytes.isNotEmpty()) {
                return wrapWireFrame(ActiveCodec.OPUS, opusBytes)
            }
            // Runtime Opus encoder failure -> gracefully downgrade to 4:1 ADPCM
            Log.w(TAG, "Opus encoder returned empty frame; falling back to 4:1 ADPCM")
            releaseEncoder()
            activeEncoderCodec = ActiveCodec.ADPCM
        }
        val adpcm = ImaAdpcmCodec.encodePcm16Le(pcm16Le)
        return wrapWireFrame(ActiveCodec.ADPCM, adpcm)
    }

    /**
     * Decodes a wire frame (Opus, ADPCM, or legacy raw PCM16 without header) back to PCM16 LE.
     */
    fun decodeFrame(wireFrame: ByteArray): ByteArray {
        if (wireFrame.size < HEADER_BYTES || wireFrame[0] != WIRE_MAGIC) {
            // Legacy raw PCM16 compatibility
            return wireFrame
        }
        val tag = wireFrame[1]
        val payload = wireFrame.copyOfRange(HEADER_BYTES, wireFrame.size)
        return when (tag) {
            ActiveCodec.OPUS.wireTag -> {
                val dec = decoder ?: run {
                    startDecoder()
                    decoder
                }
                if (dec != null) {
                    decodeViaMediaCodec(dec, payload) ?: ByteArray(0)
                } else {
                    ByteArray(0)
                }
            }
            ActiveCodec.ADPCM.wireTag -> ImaAdpcmCodec.decodeToPcm16Le(payload)
            else -> payload
        }
    }

    private fun encodeViaMediaCodec(codec: MediaCodec, pcm: ByteArray): ByteArray? {
        return runCatching {
            val inIdx = codec.dequeueInputBuffer(5_000L)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx) ?: return null
                inBuf.clear()
                inBuf.put(pcm)
                val durationUs = (pcm.size.toLong() / (2L * channelCount) * 1_000_000L) / sampleRateHz
                codec.queueInputBuffer(inIdx, 0, pcm.size, ptsUs, 0)
                ptsUs += durationUs
            }
            val info = MediaCodec.BufferInfo()
            val outIdx = codec.dequeueOutputBuffer(info, 8_000L)
            if (outIdx >= 0) {
                val outBuf = codec.getOutputBuffer(outIdx)
                val out = if (outBuf != null && info.size > 0) {
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    ByteArray(info.size).also { outBuf.get(it) }
                } else {
                    null
                }
                codec.releaseOutputBuffer(outIdx, false)
                out
            } else {
                null
            }
        }.getOrNull()
    }

    private fun decodeViaMediaCodec(codec: MediaCodec, opusPayload: ByteArray): ByteArray? {
        return runCatching {
            val inIdx = codec.dequeueInputBuffer(5_000L)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx) ?: return null
                inBuf.clear()
                inBuf.put(opusPayload)
                codec.queueInputBuffer(inIdx, 0, opusPayload.size, ptsUs, 0)
                ptsUs += 20_000L
            }
            val info = MediaCodec.BufferInfo()
            val outIdx = codec.dequeueOutputBuffer(info, 8_000L)
            if (outIdx >= 0) {
                val outBuf = codec.getOutputBuffer(outIdx)
                val out = if (outBuf != null && info.size > 0) {
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    ByteArray(info.size).also { outBuf.get(it) }
                } else {
                    null
                }
                codec.releaseOutputBuffer(outIdx, false)
                out
            } else {
                null
            }
        }.getOrNull()
    }

    fun releaseEncoder() {
        runCatching {
            encoder?.stop()
            encoder?.release()
        }
        encoder = null
    }

    fun releaseDecoder() {
        runCatching {
            decoder?.stop()
            decoder?.release()
        }
        decoder = null
    }

    fun release() {
        releaseEncoder()
        releaseDecoder()
    }

    companion object {
        private const val TAG = "OpusOrAdpcmCodec"
        const val WIRE_MAGIC: Byte = 0xB5.toByte()
        const val HEADER_BYTES = 2

        fun isCompressedWireFrame(bytes: ByteArray): Boolean {
            return bytes.size >= HEADER_BYTES && bytes[0] == WIRE_MAGIC
        }

        fun wrapWireFrame(codec: ActiveCodec, payload: ByteArray): ByteArray {
            val out = ByteArray(HEADER_BYTES + payload.size)
            out[0] = WIRE_MAGIC
            out[1] = codec.wireTag
            System.arraycopy(payload, 0, out, HEADER_BYTES, payload.size)
            return out
        }

        fun buildOpusHeadCsd0(sampleRateHz: Int, channels: Int): ByteBuffer {
            val header = ByteArray(19)
            "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(header, 0)
            header[8] = 1 // version
            header[9] = channels.toByte()
            // pre-skip = 312 samples LE
            header[10] = (312 and 0xFF).toByte()
            header[11] = ((312 ushr 8) and 0xFF).toByte()
            // sample rate LE
            header[12] = (sampleRateHz and 0xFF).toByte()
            header[13] = ((sampleRateHz ushr 8) and 0xFF).toByte()
            header[14] = ((sampleRateHz ushr 16) and 0xFF).toByte()
            header[15] = ((sampleRateHz ushr 24) and 0xFF).toByte()
            header[16] = 0
            header[17] = 0
            header[18] = 0 // channel mapping family 0
            return ByteBuffer.wrap(header)
        }
    }
}
