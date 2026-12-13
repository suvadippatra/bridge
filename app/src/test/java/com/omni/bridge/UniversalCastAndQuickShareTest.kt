package com.omni.bridge

import com.omni.bridge.cast.CastStreamCipher
import com.omni.bridge.cast.CastTransportCrypto
import com.omni.bridge.cast.H264NalHelper
import com.omni.bridge.cast.MpegTsRtpPacketizer
import com.omni.bridge.clipboard.InstantDropManager
import com.omni.bridge.power.AndroidVersionCapabilityGate
import com.omni.bridge.power.PowerTaskGateMonitor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class UniversalCastAndQuickShareTest {

    @Test
    fun cleanNotificationFormatter_producesConsumerFriendlyTextWithoutDeveloperJargon() {
        val (readyTitle, readyBody) = HybridTransportService.formatCleanNotificationStatus(
            peerNames = emptyList(),
            hasWifiLink = false,
            hasBluetoothLink = false,
            isBackpackMode = false
        )
        assertEquals("Bridge · Ready", readyTitle)
        assertEquals("Waiting for nearby devices", readyBody)
        assertFalse(readyBody.contains("TCP:"))
        assertFalse(readyBody.contains("BT:"))

        val (singleTitle, singleBody) = HybridTransportService.formatCleanNotificationStatus(
            peerNames = listOf("Galaxy Tab S9"),
            hasWifiLink = false,
            hasBluetoothLink = true,
            isBackpackMode = false
        )
        assertEquals("Connected to Galaxy Tab S9", singleTitle)
        assertEquals("Bluetooth · Active", singleBody)

        val (wifiElevatedTitle, wifiElevatedBody) = HybridTransportService.formatCleanNotificationStatus(
            peerNames = listOf("Galaxy Tab S9"),
            hasWifiLink = true,
            hasBluetoothLink = true,
            isBackpackMode = false
        )
        assertEquals("Connected to Galaxy Tab S9", wifiElevatedTitle)
        assertEquals("Wi-Fi · Active", wifiElevatedBody)

        val (transferTitle, transferBody) = HybridTransportService.formatCleanNotificationStatus(
            peerNames = listOf("Pixel 9 Pro"),
            hasWifiLink = true,
            hasBluetoothLink = false,
            isBackpackMode = false,
            activeTransferFileName = "vacation.mp4",
            activeTransferPercent = 64
        )
        assertEquals("Connected to Pixel 9 Pro", transferTitle)
        assertEquals("Sharing vacation.mp4 (64%)", transferBody)
    }

    @Test
    fun clipboardAndQuickSharePackets_roundTripThroughPacketCodecAndVerifySha256() {
        val sampleText = "Bridge two-way clipboard test payload"
        val hash = InstantDropManager.sha256Hex(sampleText.toByteArray())
        val streamHash = InstantDropManager.computeStreamSha256(
            ByteArrayInputStream(sampleText.toByteArray())
        )
        assertEquals(hash, streamHash)

        val clipPacket: ControlPacket = ControlPacket.ClipboardSyncPacket(
            text = sampleText,
            sha256Hash = hash,
            sourceDeviceId = "node-host",
            sourceDeviceName = "Pixel 9"
        )
        val encodedClip = PacketCodec.encodePacket(clipPacket)
        val decodedClip = PacketCodec.decodePacket(encodedClip) as ControlPacket.ClipboardSyncPacket
        assertEquals(sampleText, decodedClip.text)
        assertEquals(hash, decodedClip.sha256Hash)

        val quickOffer: ControlPacket = ControlPacket.QuickShareOfferPacket(
            shareToken = "qs1234567890",
            fileName = "report.pdf",
            mimeType = "application/pdf",
            sizeBytes = 1048576L,
            sha256Hex = hash,
            downloadUrl = "http://192.168.43.1:45457/quick/qs1234567890",
            sourceDeviceId = "node-host",
            sourceDeviceName = "Pixel 9"
        )
        val encodedOffer = PacketCodec.encodePacket(quickOffer)
        val decodedOffer = PacketCodec.decodePacket(encodedOffer) as ControlPacket.QuickShareOfferPacket
        assertEquals("qs1234567890", decodedOffer.shareToken)
        assertEquals("report.pdf", decodedOffer.fileName)
        assertEquals(hash, decodedOffer.sha256Hex)
    }

    @Test
    fun castTransportCrypto_aes128CtrRoundTripsPayloadWithFrameIdIvDerivation() {
        val key = CastTransportCrypto.generateKeyMaterial()
        val ivMask = CastTransportCrypto.generateKeyMaterial()
        val originalNal = ByteArray(2048) { idx -> (idx * 31 + 7).toByte() }

        val encrypted = CastTransportCrypto.transformAes128Ctr(
            payload = originalNal,
            aesKey = key,
            baseIvMask = ivMask,
            frameId = 42L
        )
        assertFalse(originalNal.contentEquals(encrypted))

        val decrypted = CastTransportCrypto.transformAes128Ctr(
            payload = encrypted,
            aesKey = key,
            baseIvMask = ivMask,
            frameId = 42L
        )
        assertArrayEquals(originalNal, decrypted)
    }

    @Test
    fun miracastMpegTsRtpPacketizer_emitsExact1328ByteDatagramsAndExtractsPayload() {
        val fakeAnnexBNal = ByteArray(900) { idx -> (idx and 0x7F).toByte() }
        val (rtpPackets, nextSeq) = MpegTsRtpPacketizer.packetizeAnnexBToMiracastRtp(
            annexBFrame = fakeAnnexBNal,
            ptsUs = 33_333L,
            rtpSequenceStart = 100,
            continuityCounterStart = 0
        )
        assertTrue(rtpPackets.isNotEmpty())
        assertEquals(100 + rtpPackets.size, nextSeq)
        rtpPackets.forEach { pkt ->
            assertEquals(MpegTsRtpPacketizer.MIRACAST_RTP_PACKET_SIZE, pkt.size)
        }

        val depacketized = MpegTsRtpPacketizer.depacketizeMiracastRtpToPayload(rtpPackets.first())
        assertTrue(depacketized.isNotEmpty())
        assertArrayEquals(fakeAnnexBNal, depacketized.copyOfRange(0, fakeAnnexBNal.size))

        val rtspResp = MpegTsRtpPacketizer.buildRtspResponse(
            cseq = 3,
            extraHeaders = mapOf("Session" to "BRIDGEWFD01")
        )
        assertTrue(rtspResp.startsWith("RTSP/1.0 200 OK\r\nCSeq: 3\r\n"))
        assertTrue(rtspResp.contains("Session: BRIDGEWFD01"))
    }

    @Test
    fun powerTaskGateAndAndroid8To16CapabilityGate_evaluateCorrectly() {
        val normalState = PowerTaskGateMonitor.computeGateState(
            batteryPct = 78,
            isCharging = false,
            isSystemPowerSaveMode = false,
            autoGateEnabled = true
        )
        assertFalse(normalState.isLowBatteryGated)
        assertTrue(normalState.pausedBackgroundTasks.isEmpty())

        val lowBatteryState = PowerTaskGateMonitor.computeGateState(
            batteryPct = 15,
            isCharging = false,
            isSystemPowerSaveMode = false,
            autoGateEnabled = true
        )
        assertTrue(lowBatteryState.isLowBatteryGated)
        assertTrue(lowBatteryState.pausedBackgroundTasks.isNotEmpty())

        val chargingLowBatteryState = PowerTaskGateMonitor.computeGateState(
            batteryPct = 12,
            isCharging = true,
            isSystemPowerSaveMode = false,
            autoGateEnabled = true
        )
        assertFalse(chargingLowBatteryState.isLowBatteryGated)

        val sdk26Report = AndroidVersionCapabilityGate.evaluateForSdk(26)
        assertFalse(sdk26Report.supportsSystemAudioPlaybackCapture)
        assertTrue(sdk26Report.restrictedFeatureNotes.isNotEmpty())

        val sdk35Report = AndroidVersionCapabilityGate.evaluateForSdk(35)
        assertTrue(sdk35Report.supportsSystemAudioPlaybackCapture)
        assertTrue(sdk35Report.supportsVirtualDesktopPresentation)
        assertTrue(sdk35Report.requiresExplicitForegroundServiceTypes)
        assertTrue(sdk35Report.restrictedFeatureNotes.isEmpty())

        val sdk36Report = AndroidVersionCapabilityGate.evaluateForSdk(36)
        assertEquals("Android 16", sdk36Report.androidReleaseLabel)
        assertTrue(sdk36Report.restrictedFeatureNotes.isEmpty())
    }

    @Test
    fun h264NalHelper_extractSpsPps_handles3ByteAnd4ByteStartCodesWithoutTrailingZeroAndPrepends4BytePrefix() {
        val spsPayload = byteArrayOf(0x67, 0x42, 0x00.toByte(), 0x1E, 0x9A.toByte(), 0x74)
        val ppsPayload = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idrPayload = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21)

        // Mix 3-byte (00 00 01) and 4-byte (00 00 00 01) Annex-B start codes
        val annexB = byteArrayOf(0x00, 0x00, 0x01) + spsPayload +
            byteArrayOf(0x00, 0x00, 0x00, 0x01) + ppsPayload +
            byteArrayOf(0x00, 0x00, 0x01) + idrPayload

        val (sps, pps) = H264NalHelper.extractSpsPps(annexB)
        val expectedSps = byteArrayOf(0x00, 0x00, 0x00, 0x01) + spsPayload
        val expectedPps = byteArrayOf(0x00, 0x00, 0x00, 0x01) + ppsPayload

        assertArrayEquals(expectedSps, sps)
        assertArrayEquals(expectedPps, pps)
        // Verify no trailing 0x00 byte leaked from the next 4-byte start code
        assertEquals(expectedSps.size, sps!!.size)
        assertEquals(0x74.toByte(), sps.last())
    }

    @Test
    fun castStreamCipher_encryptsAndDecryptsRoundTripDeterministicallyPerFrameId() {
        val key = ByteArray(16) { (it + 1).toByte() }
        val ivMask = ByteArray(16) { (0xA0 + it).toByte() }
        val senderCipher = CastStreamCipher(key, ivMask)
        val receiverCipher = CastStreamCipher(key, ivMask)

        val plainFrame1 = "Bridge-H264-Frame-001".encodeToByteArray()
        val plainFrame2 = "Bridge-H264-Frame-002".encodeToByteArray()

        val encrypted1 = senderCipher.transform(plainFrame1, frameId = 101L)
        assertFalse(encrypted1.contentEquals(plainFrame1))
        val decrypted1 = receiverCipher.transform(encrypted1, frameId = 101L)
        assertArrayEquals(plainFrame1, decrypted1)

        // Different frameId must produce different keystream
        val encrypted2 = senderCipher.transform(plainFrame2, frameId = 102L)
        assertArrayEquals(plainFrame2, receiverCipher.transform(encrypted2, frameId = 102L))
        // Empty payload returns empty unchanged
        assertEquals(0, senderCipher.transform(ByteArray(0), frameId = 103L).size)
    }
}
