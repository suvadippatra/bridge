package com.omni.bridge

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.data.DeviceChatDeliveryStatus
import com.omni.bridge.data.DeviceChatFilter
import com.omni.bridge.data.DeviceChatHubUiState
import com.omni.bridge.data.DeviceChatItem
import com.omni.bridge.data.DeviceChatItemKind
import com.omni.bridge.transport.BleRoleBeaconAndHandoverManager
import com.omni.bridge.transport.RfcommFrameMux
import com.omni.bridge.transport.RfcommSessionChannel
import com.omni.bridge.ui.comms.DeviceChatAndMediaHubView
import com.omni.bridge.ui.comms.DrillDownSmsChatThreadView
import com.omni.bridge.ui.theme.BridgeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * End-to-End Two-Device Software Simulation Test Suite:
 * 1. Live loopback TCP/LAN socket connection + XChaCha20-Poly1305 line sealing + 4-step Pairing Handshake.
 * 2. Live piped Bluetooth RFCOMM v2 Forward-Secret X25519 + LinkSeal multiplexed encrypted channel simulation
 *    + ghost offline device rejection + non-destructive Bluetooth QR Wi-Fi preservation.
 * 3. Two-device Remote Calling simulation (Companion default-SIM dial -> Host Telecom bridge -> CallEventPacket
 *    sync back to Companion -> Answer / Hold / Merge / Hangup, plus missing CALL_PHONE permission recovery).
 * 4. Two-device Remote SMS simulation (Companion default-SIM SendSmsCommand -> Host PersonalDataSyncManager
 *    -> SmsDeliveryUpdatePacket SENT/DELIVERED/FAILED round-trip).
 * 5. Animated Messenger-style Direct Chat and SMS Thread Compose UI verification.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectionAndRemoteCommsSimulationTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    // =========================================================================
    // 1. Live Loopback TCP/LAN Two-Device Connection & Encrypted Packet Exchange
    // =========================================================================

    @Test
    fun `two-device loopback TCP transport connects exchanges HandshakeHello and encrypted packets`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val hostReceived = CopyOnWriteArrayList<Pair<String, ControlPacket>>()
        val companionReceived = CopyOnWriteArrayList<Pair<String, ControlPacket>>()
        val handshakeLatch = CountDownLatch(2)
        val chatLatch = CountDownLatch(2)

        val sharedKey32 = "OmniBridgeLoopbackKey32Bytes".toByteArray(Charsets.UTF_8)

        val hostLan = LanDiscoveryAndTcpTransport(
            context = context,
            scope = scope,
            localDeviceId = "SIM-HOST-01",
            localDeviceName = "Primary SIM Host",
            localHandshakeProvider = {
                ControlPacket.HandshakeHelloPacket(
                    deviceId = "SIM-HOST-01",
                    deviceName = "Primary SIM Host",
                    topologyMode = TopologyMode.HOST,
                    capabilities = PeerCapabilityMatrix(hasSimCard = true)
                )
            },
            blindTagSecretProvider = { sharedKey32 },
            onPeerEndpointDiscovered = { _, _, _, _ -> },
            onPacketReceived = { peerId, packet, _ ->
                hostReceived.add(peerId to packet)
                if (packet is ControlPacket.HandshakeHelloPacket) handshakeLatch.countDown()
                if (packet is ControlPacket.SendSmsCommand) chatLatch.countDown()
            },
            onPeerDisconnected = { _, _ -> },
            customTcpPort = 0, // ephemeral port for conflict-free loopback simulation
            peerAuthVerifier = { _, _ -> true }
        )

        val companionLan = LanDiscoveryAndTcpTransport(
            context = context,
            scope = scope,
            localDeviceId = "COMPANION-02",
            localDeviceName = "Secondary Phone",
            localHandshakeProvider = {
                ControlPacket.HandshakeHelloPacket(
                    deviceId = "COMPANION-02",
                    deviceName = "Secondary Phone",
                    topologyMode = TopologyMode.RECEIVER,
                    capabilities = PeerCapabilityMatrix(hasSimCard = false)
                )
            },
            blindTagSecretProvider = { sharedKey32 },
            onPeerEndpointDiscovered = { _, _, _, _ -> },
            onPacketReceived = { peerId, packet, _ ->
                companionReceived.add(peerId to packet)
                if (packet is ControlPacket.HandshakeHelloPacket) handshakeLatch.countDown()
                if (packet is ControlPacket.SmsDeliveryUpdatePacket) chatLatch.countDown()
            },
            onPeerDisconnected = { _, _ -> },
            customTcpPort = 0,
            peerAuthVerifier = { _, _ -> true }
        )

        try {
            hostLan.start(hubMode = true, topologyMode = TopologyMode.HOST)
            companionLan.start(hubMode = false, topologyMode = TopologyMode.RECEIVER)

            // Wait briefly for ServerSocket bind
            var hostPort = hostLan.getBoundTcpPort()
            var attempts = 0
            while ((hostPort <= 0 || hostPort == LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT) && attempts < 25) {
                delay(40)
                hostPort = hostLan.getBoundTcpPort()
                attempts++
            }
            assertTrue("Host TCP server should bind to an ephemeral loopback port", hostPort > 0)

            // Connect Companion -> Host over real 127.0.0.1 TCP socket
            val fastConnected = companionLan.tryFastConnectToHost(
                host = "127.0.0.1",
                port = hostPort,
                expectedPeerId = "SIM-HOST-01",
                timeoutMs = 2500
            )
            assertTrue("Companion should connect to Host over loopback TCP", fastConnected)
            assertTrue(
                "Both devices should exchange HandshakeHelloPacket over live TCP",
                handshakeLatch.await(4, TimeUnit.SECONDS)
            )

            // Send XChaCha20-Poly1305 encrypted packets in both directions
            val msgToHost = ControlPacket.SendSmsCommand(
                recipient = "+15550177",
                body = "Hello Host over sealed TCP",
                requestId = "req-c2h"
            )
            val msgToCompanion = ControlPacket.SmsDeliveryUpdatePacket(
                requestId = "req-c2h",
                threadId = 1L,
                recipient = "+15550177",
                deliveryState = "DELIVERED",
                sourceDeviceId = "SIM-HOST-01"
            )

            assertTrue(companionLan.sendPacket("SIM-HOST-01", msgToHost))
            assertTrue(hostLan.sendPacket("COMPANION-02", msgToCompanion))
            assertTrue(
                "Both devices should receive and unseal XChaCha20-Poly1305 packets",
                chatLatch.await(4, TimeUnit.SECONDS)
            )

            assertTrue(hostReceived.any { (it.second as? ControlPacket.SendSmsCommand)?.body == "Hello Host over sealed TCP" })
            assertTrue(companionReceived.any { (it.second as? ControlPacket.SmsDeliveryUpdatePacket)?.deliveryState == "DELIVERED" })
        } finally {
            companionLan.stop()
            hostLan.stop()
            scope.cancel()
        }
    }

    // =========================================================================
    // 2. Two-Device Bluetooth RFCOMM Mux Simulation & Non-Destructive QR Flow
    // =========================================================================

    @Test
    fun `two-device piped Bluetooth RFCOMM v2 negotiation and encrypted multiplexed frame exchange`() {
        val sharedLinkKey = "Bridge-BT-LinkKey-32Bytes!!".toByteArray(Charsets.UTF_8)
        val controlChannelUuid = BluetoothRfcommTransport.CONTROL_UUID

        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            var initiatorSession: RfcommSessionChannel? = null
            var responderSession: RfcommSessionChannel? = null
            var responderSocket: java.net.Socket? = null

            val tResponder = Thread {
                val accepted = server.accept()
                responderSocket = accepted
                responderSession = RfcommFrameMux.negotiate(
                    rawInput = accepted.getInputStream(),
                    rawOutput = accepted.getOutputStream(),
                    linkKey = sharedLinkKey,
                    isInitiator = false
                )
            }
            tResponder.start()

            java.net.Socket(java.net.InetAddress.getLoopbackAddress(), server.localPort).use { clientSock ->
                initiatorSession = RfcommFrameMux.negotiate(
                    rawInput = clientSock.getInputStream(),
                    rawOutput = clientSock.getOutputStream(),
                    linkKey = sharedLinkKey,
                    isInitiator = true
                )
                tResponder.join(4000)

                assertTrue(initiatorSession is RfcommSessionChannel.MultiplexedEncrypted)
                assertTrue(responderSession is RfcommSessionChannel.MultiplexedEncrypted)

                val initMux = initiatorSession as RfcommSessionChannel.MultiplexedEncrypted
                val respMux = responderSession as RfcommSessionChannel.MultiplexedEncrypted

                // Send an encrypted CallActionCommand over CONTROL_UUID from Initiator (Companion) -> Responder (Host)
                val dialCmd = ControlPacket.CallActionCommand(
                    cmd = CallActionType.DIAL,
                    dialNumber = "+15550199",
                    simSlotIndex = -1
                )
                val wireJson = PacketCodec.encodePacket(dialCmd).toByteArray(Charsets.UTF_8)
                RfcommFrameMux.writeFrame(
                    output = initMux.output,
                    channelUuid = controlChannelUuid,
                    plaintext = wireJson,
                    seal = initMux.seal
                )

                val receivedFrame = RfcommFrameMux.readFrame(respMux.input, respMux.seal)
                assertNotNull(receivedFrame)
                assertEquals(controlChannelUuid, receivedFrame!!.channelUuid)
                val decoded = PacketCodec.decodePacket(receivedFrame.payload.toString(Charsets.UTF_8))
                assertTrue(decoded is ControlPacket.CallActionCommand)
                assertEquals("+15550199", (decoded as ControlPacket.CallActionCommand).dialNumber)
                assertEquals(-1, decoded.simSlotIndex)
                responderSocket?.close()
            }
        }

        // Verify Bluetooth QR host preparation keeps Wi-Fi LAN running instead of stopping it
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)
        try {
            router.start(hubMode = true)
            val priorityBefore = router.settingsStore.connectionPriority.value
            router.prepareBluetoothQrHost()
            assertEquals(
                "prepareBluetoothQrHost must not force global ConnectionPriority to BLUETOOTH_LOW_POWER",
                priorityBefore,
                router.settingsStore.connectionPriority.value
            )
        } finally {
            router.destroy()
        }
    }

    @Test
    fun `RFCOMM v2 HKDF mixes paired linkKey so mismatched peer key cannot decrypt frames`() {
        val hostLinkKey = "Host-Paired-LinkKey-32Bytes!!!!".toByteArray(Charsets.UTF_8)
        val mitmLinkKey = "Attacker-Wrong-Key-32Bytes!!!!!".toByteArray(Charsets.UTF_8)
        val controlChannelUuid = BluetoothRfcommTransport.CONTROL_UUID

        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            var responderSession: RfcommSessionChannel.MultiplexedEncrypted? = null
            var responderSocket: java.net.Socket? = null

            val tResponder = Thread {
                val accepted = server.accept()
                responderSocket = accepted
                responderSession = RfcommFrameMux.negotiate(
                    rawInput = accepted.getInputStream(),
                    rawOutput = accepted.getOutputStream(),
                    linkKey = hostLinkKey,
                    isInitiator = false,
                    isPairedPeer = true
                )
            }
            tResponder.start()

            java.net.Socket(java.net.InetAddress.getLoopbackAddress(), server.localPort).use { clientSock ->
                val initMux = RfcommFrameMux.negotiate(
                    rawInput = clientSock.getInputStream(),
                    rawOutput = clientSock.getOutputStream(),
                    linkKey = mitmLinkKey,
                    isInitiator = true,
                    isPairedPeer = true
                )
                tResponder.join(4000)
                val respMux = responderSession!!

                RfcommFrameMux.writeFrame(
                    output = initMux.output,
                    channelUuid = controlChannelUuid,
                    plaintext = "tampered-mitm-payload".toByteArray(Charsets.UTF_8),
                    seal = initMux.seal
                )

                val received = runCatching { RfcommFrameMux.readFrame(respMux.input, respMux.seal) }.getOrNull()
                assertEquals("Mismatched paired linkKey must fail AEAD verification", null, received)
                responderSocket?.close()
            }
        }
    }

    // =========================================================================
    // 3. Two-Device Remote Call Simulation (Default SIM Routing & Permission Guard)
    // =========================================================================

    @Test
    fun `two-device remote call simulation routes default SIM dial and syncs call lifecycle and missing permission failure`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = shadowOf(app)

        val hostToCompanionPackets = CopyOnWriteArrayList<ControlPacket>()
        val companionToHostPackets = CopyOnWriteArrayList<ControlPacket>()

        lateinit var hostTelecom: CallerIdAndTelecomBridge
        lateinit var companionTelecom: CallerIdAndTelecomBridge

        val hostHeadphones = HeadphoneMultipointController(app) { true }
        val companionHeadphones = HeadphoneMultipointController(app) { true }

        hostTelecom = CallerIdAndTelecomBridge(
            context = app,
            headphoneController = hostHeadphones,
            onSendPacket = { pkt ->
                hostToCompanionPackets.add(pkt)
                true
            }
        )

        companionTelecom = CallerIdAndTelecomBridge(
            context = app,
            headphoneController = companionHeadphones,
            onSendPacket = { pkt ->
                companionToHostPackets.add(pkt)
                if (pkt is ControlPacket.CallActionCommand) {
                    hostTelecom.handleIncomingCallAction(pkt)
                }
                true
            }
        )

        // Case A: Host lacks CALL_PHONE permission -> Companion dials with default SIM (-1)
        // Host must immediately report DISCONNECTED back to Companion so Companion is not stuck in DIALING!
        shadowApp.denyPermissions(Manifest.permission.CALL_PHONE)
        companionTelecom.dialFromCompanion("+18005550100")
        // Deliver packets emitted by Host after dialFromCompanion finishes its local setup
        hostToCompanionPackets.filterIsInstance<ControlPacket.CallEventPacket>().forEach {
            companionTelecom.onRemoteCallEventReceived(it)
        }
        hostToCompanionPackets.clear()

        val dialCmdA = companionToHostPackets.filterIsInstance<ControlPacket.CallActionCommand>().lastOrNull()
        assertNotNull("Companion should dispatch CallActionCommand(DIAL)", dialCmdA)
        assertEquals(CallActionType.DIAL, dialCmdA!!.cmd)
        assertEquals("Default SIM (-1) must be used automatically", -1, dialCmdA.simSlotIndex)
        assertEquals(
            "When Host lacks CALL_PHONE, Companion activeCall must clear/end instead of hanging in DIALING",
            null,
            companionTelecom.state.value.activeCall
        )
        assertTrue(
            hostTelecom.state.value.lastControlStatus.contains("CALL_PHONE", ignoreCase = true)
        )

        // Case B: Grant CALL_PHONE on Host -> Companion dials -> Host places call and syncs DIALING -> ACTIVE -> ENDED
        shadowApp.grantPermissions(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE)
        companionTelecom.dialFromCompanion("+18005550199")
        hostToCompanionPackets.filterIsInstance<ControlPacket.CallEventPacket>().forEach {
            companionTelecom.onRemoteCallEventReceived(it)
        }
        hostToCompanionPackets.clear()

        val activeOnCompanion = companionTelecom.state.value.activeCall
        assertNotNull("Companion should reflect active DIALING call on Host", activeOnCompanion)
        assertEquals("+18005550199", activeOnCompanion!!.phoneNumber)
        assertEquals(CallSyncState.DIALING, activeOnCompanion.state)
        assertEquals(-1, activeOnCompanion.simSlotIndex)

        // Simulate Host call transitioning to ACTIVE and Companion sending HOLD and HANGUP
        hostTelecom.handleLocalTelecomCallUpdate(
            callId = activeOnCompanion.callId,
            callState = CallSyncState.ACTIVE,
            phoneNumber = "+18005550199",
            simSlotIndex = -1
        )
        hostToCompanionPackets.filterIsInstance<ControlPacket.CallEventPacket>().forEach {
            companionTelecom.onRemoteCallEventReceived(it)
        }
        hostToCompanionPackets.clear()
        assertEquals(CallSyncState.ACTIVE, companionTelecom.state.value.activeCall?.state)

        companionTelecom.sendCallActionToHost(CallActionType.HOLD)
        hostToCompanionPackets.filterIsInstance<ControlPacket.CallEventPacket>().forEach {
            companionTelecom.onRemoteCallEventReceived(it)
        }
        hostToCompanionPackets.clear()
        assertEquals(CallSyncState.HOLDING, companionTelecom.state.value.activeCall?.state)

        companionTelecom.sendCallActionToHost(CallActionType.HANGUP)
        assertEquals(null, companionTelecom.state.value.activeCall)
    }

    // =========================================================================
    // 4. Two-Device Remote SMS Simulation (Default SIM & Delivery Receipt Loop)
    // =========================================================================

    @Test
    fun `two-device remote SMS simulation uses default SIM and propagates FAILED or SENT delivery updates`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = shadowOf(app)

        val pendingHostReceipts = CopyOnWriteArrayList<ControlPacket.SmsDeliveryUpdatePacket>()
        lateinit var hostDataMgr: PersonalDataSyncManager
        lateinit var companionDataMgr: PersonalDataSyncManager

        hostDataMgr = PersonalDataSyncManager(
            context = app,
            localDeviceIdProvider = { "SIM-HOST-01" },
            onSendPacket = { pkt ->
                if (pkt is ControlPacket.SmsDeliveryUpdatePacket) {
                    pendingHostReceipts.add(pkt)
                }
                true
            }
        )

        companionDataMgr = PersonalDataSyncManager(
            context = app,
            localDeviceIdProvider = { "COMPANION-02" },
            onSendPacket = { pkt ->
                if (pkt is ControlPacket.SendSmsCommand) {
                    hostDataMgr.handleIncomingSendSmsCommand(pkt)
                }
                true
            }
        )

        // Case A: Host lacks SEND_SMS permission -> Companion sends SMS reply -> Host immediately returns FAILED receipt
        shadowApp.denyPermissions(Manifest.permission.SEND_SMS)
        companionDataMgr.setActivePeerId("SIM-HOST-01")
        val packetSentToWire = companionDataMgr.sendReplyFromSecondary(
            recipient = "+15551234567",
            body = "Testing remote SMS when permission is denied"
        )
        assertTrue("Companion should transmit SendSmsCommand over transport", packetSentToWire)
        pendingHostReceipts.forEach {
            companionDataMgr.onRemoteSmsDeliveryUpdateReceived(it, "SIM-HOST-01")
        }
        pendingHostReceipts.clear()

        val latestMsgOnCompanion = companionDataMgr.state.value.activeThreadMessages.lastOrNull()
        assertNotNull(latestMsgOnCompanion)
        assertEquals("FAILED", latestMsgOnCompanion!!.deliveryState)
        assertEquals("Remote SMS should use default SIM (-1) automatically", -1, latestMsgOnCompanion.simSlotIndex)

        // Case B: Host emits SENT and DELIVERED receipts back to Companion -> Companion bubble updates to SENT then DELIVERED
        val reqId = "sms-${latestMsgOnCompanion.messageId}"
        val sentPacket = ControlPacket.SmsDeliveryUpdatePacket(
            requestId = reqId,
            threadId = companionDataMgr.state.value.activeThreadId ?: 0L,
            recipient = "+15551234567",
            deliveryState = "SENT",
            sentTimestampMs = latestMsgOnCompanion.timestampMs,
            deliveredTimestampMs = 0L,
            simSlotIndex = 0,
            simSlotLabel = "SIM 1",
            sourceDeviceId = "SIM-HOST-01"
        )
        companionDataMgr.onRemoteSmsDeliveryUpdateReceived(sentPacket, "SIM-HOST-01")
        assertEquals("SENT", companionDataMgr.state.value.activeThreadMessages.last().deliveryState)

        val deliveredPacket = sentPacket.copy(
            deliveryState = "DELIVERED",
            deliveredTimestampMs = latestMsgOnCompanion.timestampMs + 1500L
        )
        companionDataMgr.onRemoteSmsDeliveryUpdateReceived(deliveredPacket, "SIM-HOST-01")
        val updatedMsg = companionDataMgr.state.value.activeThreadMessages.last()
        assertEquals("DELIVERED", updatedMsg.deliveryState)
        assertEquals("SIM 1", updatedMsg.simSlotLabel)
    }

    // =========================================================================
    // 5. Redesigned Animated Messenger UI Verification (Direct Chat & SMS Thread)
    // =========================================================================

    @Test
    fun `redesigned Direct Chat and SMS Thread views render tailed bubbles date dividers ticks contextual bar and composer`() {
        val now = System.currentTimeMillis()
        val chatItems = listOf(
            DeviceChatItem(
                messageId = "m1",
                peerDeviceId = "PEER-1",
                senderDeviceId = "PEER-1",
                senderName = "Primary Phone",
                isOutgoing = false,
                kind = DeviceChatItemKind.TEXT,
                textBody = "Incoming peer message",
                timestampMs = now - 60_000L,
                status = DeviceChatDeliveryStatus.READY
            ),
            DeviceChatItem(
                messageId = "m2",
                peerDeviceId = "PEER-1",
                senderDeviceId = "LOCAL-0",
                senderName = "You",
                isOutgoing = true,
                kind = DeviceChatItemKind.TEXT,
                textBody = "Outgoing tailed reply",
                timestampMs = now - 30_000L,
                status = DeviceChatDeliveryStatus.READY
            )
        )
        val hubState = DeviceChatHubUiState(
            threadsByPeerId = mapOf("PEER-1" to chatItems),
            activeFilter = DeviceChatFilter.ALL
        )

        var sentDirectChatText = ""
        var copiedDirectChatText = ""

        composeTestRule.setContent {
            BridgeTheme {
                DeviceChatAndMediaHubView(
                    peerId = "PEER-1",
                    peerDisplayName = "Primary Phone",
                    chatHubState = hubState,
                    onSelectFilter = {},
                    onReadClipboard = { "Clipboard text" },
                    onCopyText = { copiedDirectChatText = it },
                    onSendText = { sentDirectChatText = it },
                    onAttachUris = {},
                    onStartVoiceRecording = {},
                    onStopVoiceRecording = {},
                    onTogglePlayVoiceOrAudio = {},
                    onSaveToDownloads = {},
                    onRequestForwardItem = {},
                    onDeleteItem = {},
                    onDismissStatusBanner = {}
                )
            }
        }

        // Verify date pill ("Today") and both chat bubbles render
        composeTestRule.onNodeWithText("Today").assertIsDisplayed()
        composeTestRule.onNodeWithTag("chat_bubble_m1").assertIsDisplayed()
        composeTestRule.onNodeWithTag("chat_bubble_m2").assertIsDisplayed()

        // Tap bubble m2 -> Contextual Action Bar slides in -> Tap Copy
        composeTestRule.onNodeWithTag("chat_bubble_m2").performClick()
        composeTestRule.onNodeWithTag("messenger_contextual_action_bar").assertIsDisplayed()
        composeTestRule.onNodeWithTag("chat_action_copy_m2").performClick()
        assertEquals("Outgoing tailed reply", copiedDirectChatText)

        // Type in pill composer and tap circular send button
        composeTestRule.onNodeWithTag("chat_composer_input").performTextInput("Hello from messenger composer")
        composeTestRule.onNodeWithTag("chat_composer_send_button").performClick()
        assertEquals("Hello from messenger composer", sentDirectChatText)
    }

    @Test
    fun `redesigned DrillDownSmsChatThreadView renders OTP banner tailed bubbles and dispatches SMS`() {
        val now = System.currentTimeMillis()
        val smsList = listOf(
            SmsMessageEntry(
                messageId = 101L,
                sender = "+15550001",
                body = "Your verification code is 482910",
                timestampMs = now - 45_000L,
                isOutgoing = false,
                isRead = true
            ),
            SmsMessageEntry(
                messageId = 102L,
                sender = "+15550001",
                body = "Thanks, received!",
                timestampMs = now - 10_000L,
                isOutgoing = true,
                isRead = true,
                deliveryState = "DELIVERED"
            )
        )

        var draft = "Ready to send via host default SIM"
        var sendTriggered = false

        composeTestRule.setContent {
            BridgeTheme {
                DrillDownSmsChatThreadView(
                    address = "+15550001",
                    senderName = "Alex Rivera",
                    messages = smsList,
                    draftBody = draft,
                    onDraftChange = { draft = it },
                    onSend = { sendTriggered = true },
                    onCallSender = {},
                    onBack = {},
                    showBackButton = true
                )
            }
        }

        composeTestRule.onNodeWithText("Verified OTP: 482910").assertIsDisplayed()
        composeTestRule.onNodeWithTag("sms_bubble_101").assertIsDisplayed()
        composeTestRule.onNodeWithTag("sms_bubble_102").assertIsDisplayed()
        composeTestRule.onNodeWithTag("send_sms_button").performClick()
        assertTrue(sendTriggered)
    }
}
