package com.omni.bridge

import com.omni.bridge.power.AndroidVersionCapabilityGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityNegotiationTest {

    @Test
    fun `AndroidVersionCapabilityGate gates L2CAP, NAN, and clipboard read at API 29+`() {
        val api28 = AndroidVersionCapabilityGate.evaluateForSdk(28)
        assertFalse(api28.supportsSystemAudioCapture)
        assertFalse(api28.supportsBleL2capCoc)
        assertFalse(api28.supportsWifiAwareNan)
        assertFalse(api28.blocksBackgroundClipboardRead)
        assertFalse(api28.supportsSoftApConfig)

        val api29 = AndroidVersionCapabilityGate.evaluateForSdk(29)
        assertTrue(api29.supportsSystemAudioCapture)
        assertTrue(api29.supportsBleL2capCoc)
        assertTrue(api29.supportsWifiAwareNan)
        assertTrue(api29.blocksBackgroundClipboardRead)
        assertFalse(api29.supportsSoftApConfig)
    }

    @Test
    fun `AndroidVersionCapabilityGate gates API 30 through 36+ platform capabilities`() {
        val api30 = AndroidVersionCapabilityGate.evaluateForSdk(30)
        assertTrue(api30.supportsSoftApConfig)
        assertFalse(api30.usesAudioCommunicationDevice)

        val api31 = AndroidVersionCapabilityGate.evaluateForSdk(31)
        assertTrue(api31.usesAudioCommunicationDevice)
        assertFalse(api31.requiresProjectionReconsentPerSession)

        val api34 = AndroidVersionCapabilityGate.evaluateForSdk(34)
        assertTrue(api34.requiresProjectionReconsentPerSession)
        assertFalse(api34.usesEnforcedEdgeToEdge)

        val api35 = AndroidVersionCapabilityGate.evaluateForSdk(35)
        assertTrue(api35.usesEnforcedEdgeToEdge)
        assertFalse(api35.supportsPredictiveBack)

        val api36 = AndroidVersionCapabilityGate.evaluateForSdk(36)
        assertTrue(api36.supportsPredictiveBack)
    }

    @Test
    fun `NegotiatedSessionProfile intersect enforces API 26-28 system audio, 5GHz, and L2CAP gating`() {
        val api28Gate = AndroidVersionCapabilityGate.evaluateForSdk(28)
        val api35Gate = AndroidVersionCapabilityGate.evaluateForSdk(35)

        val api28HostMatrix = ControlPacket.CapabilityMatrixPacket(
            senderDeviceId = "node-api28-host",
            osFlags = OsCompromiseFlags(androidSdkVersion = 28, batteryPct = 80),
            transportFlags = TransportCapabilityFlags(
                supportsLanTcp = true,
                supportsWifiDirect = true,
                supports5Ghz = false,
                supportsBleL2cap = api28Gate.supportsBleL2capCoc,
                supportsClassicRfcomm = true
            ),
            mediaCommsFlags = MediaCommsCapabilityFlags(
                supportsSystemAudioCapture = api28Gate.supportsSystemAudioCapture,
                supportsLiveMic = true,
                supportsBtAudioStream = true,
                supportsFileTransfer = true
            )
        )

        val api35ClientMatrix = ControlPacket.CapabilityMatrixPacket(
            senderDeviceId = "node-api35-client",
            osFlags = OsCompromiseFlags(androidSdkVersion = 35, batteryPct = 75),
            transportFlags = TransportCapabilityFlags(
                supportsLanTcp = true,
                supportsWifiDirect = true,
                supports5Ghz = true,
                supportsBleL2cap = api35Gate.supportsBleL2capCoc,
                supportsClassicRfcomm = true
            ),
            mediaCommsFlags = MediaCommsCapabilityFlags(
                supportsSystemAudioCapture = api35Gate.supportsSystemAudioCapture,
                supportsLiveMic = true,
                supportsBtAudioStream = true,
                supportsFileTransfer = true
            )
        )

        // Client perspective (local = API 35, remote = API 28 Host)
        val clientProfile = NegotiatedSessionProfile.intersect(
            local = api35ClientMatrix,
            remote = api28HostMatrix
        )
        assertFalse(clientProfile.canReceiveRemoteSystemAudio)
        assertTrue(clientProfile.canSendLocalSystemAudio)
        assertFalse(clientProfile.use5Ghz)
        assertFalse(clientProfile.useBleL2cap)
        assertTrue(clientProfile.useLanTcp)
        assertTrue(clientProfile.useClassicRfcomm)
        assertFalse(clientProfile.isEcoThrottled)

        // Host perspective (local = API 28 Host, remote = API 35 Client)
        val hostProfile = NegotiatedSessionProfile.intersect(
            local = api28HostMatrix,
            remote = api35ClientMatrix
        )
        assertFalse(hostProfile.canSendLocalSystemAudio)
        assertTrue(hostProfile.canReceiveRemoteSystemAudio)
        assertFalse(hostProfile.use5Ghz)
        assertFalse(hostProfile.useBleL2cap)

        // Dual API 35 with 5GHz and ultra-low battery -> 5GHz & L2CAP enabled, eco throttled
        val api35LowBattery = api35ClientMatrix.copy(
            osFlags = api35ClientMatrix.osFlags.copy(batteryPct = 8)
        )
        val dualApi35Profile = NegotiatedSessionProfile.intersect(
            local = api35ClientMatrix,
            remote = api35LowBattery
        )
        assertTrue(dualApi35Profile.use5Ghz)
        assertTrue(dualApi35Profile.useBleL2cap)
        assertTrue(dualApi35Profile.isEcoThrottled)
    }
}
