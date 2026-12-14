package com.omni.bridge.audioaccessory

import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Pure Kotlin binary wire framing & payload codecs for the local realme VENDOR_TL RFCOMM Channel 15
 * protocol (`realme_buds_protocol_and_control.md`). Zero cloud or internet dependencies.
 */
object VendorAncProtocolFraming {

    val RFCOMM_UUID: UUID = UUID.fromString("0000079A-D102-11E1-9B23-00025B00A5A5")
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    const val RFCOMM_CHANNEL_DEFAULT = 15
    const val FRAME_HEADER_BYTE: Byte = 0xAA.toByte()

    // Hardware Model IDs
    const val MODEL_BUDS_WIRELESS_5_ANC = "051412"
    const val MODEL_BUDS_T200_LITE = "065052"

    // Query Command IDs (0x01xx)
    const val CMD_HANDSHAKE = 0x0100
    const val CMD_PRODUCT_ID = 0x0103
    const val CMD_BATTERY = 0x0106
    const val CMD_BUTTON_MAP_QUERY = 0x0108
    const val CMD_WEARING_STATUS_QUERY = 0x0109
    const val CMD_ANC_STATE = 0x010C
    const val CMD_EQ_PRESET_QUERY = 0x010F
    const val CMD_DUAL_DEVICE_LIST = 0x0112
    const val CMD_VOLUME_ENHANCER_QUERY = 0x0113

    // Subscription & Async Push Command IDs (0x02xx)
    const val CMD_SUBSCRIBE_CODES = 0x0200
    const val CMD_PUSH_EVENT = 0x0204
    const val CMD_SUBSCRIBE = 0x0205

    // Write / Control Command IDs (0x04xx)
    const val CMD_FIND_EARBUDS = 0x0400
    const val CMD_BUTTON_MAP_SET = 0x0401
    const val CMD_FEATURE_SWITCH_SET = 0x0403
    const val CMD_ANC_SET = 0x0404
    const val CMD_FIT_TEST = 0x0405
    const val CMD_EQ_PRESET_SET = 0x0406
    const val CMD_VOLUME_ENHANCER_SET = 0x0407
    const val CMD_AUTO_SWITCH_SYNC = 0x0413
    const val CMD_CUSTOM_EQ_SET = 0x0418
    const val CMD_DYNAMIC_BASS_LEVEL = 0x041B
    const val CMD_SPATIAL_RENDER_TARGET = 0x041E
    const val CMD_SPATIAL_MODE_SET = 0x0422
    const val CMD_DUAL_DEVICE_CONTROL = 0x0429

    // Inbound Earbud -> Host Watchdog & Trigger Requests (0x05xx)
    const val CMD_REQ_TIMESTAMP = 0x0500
    const val CMD_REQ_FIND_PHONE_TRIGGER = 0x0502
    const val CMD_REQ_APP_CHECK = 0x050C
    const val CMD_REQ_CAPABILITY = 0x051C
    const val CMD_REQ_SPATIAL = 0x051D

    // Feature IDs used with CMD_FEATURE_SWITCH_SET (0x0403)
    const val FEATURE_IN_EAR_DETECTION: Byte = 0x04
    const val FEATURE_GAME_MODE: Byte = 0x06
    const val FEATURE_AUTO_ANSWER: Byte = 0x08
    const val FEATURE_DUAL_CONNECTION: Byte = 0x11
    const val FEATURE_SPATIAL_AUDIO: Byte = 0x1B
    const val FEATURE_DYNAMIC_AUDIO: Byte = 0x1D
    const val FEATURE_WIND_NOISE_REDUCTION: Byte = 0x22
    const val FEATURE_VOCAL_BOOST: Byte = 0x23
    const val FEATURE_FIND_PHONE: Byte = 0x26

    // Push Notification Event Codes (inside CMD_PUSH_EVENT 0x0204)
    const val PUSH_BATTERY: Byte = 0x01
    const val PUSH_WEARING: Byte = 0x02
    const val PUSH_ANC: Byte = 0x03
    const val PUSH_FIT_TEST_RESULT: Byte = 0x04
    const val PUSH_GAME_MODE: Byte = 0x05
    const val PUSH_DUAL_DEVICES: Byte = 0x06

    // Firmware Error Codes
    const val ERR_OK: Byte = 0x00
    const val ERR_NOT_IN_EAR: Byte = 0x0E

    val EQ_BAND_LABELS = listOf(
        "31Hz", "62Hz", "125Hz", "250Hz", "500Hz",
        "1kHz", "2kHz", "4kHz", "8kHz", "16kHz"
    )

    enum class RealmeHardwareModel(
        val modelId: String,
        val displayName: String,
        val formFactor: AudioFormFactor,
        val capabilities: AudioAccessoryCapabilities
    ) {
        BUDS_WIRELESS_5_ANC(
            modelId = MODEL_BUDS_WIRELESS_5_ANC,
            displayName = "realme Buds Wireless 5 ANC",
            formFactor = AudioFormFactor.NECKBAND,
            capabilities = AudioAccessoryCapabilities.REALME_WIRELESS_5_ANC
        ),
        BUDS_T200_LITE(
            modelId = MODEL_BUDS_T200_LITE,
            displayName = "realme Buds T200 Lite",
            formFactor = AudioFormFactor.TWS_EARBUDS,
            capabilities = AudioAccessoryCapabilities.REALME_T200_LITE
        ),
        OTHER(
            modelId = "GENERIC",
            displayName = "realme Audio Device",
            formFactor = AudioFormFactor.TWS_EARBUDS,
            capabilities = AudioAccessoryCapabilities.REALME_GENERIC
        );

        companion object {
            fun fromModelId(id: String): RealmeHardwareModel {
                return when (id.trim().uppercase()) {
                    MODEL_BUDS_WIRELESS_5_ANC -> BUDS_WIRELESS_5_ANC
                    MODEL_BUDS_T200_LITE -> BUDS_T200_LITE
                    else -> OTHER
                }
            }
        }
    }

    data class RealmeFrame(
        val cmd: Int,
        val seq: Int,
        val payload: ByteArray
    ) {
        /**
         * Encodes frame into `[0xAA][VarInt TotalLen][0x00][0x00][Cmd LE][Seq][PayLen LE][Payload]`.
         */
        fun toBytes(): ByteArray {
            val payLen = payload.size
            val totalLen = 7 + payLen
            val out = ByteArrayOutputStream(16 + payLen)
            out.write(0xAA)

            var rem = totalLen
            while (true) {
                var b = rem and 0x7F
                rem = rem ushr 7
                if (rem != 0) {
                    b = b or 0x80
                    out.write(b)
                } else {
                    out.write(b)
                    break
                }
            }

            out.write(0x00) // Slice (unfragmented)
            out.write(0x00) // Reserved
            out.write(cmd and 0xFF)
            out.write((cmd ushr 8) and 0xFF)
            out.write(seq and 0xFF)
            out.write(payLen and 0xFF)
            out.write((payLen ushr 8) and 0xFF)
            out.write(payload)
            return out.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RealmeFrame) return false
            return cmd == other.cmd && seq == other.seq && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = cmd
            result = 31 * result + seq
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    data class ParsedFrameResult(
        val frame: RealmeFrame,
        val bytesConsumed: Int
    )

    /**
     * Parses a single `0xAA` frame from [buf], returning null if more bytes are needed.
     * Throws [IllegalArgumentException] only on malformed payload boundaries.
     */
    fun parseFrame(buf: ByteArray, length: Int = buf.size): ParsedFrameResult? {
        if (length <= 0) return null
        var startPos = -1
        for (i in 0 until length) {
            if (buf[i] == FRAME_HEADER_BYTE) {
                startPos = i
                break
            }
        }
        if (startPos < 0) return null

        var idx = startPos + 1
        if (idx >= length) return null

        var totalLen = 0
        var shift = 0
        while (true) {
            if (idx >= length) return null
            val b = buf[idx].toInt() and 0xFF
            idx++
            totalLen = totalLen or ((b and 0x7F) shl shift)
            shift += 7
            if (shift > 28) throw IllegalArgumentException("VarInt length overflow")
            if ((b and 0x80) == 0) break
        }

        if (totalLen < 7) throw IllegalArgumentException("Invalid TotalLen=$totalLen < 7")
        if (length < idx + totalLen) return null

        val cmd = (buf[idx + 2].toInt() and 0xFF) or ((buf[idx + 3].toInt() and 0xFF) shl 8)
        val seq = buf[idx + 4].toInt() and 0xFF
        val payLen = (buf[idx + 5].toInt() and 0xFF) or ((buf[idx + 6].toInt() and 0xFF) shl 8)

        val payloadStart = idx + 7
        val payloadEnd = payloadStart + payLen
        if (payloadEnd > idx + totalLen) {
            throw IllegalArgumentException("Payload boundary exceeds TotalLen ($payLen > ${totalLen - 7})")
        }

        val payload = buf.copyOfRange(payloadStart, payloadEnd)
        return ParsedFrameResult(
            frame = RealmeFrame(cmd = cmd, seq = seq, payload = payload),
            bytesConsumed = idx + totalLen
        )
    }

    /**
     * Extracts 6-char hex model ID from `CMD_PRODUCT_ID (0x8103)` payload `[status, b1, b2, b3]`.
     */
    fun parseProductModelId(payload: ByteArray): String {
        if (payload.size < 4) return "UNKNOWN"
        return "%02X%02X%02X".format(
            payload[3].toInt() and 0xFF,
            payload[2].toInt() and 0xFF,
            payload[1].toInt() and 0xFF
        )
    }

    /**
     * Parses `CMD_BATTERY (0x8106)` or `PUSH_BATTERY (0x0204 01)` payload into Neckband vs TWS Tri-Unit.
     */
    fun parseBatteryPayload(
        payload: ByteArray,
        isTws: Boolean
    ): BatteryTelemetry {
        if (payload.isEmpty()) return BatteryTelemetry.Unknown
        val offset = if (payload[0] == ERR_OK || payload[0] == PUSH_BATTERY) 1 else 0
        if (offset >= payload.size) return BatteryTelemetry.Unknown

        val count = payload[offset].toInt() and 0xFF
        var idx = offset + 1

        if (!isTws || count == 1) {
            if (idx + 1 < payload.size) {
                val raw = payload[idx + 1].toInt() and 0xFF
                return BatteryTelemetry.SingleUnit(
                    levelPercent = (raw and 0x7F).coerceIn(0, 100),
                    isCharging = (raw and 0x80) != 0
                )
            }
            return BatteryTelemetry.Unknown
        }

        var leftPct: Int? = null
        var leftChg = false
        var rightPct: Int? = null
        var rightChg = false
        var casePct: Int? = null
        var caseChg = false

        repeat(count) {
            if (idx + 1 >= payload.size) return@repeat
            val part = payload[idx].toInt() and 0xFF
            val raw = payload[idx + 1].toInt() and 0xFF
            idx += 2
            val level = (raw and 0x7F).coerceIn(0, 100)
            val charging = (raw and 0x80) != 0
            when (part) {
                0x01 -> {
                    leftPct = level
                    leftChg = charging
                }
                0x02 -> {
                    rightPct = level
                    rightChg = charging
                }
                0x03 -> {
                    casePct = level
                    caseChg = charging
                }
            }
        }

        return BatteryTelemetry.TriUnit(
            leftPercent = leftPct,
            leftCharging = leftChg,
            rightPercent = rightPct,
            rightCharging = rightChg,
            casePercent = casePct,
            caseCharging = caseChg
        )
    }

    /**
     * Parses `CMD_DUAL_DEVICE_LIST (0x8112)` or `PUSH_DUAL_DEVICES (0x0204 06)` paired host table.
     */
    fun parseDualDevicesPayload(payload: ByteArray): List<PairedHostDevice> {
        if (payload.isEmpty()) return emptyList()
        val offset = if (payload[0] == ERR_OK || payload[0] == PUSH_DUAL_DEVICES) 1 else 0
        if (offset >= payload.size) return emptyList()

        val count = payload[offset].toInt() and 0xFF
        var idx = offset + 1
        val out = mutableListOf<PairedHostDevice>()

        repeat(count) {
            if (idx + 10 > payload.size) return@repeat
            val mac = ByteArray(6)
            for (i in 0 until 6) {
                mac[5 - i] = payload[idx + i]
            }
            idx += 6
            val state = payload[idx + 1].toInt() and 0xFF
            val flags = payload[idx + 2].toInt() and 0xFF
            val nameLen = payload[idx + 3].toInt() and 0xFF
            idx += 4

            if (idx + nameLen > payload.size) return@repeat
            val name = String(payload, idx, nameLen, Charsets.UTF_8).trim()
            idx += nameLen

            val status = when {
                (flags and 0x01) != 0 -> MultipointHostStatus.THIS_DEVICE
                state == 0x02 -> MultipointHostStatus.CONNECTED
                else -> MultipointHostStatus.NOT_CONNECTED
            }

            out += PairedHostDevice(
                macBytes = mac,
                macFormatted = mac.joinToString(":") { "%02X".format(it.toInt() and 0xFF) },
                name = name.ifBlank { mac.joinToString(":") { "%02X".format(it.toInt() and 0xFF) } },
                status = status,
                isPrimaryAudio = (flags and 0x02) != 0,
                isPlaying = (flags and 0x04) != 0
            )
        }
        return out
    }

    fun buildUnixEpochLeReply(epochSeconds: Long): ByteArray {
        val sec = (epochSeconds and 0xFFFFFFFFL).toInt()
        return byteArrayOf(
            0x00,
            (sec and 0xFF).toByte(),
            ((sec ushr 8) and 0xFF).toByte(),
            ((sec ushr 16) and 0xFF).toByte(),
            ((sec ushr 24) and 0xFF).toByte()
        )
    }

    /**
     * Builds the 3-byte Dynamic Bass TLV payload (`[0xFB, 0x05, level]`) for `CMD_DYNAMIC_BASS_LEVEL (0x041B)`.
     */
    fun buildDynamicBassPayload(level: Int): ByteArray =
        byteArrayOf(0xFB.toByte(), 0x05, level.coerceIn(1, 5).toByte())

    /**
     * Builds the mandatory autonomous watchdog reply payload for `0x05xx` earbud->host requests.
     */
    fun buildWatchdogReplyPayload(cmd: Int, epochSeconds: Long = System.currentTimeMillis() / 1000L): ByteArray? {
        return when (cmd) {
            CMD_REQ_TIMESTAMP -> buildUnixEpochLeReply(epochSeconds)
            CMD_REQ_APP_CHECK -> byteArrayOf(0x00, 0x01, 0x00)
            CMD_REQ_CAPABILITY -> byteArrayOf(0x00, 0x00, 0x00)
            CMD_REQ_SPATIAL, CMD_REQ_FIND_PHONE_TRIGGER -> byteArrayOf(0x00)
            else -> null
        }
    }

    /**
     * Evaluates `CMD_REQ_FIND_PHONE_TRIGGER (0x0502)` payload (`0x05` spec trigger or `0x01` legacy start).
     */
    fun isFindPhoneTriggerRinging(payload: ByteArray): Boolean {
        val code = payload.firstOrNull()?.toInt()?.and(0xFF) ?: return false
        return code == 0x05 || code == 0x01
    }

    enum class AncSetResponseStatus {
        ACCEPTED,
        NOT_IN_EAR,
        REJECTED,
        NO_RESPONSE
    }

    /**
     * Builds ordered `CMD_ANC_SET (0x0404)` candidate payloads covering OPOv1 3-byte TLV
     * `[0x01, 0x01, mode]`, dual-byte VENDOR_TL `[mode, subLevel]`, 2-byte `[0x01, mode]`,
     * and legacy 1-byte `[mode]`.
     */
    fun buildAncSetCandidatePayloads(mode: AncMode): List<ByteArray> {
        val subLevel: Byte = when (mode) {
            AncMode.DEEP -> 0x03
            AncMode.MODERATE -> 0x02
            AncMode.LIGHT -> 0x01
            AncMode.SMART -> 0x04
            AncMode.TRANSPARENCY -> 0x02
            AncMode.OFF -> 0x00
        }
        val m = mode.wireCode.toByte()
        val list = mutableListOf(
            byteArrayOf(0x01, 0x01, m),
            byteArrayOf(m, subLevel),
            byteArrayOf(0x01, m),
            byteArrayOf(m)
        )
        if (mode == AncMode.OFF) {
            list += byteArrayOf(0x01, 0x01, 0x00)
        }
        return list
    }

    fun evaluateAncSetResponse(frame: RealmeFrame?): AncSetResponseStatus {
        if (frame == null) return AncSetResponseStatus.NO_RESPONSE
        val payload = frame.payload
        if (payload.isEmpty()) return AncSetResponseStatus.ACCEPTED
        return when (payload[0]) {
            ERR_OK -> AncSetResponseStatus.ACCEPTED
            ERR_NOT_IN_EAR -> AncSetResponseStatus.NOT_IN_EAR
            else -> AncSetResponseStatus.REJECTED
        }
    }

    /**
     * Decodes `CMD_ANC_STATE (0x810C)` or `PUSH_ANC (0x0204 03)` payloads across 2-byte, 3-byte
     * (`[0x00, 0x01, mode]` or `[0x00, mode, subLevel]`), and 4-byte TLV (`[0x00, 0x01, 0x01, mode]`)
     * variants. Returns null when the status byte indicates error or payload is malformed.
     */
    fun parseAncModeResponse(payload: ByteArray, isPushEvent: Boolean = false): AncMode? {
        if (payload.size < 2) return null
        if (!isPushEvent && payload[0] != ERR_OK) return null
        if (isPushEvent && payload[0] != PUSH_ANC) return null

        val rawCode: Int = when {
            !isPushEvent && payload.size >= 4 &&
                payload[1] == 0x01.toByte() && payload[2] == 0x01.toByte() ->
                payload[3].toInt() and 0xFF
            !isPushEvent && payload.size == 3 &&
                (payload[1].toInt() and 0xFF) == 0x01 &&
                (payload[2].toInt() and 0xFF) in ANC_NON_OFF_WIRE_CODES ->
                payload[2].toInt() and 0xFF
            !isPushEvent && payload.size == 3 &&
                (payload[1].toInt() and 0xFF) == 0x01 &&
                (payload[2].toInt() and 0xFF) == 0x00 ->
                AncMode.OFF.wireCode
            else -> payload[1].toInt() and 0xFF
        }
        if (rawCode == 0x00) return AncMode.OFF
        return AncMode.entries.firstOrNull { it.wireCode == rawCode }
    }

    private val ANC_NON_OFF_WIRE_CODES = setOf(
        AncMode.TRANSPARENCY.wireCode,
        AncMode.LIGHT.wireCode,
        AncMode.DEEP.wireCode,
        AncMode.MODERATE.wireCode,
        AncMode.SMART.wireCode
    )
}
