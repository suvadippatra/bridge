package com.omni.bridge

import com.omni.bridge.audio.SynchronizedMediaPlayerController
import com.omni.bridge.transport.TempBroadcastPasscodeVerifier
import com.omni.bridge.transport.TempNearbyUiState
import com.omni.bridge.transport.TempPrivacySandbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TempNearbyAndSyncPlayTest {

    @Test
    fun `temp nearby state defaults to battery-safe OFF for both broadcast and receive`() {
        val state = TempNearbyUiState()
        assertFalse(state.isBroadcasting)
        assertFalse(state.isReceiving)
        assertNull(state.activeGuestSession)
        assertTrue(state.discoveredBroadcasts.isEmpty())
    }

    @Test
    fun `passcode verifier validates salted SHA-256 digests and rejects wrong or empty codes`() {
        val salt = TempBroadcastPasscodeVerifier.generateSaltHex()
        assertEquals(16, salt.length)
        val digest = TempBroadcastPasscodeVerifier.computeDigestHex(salt, "4821")

        assertTrue(TempBroadcastPasscodeVerifier.verify("4821", salt, digest))
        assertTrue(TempBroadcastPasscodeVerifier.verify(" 4821 ", salt, digest))
        assertFalse(TempBroadcastPasscodeVerifier.verify("0000", salt, digest))
        assertFalse(TempBroadcastPasscodeVerifier.verify("", salt, digest))
        // Open broadcast (blank expected digest) accepts empty passcode
        assertTrue(TempBroadcastPasscodeVerifier.verify("", "", ""))
    }

    @Test
    fun `temp privacy sandbox allows studio and quick share packets while blocking calls sms and contacts`() {
        assertTrue(
            TempPrivacySandbox.isPacketAllowedForTempGuest(
                ControlPacket.ClockPingPong(t1 = 100L, t2 = 110L, t3 = 112L, t4 = 120L)
            )
        )
        assertTrue(
            TempPrivacySandbox.isPacketAllowedForTempGuest(
                ControlPacket.MediaSyncCommand(
                    action = MediaSyncAction.PLAY,
                    executeAtSyncedTimeMs = 5000L,
                    mediaPositionMs = 1000L
                )
            )
        )
        assertTrue(
            TempPrivacySandbox.isPacketAllowedForTempGuest(
                ControlPacket.StudioSpeakerConfigCommand(
                    peerId = "peer-1",
                    volume = 0.8f,
                    position = SpeakerPosition.LEFT
                )
            )
        )
        assertTrue(
            TempPrivacySandbox.isPacketAllowedForTempGuest(
                ControlPacket.QuickShareOfferPacket(
                    shareToken = "qs-1",
                    fileName = "notes.pdf",
                    mimeType = "application/pdf",
                    sizeBytes = 1024L,
                    downloadUrl = "http://192.168.1.5:45457/drop/qs-1",
                    sourceDeviceId = "host-1",
                    sourceDeviceName = "Phone"
                )
            )
        )

        // Private personal data packets MUST be strictly blocked for Temp Guests
        assertFalse(
            TempPrivacySandbox.isPacketAllowedForTempGuest(
                ControlPacket.CallEventPacket(
                    state = CallSyncState.RINGING,
                    phoneNumber = "+15551234",
                    contactName = "Private Contact"
                )
            )
        )
        assertFalse(
            TempPrivacySandbox.isPacketAllowedForTempGuest(
                ControlPacket.CallActionCommand(
                    cmd = CallActionType.ANSWER,
                    dialNumber = null,
                    audioRoute = AudioRouteTarget.BRIDGE_AUDIO_RELAY
                )
            )
        )
        assertFalse(
            TempPrivacySandbox.isPacketAllowedForTempGuest(
                ControlPacket.SmsSyncPacket(
                    threads = emptyList(),
                    incomingOtp = OtpMessagePayload("123456", "Bank", "Code 123456", 1000L)
                )
            )
        )
        assertFalse(
            TempPrivacySandbox.isPacketAllowedForTempGuest(
                ControlPacket.ClipboardSyncPacket(
                    sourceDeviceId = "host-1",
                    text = "secret clipboard"
                )
            )
        )
    }

    @Test
    fun `sync play drift correction uses smooth micro-rate for 20 to 150ms and hard seek above 150ms`() {
        assertEquals(
            SynchronizedMediaPlayerController.DriftCorrectionMode.IN_SYNC,
            SynchronizedMediaPlayerController.resolveDriftCorrectionMode(0L)
        )
        assertEquals(
            SynchronizedMediaPlayerController.DriftCorrectionMode.IN_SYNC,
            SynchronizedMediaPlayerController.resolveDriftCorrectionMode(19L)
        )
        assertEquals(
            SynchronizedMediaPlayerController.DriftCorrectionMode.IN_SYNC,
            SynchronizedMediaPlayerController.resolveDriftCorrectionMode(-15L)
        )
        assertEquals(
            SynchronizedMediaPlayerController.DriftCorrectionMode.MICRO_RATE,
            SynchronizedMediaPlayerController.resolveDriftCorrectionMode(20L)
        )
        assertEquals(
            SynchronizedMediaPlayerController.DriftCorrectionMode.MICRO_RATE,
            SynchronizedMediaPlayerController.resolveDriftCorrectionMode(-120L)
        )
        assertEquals(
            SynchronizedMediaPlayerController.DriftCorrectionMode.MICRO_RATE,
            SynchronizedMediaPlayerController.resolveDriftCorrectionMode(150L)
        )
        assertEquals(
            SynchronizedMediaPlayerController.DriftCorrectionMode.HARD_SEEK,
            SynchronizedMediaPlayerController.resolveDriftCorrectionMode(151L)
        )
        assertEquals(
            SynchronizedMediaPlayerController.DriftCorrectionMode.HARD_SEEK,
            SynchronizedMediaPlayerController.resolveDriftCorrectionMode(-400L)
        )
    }

    @Test
    fun `temp nearby relay rejects sensitive packets and validates temp stream grants`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        val engine = com.omni.bridge.transport.TempNearbyBroadcastEngine(
            context = context,
            scope = scope,
            localDeviceId = "guest-dev",
            localDeviceNameProvider = { "Guest" },
            localIpv4Provider = { "192.168.1.50" }
        )
        assertFalse(engine.isValidTempStreamGrant("anything"))

        val allowedSignalJson = PacketCodec.json.encodeToString(
            com.omni.bridge.transport.TempGuestControlSignal.serializer(),
            com.omni.bridge.transport.TempGuestControlSignal(
                type = com.omni.bridge.transport.TempGuestControlSignal.TYPE_RELAY,
                sessionId = "temp-1",
                senderDeviceId = "host-1",
                packetPayloadJson = PacketCodec.encodePacket(
                    ControlPacket.MediaSyncCommand(
                        action = MediaSyncAction.PLAY,
                        executeAtSyncedTimeMs = 1234L,
                        mediaPositionMs = 200L
                    )
                )
            )
        )
        val decodedAllowed = engine.handleIncomingTempRelayEnvelopeForTest("host-1", allowedSignalJson)
        assertTrue(decodedAllowed is ControlPacket.MediaSyncCommand)

        val blockedSignalJson = PacketCodec.json.encodeToString(
            com.omni.bridge.transport.TempGuestControlSignal.serializer(),
            com.omni.bridge.transport.TempGuestControlSignal(
                type = com.omni.bridge.transport.TempGuestControlSignal.TYPE_RELAY,
                sessionId = "temp-1",
                senderDeviceId = "host-1",
                packetPayloadJson = PacketCodec.encodePacket(
                    ControlPacket.CallEventPacket(
                        state = CallSyncState.RINGING,
                        phoneNumber = "+15550000",
                        contactName = "Secret"
                    )
                )
            )
        )
        assertNull(engine.handleIncomingTempRelayEnvelopeForTest("host-1", blockedSignalJson))
        assertNull(engine.handleIncomingTempRelayEnvelopeForTest("other-host", allowedSignalJson))
        engine.stopAll()
    }
}
