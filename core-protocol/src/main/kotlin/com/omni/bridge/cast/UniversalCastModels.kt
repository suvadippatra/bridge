package com.omni.bridge.cast

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class CastOperatingMode {
    IDLE,
    SENDER_CAST,
    SENDER_MIRACAST,
    SENDER_VIRTUAL_DESKTOP,
    RECEIVER_READY,
    RECEIVER_STREAMING,
    AWAITING_CONSENT
}

enum class CastProtocolType(val label: String) {
    GOOGLE_CAST("Google Cast V2"),
    MIRACAST_WFD("Miracast Wi-Fi Display"),
    BRIDGE_DIRECT("Bridge Direct Cast")
}

enum class CastContentMode(val label: String) {
    AUDIO_CAST("Audio Cast"),
    SCREEN_CAST("Screen Cast"),
    CAMERA_MIC_CAST("Camera & Mic Cast")
}

data class DiscoveredCastSink(
    val id: String,
    val friendlyName: String,
    val ipAddress: String,
    val controlPort: Int,
    val rtpPort: Int,
    val protocol: CastProtocolType,
    val supportsDesktopMode: Boolean = true
)

data class VirtualDesktopConfig(
    val width: Int = 1920,
    val height: Int = 1080,
    val dpi: Int = 240,
    val fps: Int = 60,
    val bitrateBps: Int = 8_000_000,
    val preferVendorDesktopLauncher: Boolean = true
)

data class CastSessionTelemetry(
    val activeProtocol: CastProtocolType = CastProtocolType.GOOGLE_CAST,
    val targetHost: String = "",
    val resolutionLabel: String = "1920x1080 @ 60fps",
    val framesTransmitted: Long = 0L,
    val framesReceived: Long = 0L,
    val rtcpAckCount: Long = 0L,
    val rtcpNackCount: Long = 0L,
    val currentBitrateKbps: Int = 6000,
    val launchedDesktopPackage: String? = null
)

enum class DesktopProjectionModality(val label: String) {
    CABLE_DP_ALT("Cable DP Alt"),
    ANYSCREEN_WEB("AnyScreen Web"),
    DIRECT_SCREEN("DirectScreen"),
    AR_GLASSES_3DOF("AR Glasses 3DoF")
}

data class RemoteScreenHostUiState(
    val isHosting: Boolean = false,
    val webClientUrl: String = "",
    val wsEndpointUrl: String = "",
    val pairingCode: String = "",
    val connectedClients: Int = 0,
    val isTlsEnabled: Boolean = false,
    val audioCaptureActive: Boolean = false,
    val fps: Int = 30,
    val resolutionLabel: String = "1280x720",
    val statusMessage: String = "Idle"
)

data class RemoteScreenViewerUiState(
    val isOpen: Boolean = false,
    val isConnected: Boolean = false,
    val targetHostIp: String = "",
    val targetPort: Int = 8765,
    val targetDeviceName: String = "",
    val pairingCode: String = "",
    val videoWidth: Int = 1280,
    val videoHeight: Int = 720,
    val framesDecoded: Long = 0L,
    val isAudioPlaying: Boolean = false,
    val isAudioMuted: Boolean = false,
    val isPrivacyPaused: Boolean = false,
    val privacyMessage: String = "",
    val statusMessage: String = "Disconnected"
)

data class PendingCastConsent(
    val sessionId: String,
    val peerName: String,
    val peerIp: String,
    val protocol: CastProtocolType,
    val peerCertFingerprint: String = "",
    val requestedAtMs: Long = System.currentTimeMillis(),
    val isPullRequest: Boolean = false
)

data class UniversalCastUiState(
    val mode: CastOperatingMode = CastOperatingMode.IDLE,
    val selectedProtocol: CastProtocolType = CastProtocolType.GOOGLE_CAST,
    val selectedContentMode: CastContentMode = CastContentMode.SCREEN_CAST,
    val selectedModality: DesktopProjectionModality = DesktopProjectionModality.ANYSCREEN_WEB,
    val receiverEnabled: Boolean = false,
    val receiverDeviceName: String = "Bridge Cast Display",
    val discoveredSinks: List<DiscoveredCastSink> = emptyList(),
    val activeSink: DiscoveredCastSink? = null,
    val desktopConfig: VirtualDesktopConfig = VirtualDesktopConfig(),
    val telemetry: CastSessionTelemetry = CastSessionTelemetry(),
    val pendingConsent: PendingCastConsent? = null,
    val statusMessage: String = "Ready for Google Cast, Miracast WFD, or Wireless Desktop"
)

/**
 * Thread-local AES-128-CTR cipher with in-place IV XOR (`IV[0..3] ^= frameId`)
 * to avoid per-frame `Cipher.getInstance` and IV array allocations on the hot media path.
 */
class CastStreamCipher(
    aesKey16: ByteArray,
    baseIvMask16: ByteArray
) {
    private val keySpec: SecretKeySpec
    private val baseIv: ByteArray
    private val threadLocalCipher = ThreadLocal.withInitial { Cipher.getInstance("AES/CTR/NoPadding") }
    private val threadLocalIv = ThreadLocal.withInitial { ByteArray(16) }

    init {
        require(aesKey16.size == 16) { "AES key must be 16 bytes" }
        require(baseIvMask16.size == 16) { "Base IV mask must be 16 bytes" }
        keySpec = SecretKeySpec(aesKey16.copyOf(), "AES")
        baseIv = baseIvMask16.copyOf()
    }

    fun transform(payload: ByteArray, frameId: Long): ByteArray {
        if (payload.isEmpty()) return payload
        val iv = threadLocalIv.get()!!
        System.arraycopy(baseIv, 0, iv, 0, 16)
        val fId = (frameId and 0xFFFFFFFFL).toInt()
        iv[0] = (iv[0].toInt() xor ((fId ushr 24) and 0xFF)).toByte()
        iv[1] = (iv[1].toInt() xor ((fId ushr 16) and 0xFF)).toByte()
        iv[2] = (iv[2].toInt() xor ((fId ushr 8) and 0xFF)).toByte()
        iv[3] = (iv[3].toInt() xor (fId and 0xFF)).toByte()
        val cipher = threadLocalCipher.get()!!
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(iv))
        return cipher.doFinal(payload)
    }
}

/**
 * AES-128-CTR RTP payload encryption/decryption engine matching the Google Cast V2
 * and Direct Cast media transport specification (IV[0..3] ^= frameId big-endian).
 */
object CastTransportCrypto {

    fun generateKeyMaterial(): ByteArray {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes
    }

    fun deriveFrameIv(baseIvMask: ByteArray, frameId: Long): ByteArray {
        require(baseIvMask.size == 16) { "Base IV mask must be 16 bytes" }
        val iv = baseIvMask.copyOf()
        val fId = (frameId and 0xFFFFFFFFL).toInt()
        iv[0] = (iv[0].toInt() xor ((fId ushr 24) and 0xFF)).toByte()
        iv[1] = (iv[1].toInt() xor ((fId ushr 16) and 0xFF)).toByte()
        iv[2] = (iv[2].toInt() xor ((fId ushr 8) and 0xFF)).toByte()
        iv[3] = (iv[3].toInt() xor (fId and 0xFF)).toByte()
        return iv
    }

    fun transformAes128Ctr(
        payload: ByteArray,
        aesKey: ByteArray,
        baseIvMask: ByteArray,
        frameId: Long
    ): ByteArray {
        if (payload.isEmpty()) return payload
        return CastStreamCipher(aesKey, baseIvMask).transform(payload, frameId)
    }
}

/**
 * Packetizer and signaling codec for:
 * 1. Miracast Wi-Fi Display RTSP (M1-M7 on TCP port 7236) + MPEG-TS over RTP (7 x 188 = 1316B + 12B RTP = 1328B)
 * 2. Google Cast V2 control signaling (CONNECT, PING/PONG, GET_STATUS/RECEIVER_STATUS, OFFER/ANSWER)
 * 3. Cast RTP framing with sequence numbers, frameId, and packetId/maxPacketId for deterministic reassembly.
 */
object MpegTsRtpPacketizer {
    const val TS_PACKET_SIZE = 188
    const val TS_PACKETS_PER_RTP = 7
    const val RTP_HEADER_SIZE = 12
    const val MIRACAST_RTP_PACKET_SIZE = RTP_HEADER_SIZE + (TS_PACKET_SIZE * TS_PACKETS_PER_RTP) // 1328 bytes
    const val PID_PAT: Int = 0x0000
    const val PID_PMT: Int = 0x1000
    const val PID_VIDEO_H264: Int = 0x1011

    fun packetizeAnnexBToMiracastRtp(
        annexBFrame: ByteArray,
        ptsUs: Long,
        rtpSequenceStart: Int,
        continuityCounterStart: Int,
        ssrc: Int = 0x53594E43
    ): Pair<List<ByteArray>, Int> {
        if (annexBFrame.isEmpty()) return emptyList<ByteArray>() to rtpSequenceStart
        val tsPackets = mutableListOf<ByteArray>()
        var cc = continuityCounterStart and 0x0F

        // Emit PES header + H.264 payload across 188-byte MPEG-TS cells
        val pts90k = (ptsUs * 90L / 1000L) and 0x1FFFFFFFFL
        val pesHeader = buildVideoPesHeader(annexBFrame.size, pts90k)
        val combined = ByteArray(pesHeader.size + annexBFrame.size)
        System.arraycopy(pesHeader, 0, combined, 0, pesHeader.size)
        System.arraycopy(annexBFrame, 0, combined, pesHeader.size, annexBFrame.size)

        var offset = 0
        var isFirst = true
        while (offset < combined.size) {
            val ts = ByteArray(TS_PACKET_SIZE)
            val remaining = combined.size - offset
            val maxPayload = TS_PACKET_SIZE - 4
            ts[0] = 0x47.toByte()
            val pusi = if (isFirst) 0x40 else 0x00
            ts[1] = (pusi or ((PID_VIDEO_H264 ushr 8) and 0x1F)).toByte()
            ts[2] = (PID_VIDEO_H264 and 0xFF).toByte()

            if (remaining >= maxPayload) {
                ts[3] = (0x10 or cc).toByte()
                System.arraycopy(combined, offset, ts, 4, maxPayload)
                offset += maxPayload
            } else {
                val stuffingLen = maxPayload - remaining
                ts[3] = (0x30 or cc).toByte()
                ts[4] = (stuffingLen - 1).coerceAtLeast(0).toByte()
                if (stuffingLen > 1) {
                    ts[5] = 0x00
                    for (i in 6 until (4 + stuffingLen)) {
                        ts[i] = 0xFF.toByte()
                    }
                }
                System.arraycopy(combined, offset, ts, 4 + stuffingLen, remaining)
                offset += remaining
            }
            cc = (cc + 1) and 0x0F
            isFirst = false
            tsPackets.add(ts)
        }

        // Pad to multiple of 7 TS packets so every UDP packet is an exact 1328-byte Miracast RTP datagram
        while (tsPackets.size % TS_PACKETS_PER_RTP != 0) {
            tsPackets.add(buildNullTsPacket())
        }

        val rtpDatagrams = mutableListOf<ByteArray>()
        var seq = rtpSequenceStart and 0xFFFF
        val rtpTimestamp = (ptsUs * 90L / 1000L).toInt()
        for (chunkIndex in tsPackets.indices step TS_PACKETS_PER_RTP) {
            val isLastDatagram = (chunkIndex + TS_PACKETS_PER_RTP) >= tsPackets.size
            val packet = ByteArray(MIRACAST_RTP_PACKET_SIZE)
            packet[0] = 0x80.toByte() // V=2
            packet[1] = ((if (isLastDatagram) 0x80 else 0x00) or 33).toByte() // PT=33 (MP2T)
            packet[2] = ((seq ushr 8) and 0xFF).toByte()
            packet[3] = (seq and 0xFF).toByte()
            ByteBuffer.wrap(packet, 4, 8).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(rtpTimestamp)
                putInt(ssrc)
            }
            for (j in 0 until TS_PACKETS_PER_RTP) {
                System.arraycopy(
                    tsPackets[chunkIndex + j],
                    0,
                    packet,
                    RTP_HEADER_SIZE + (j * TS_PACKET_SIZE),
                    TS_PACKET_SIZE
                )
            }
            rtpDatagrams.add(packet)
            seq = (seq + 1) and 0xFFFF
        }
        return rtpDatagrams to seq
    }

    private val miracastAssemblyLock = Any()
    private val miracastFrameBuffer = java.io.ByteArrayOutputStream()
    private const val MAX_MIRACAST_FRAME_BYTES = 4 * 1024 * 1024

    fun resetMiracastDepacketizer() {
        synchronized(miracastAssemblyLock) {
            miracastFrameBuffer.reset()
        }
    }

    fun depacketizeMiracastRtpToPayload(rtpPacket: ByteArray): ByteArray {
        if (rtpPacket.size <= RTP_HEADER_SIZE) return ByteArray(0)
        val rtpMarker = (rtpPacket[1].toInt() and 0x80) != 0
        synchronized(miracastAssemblyLock) {
            var completedFrame: ByteArray? = null
            var pos = RTP_HEADER_SIZE
            while (pos + TS_PACKET_SIZE <= rtpPacket.size) {
                if (rtpPacket[pos] == 0x47.toByte()) {
                    val pid = ((rtpPacket[pos + 1].toInt() and 0x1F) shl 8) or (rtpPacket[pos + 2].toInt() and 0xFF)
                    val afc = (rtpPacket[pos + 3].toInt() ushr 4) and 0x03
                    if (pid == PID_VIDEO_H264 && (afc == 1 || afc == 3)) {
                        var payloadStart = pos + 4
                        if (afc == 3) {
                            val adaptLen = rtpPacket[pos + 4].toInt() and 0xFF
                            payloadStart += 1 + adaptLen
                        }
                        val pusi = (rtpPacket[pos + 1].toInt() and 0x40) != 0
                        if (pusi) {
                            if (miracastFrameBuffer.size() > 0 && completedFrame == null) {
                                completedFrame = miracastFrameBuffer.toByteArray()
                                miracastFrameBuffer.reset()
                            }
                            if (payloadStart + 9 <= pos + TS_PACKET_SIZE &&
                                rtpPacket[payloadStart] == 0.toByte() &&
                                rtpPacket[payloadStart + 1] == 0.toByte() &&
                                rtpPacket[payloadStart + 2] == 1.toByte()
                            ) {
                                val pesHeaderDataLen = rtpPacket[payloadStart + 8].toInt() and 0xFF
                                payloadStart += 9 + pesHeaderDataLen
                            }
                        }
                        val len = (pos + TS_PACKET_SIZE) - payloadStart
                        if (len > 0 && payloadStart >= pos && payloadStart + len <= pos + TS_PACKET_SIZE) {
                            if (miracastFrameBuffer.size() + len > MAX_MIRACAST_FRAME_BYTES) {
                                miracastFrameBuffer.reset()
                            }
                            miracastFrameBuffer.write(rtpPacket, payloadStart, len)
                        }
                    }
                }
                pos += TS_PACKET_SIZE
            }
            if (rtpMarker && miracastFrameBuffer.size() > 0) {
                val frame = miracastFrameBuffer.toByteArray()
                miracastFrameBuffer.reset()
                return completedFrame ?: frame
            }
            return completedFrame ?: ByteArray(0)
        }
    }

    private fun buildVideoPesHeader(payloadSize: Int, pts90k: Long): ByteArray {
        val pesLen = if (payloadSize + 8 <= 0xFFFF) payloadSize + 8 else 0
        return byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(),
            ((pesLen ushr 8) and 0xFF).toByte(),
            (pesLen and 0xFF).toByte(),
            0x80.toByte(),
            0x80.toByte(),
            0x05,
            (0x21 or (((pts90k ushr 30) and 0x07).toInt() shl 1)).toByte(),
            ((pts90k ushr 22) and 0xFF).toByte(),
            (0x01 or (((pts90k ushr 15) and 0x7F).toInt() shl 1)).toByte(),
            ((pts90k ushr 7) and 0xFF).toByte(),
            (0x01 or ((pts90k and 0x7F).toInt() shl 1)).toByte()
        )
    }

    private fun buildNullTsPacket(): ByteArray {
        val ts = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        ts[0] = 0x47
        ts[1] = 0x1F
        ts[2] = 0xFF.toByte()
        ts[3] = 0x10
        return ts
    }

    fun buildRtspResponse(cseq: Int, extraHeaders: Map<String, String> = emptyMap(), body: String = ""): String {
        val sb = StringBuilder()
        sb.append("RTSP/1.0 200 OK\r\n")
        sb.append("CSeq: $cseq\r\n")
        extraHeaders.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        if (body.isNotEmpty()) {
            sb.append("Content-Type: text/parameters\r\n")
            sb.append("Content-Length: ${body.toByteArray().size}\r\n")
        }
        sb.append("\r\n")
        if (body.isNotEmpty()) sb.append(body)
        return sb.toString()
    }
}
