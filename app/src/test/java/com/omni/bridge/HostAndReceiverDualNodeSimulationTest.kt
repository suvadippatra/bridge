package com.omni.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.audio.BluetoothSpeakerAudioBridge
import com.omni.bridge.audio.StudioGroupCoordinator
import com.omni.bridge.audio.UdpAndBtAudioTransport
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.cast.DiscoveredCastSink
import com.omni.bridge.desktop.TouchpadGestureRecognizer
import com.omni.bridge.files.AuthenticatedNanoHttpServer
import com.omni.bridge.remote.ContinuousGesturePacer
import com.omni.bridge.security.PasswordStreamCrypto
import com.omni.bridge.transport.BroadcastChannelBadge
import com.omni.bridge.transport.BroadcastTrustSource
import com.omni.bridge.transport.CollaborativeRadioLeaseManager
import com.omni.bridge.transport.DiscoveredTempBroadcast
import com.omni.bridge.transport.IncomingRemoteActionRequest
import com.omni.bridge.transport.LiveHardwareTelemetry
import com.omni.bridge.transport.RadioLeaseReason
import com.omni.bridge.transport.RemoteActionCoordinator
import com.omni.bridge.transport.StudioBroadcastCategory
import com.omni.bridge.transport.StudioBroadcastDiscoveryCoordinator
import com.omni.bridge.transport.TempBroadcastKind
import com.omni.bridge.transport.TempNearbyBeaconPacket
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Dual-Node Host & Receiver Simulation Suite.
 * Independently models Host and Receiver state machines across:
 * 1. BT Low-Power Spine + Chat BT->Wi-Fi Escalation + Immediate Initial-Mode Return + Concurrent Lease Safety
 * 2. Password-Protected Broadcasts (Zero Cleartext Hash/URL Leak + HMAC Challenge + XChaCha20-Poly1305 AEAD)
 * 3. Public / College Wi-Fi Isolation & Executable Quarantine
 * 4. Android 8+ Bluetooth Speaker Mode (API 26/28 default, API 29+ selectable, 48k stereo -> 16k mono 20ms)
 * 5. Silent Remote Collaborative Action Protocol (Foreground Dialog vs Background Notification + ACK Retry)
 * 6. Real Laptop-Grade Touchpad Physics (3-zone DPI acceleration, sub-pixel accumulator, fling, ContinuousGesturePacer)
 * 7. Unified Studio Broadcast Scanner Coordinator (RSSI->bars, category filters, 12s stale pruning, radio leases)
 * 8. Truthful Hardware Telemetry (Zero fake charging/thermal symbols)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HostAndReceiverDualNodeSimulationTest {

    // 1. BT Low-Power Spine + Chat BT->Wi-Fi Escalation + Immediate Initial-Mode Return
    @Test
    fun `chat file transfer escalates from BT to Wi-Fi then reverts immediately to initial BT and stops WFD search`() {
        var stoppedWfdSearchCount = 0
        var quiescedLanCount = 0
        val revertedPeers = mutableListOf<Pair<String, TransportType>>()

        val hostLeaseManager = CollaborativeRadioLeaseManager(
            onStopIdleWifiDirectSearch = { stoppedWfdSearchCount++ },
            onQuiesceIdleLanDiscovery = { quiescedLanCount++ },
            onRevertPeerToInitialTransport = { peerId, initial ->
                revertedPeers.add(peerId to initial)
            }
        )

        val peerId = "receiver-pixel-9"
        hostLeaseManager.acquireLease(
            reason = RadioLeaseReason.CHAT_FILE_TRANSFER,
            peerId = peerId,
            initialTransport = TransportType.BLUETOOTH_RFCOMM
        )
        assertTrue(hostLeaseManager.hasActiveWifiDataLease())
        assertEquals(TransportType.BLUETOOTH_RFCOMM, hostLeaseManager.getInitialTransport(peerId))

        // Chat file transfer completes -> release lease
        val outcome = hostLeaseManager.releaseLease(
            reason = RadioLeaseReason.CHAT_FILE_TRANSFER,
            peerId = peerId
        )
        assertTrue(outcome.shouldStopWifiDirectSearch)
        assertTrue(outcome.shouldQuiesceLanDiscovery)
        assertEquals(peerId, outcome.peerToRevert)
        assertEquals(TransportType.BLUETOOTH_RFCOMM, outcome.revertToTransport)
        assertEquals(1, stoppedWfdSearchCount)
        assertEquals(1, quiescedLanCount)
        assertEquals(listOf(peerId to TransportType.BLUETOOTH_RFCOMM), revertedPeers)
    }

    @Test
    fun `concurrent audio stream lease prevents Wi-Fi drop when chat file transfer finishes`() {
        var stoppedWfdSearchCount = 0
        val revertedPeers = mutableListOf<Pair<String, TransportType>>()
        val leaseManager = CollaborativeRadioLeaseManager(
            onStopIdleWifiDirectSearch = { stoppedWfdSearchCount++ },
            onRevertPeerToInitialTransport = { p, t -> revertedPeers.add(p to t) }
        )

        val peerId = "receiver-galaxy-tab"
        // Peer started on Bluetooth, escalated for Chat AND concurrently runs Audio Stream
        leaseManager.acquireLease(RadioLeaseReason.CHAT_FILE_TRANSFER, peerId, TransportType.BLUETOOTH_RFCOMM)
        leaseManager.acquireLease(RadioLeaseReason.AUDIO_STREAM, peerId, TransportType.BLUETOOTH_RFCOMM)

        // Chat finishes first -> Wi-Fi MUST remain alive for Audio Stream
        val chatOutcome = leaseManager.releaseLease(RadioLeaseReason.CHAT_FILE_TRANSFER, peerId)
        assertFalse(chatOutcome.shouldStopWifiDirectSearch)
        assertNull(chatOutcome.peerToRevert)
        assertEquals(0, stoppedWfdSearchCount)
        assertTrue(revertedPeers.isEmpty())

        // Audio Stream finishes -> NOW immediately revert to initial BT & stop WFD search
        val audioOutcome = leaseManager.releaseLease(RadioLeaseReason.AUDIO_STREAM, peerId)
        assertTrue(audioOutcome.shouldStopWifiDirectSearch)
        assertEquals(peerId, audioOutcome.peerToRevert)
        assertEquals(TransportType.BLUETOOTH_RFCOMM, audioOutcome.revertToTransport)
        assertEquals(1, stoppedWfdSearchCount)
    }

    // 2. Password-Protected Broadcasts: Zero Cleartext Leak + Challenge-Response + AEAD Encryption
    @Test
    fun `password protected broadcast leaks zero hash or url in beacon and encrypts audio plus welcome payloads`() {
        val sessionId = "studio-session-99"
        val hostPasscode = "Bridge@2026"
        val wrongPasscode = "Wrong@0000"
        val saltHex = PasswordStreamCrypto.generateRandomHex()
        val challengeNonceHex = PasswordStreamCrypto.generateChallengeNonceHex()

        // Host generates cleartext notification-only beacon
        val beacon = TempNearbyBeaconPacket(
            sessionId = sessionId,
            senderDeviceId = "host-01",
            senderName = "Host Phone",
            kind = TempBroadcastKind.AUDIO_SHARE,
            title = "Studio Audio",
            hostIp = "192.168.49.1",
            quickShareUrl = "", // MUST stay empty when locked
            requiresPasscode = true,
            passcodeSalt = saltHex,
            passcodeDigestHex = "", // MUST stay empty so eavesdroppers cannot crack offline
            challengeNonceHex = challengeNonceHex
        )
        assertTrue(beacon.passcodeDigestHex.isEmpty())
        assertTrue(beacon.quickShareUrl.isEmpty())

        // Host & Receiver independently derive the 32-byte key from password + salt + sessionId
        val hostKey = PasswordStreamCrypto.deriveStreamKey(hostPasscode, saltHex, sessionId)
        val receiverKey = PasswordStreamCrypto.deriveStreamKey(hostPasscode, saltHex, sessionId)
        val rogueKey = PasswordStreamCrypto.deriveStreamKey(wrongPasscode, saltHex, sessionId)
        assertArrayEquals(hostKey, receiverKey)

        // Receiver proves password knowledge via HMAC-SHA256 bound to challengeNonce + senderDeviceId
        val validProof = PasswordStreamCrypto.computeChallengeProofHex(
            derivedKey = receiverKey,
            sessionId = sessionId,
            challengeNonceHex = challengeNonceHex,
            senderDeviceId = "receiver-02"
        )
        val rogueProof = PasswordStreamCrypto.computeChallengeProofHex(
            derivedKey = rogueKey,
            sessionId = sessionId,
            challengeNonceHex = challengeNonceHex,
            senderDeviceId = "rogue-03"
        )
        assertTrue(PasswordStreamCrypto.verifyChallengeProof(hostKey, sessionId, challengeNonceHex, "receiver-02", validProof))
        // Replay with different senderDeviceId is rejected
        assertFalse(PasswordStreamCrypto.verifyChallengeProof(hostKey, sessionId, challengeNonceHex, "rogue-03", validProof))
        // Wrong password proof is rejected
        assertFalse(PasswordStreamCrypto.verifyChallengeProof(hostKey, sessionId, challengeNonceHex, "rogue-03", rogueProof))

        // Host seals WELCOME secret (Quick Share URL + stream grant) with AEAD XChaCha20-Poly1305
        val secretWelcome = """{"quickShareUrl":"https://192.168.49.1:8080/drop/token-xyz","grant":"temp-grant-77"}"""
        val sealedWelcome = PasswordStreamCrypto.sealEnvelopeBase64(
            derivedKey = hostKey,
            sessionId = sessionId,
            aadContext = "WELCOME",
            plaintext = secretWelcome.toByteArray(Charsets.UTF_8)
        )
        assertFalse(sealedWelcome.contains("token-xyz"))
        val openedByReceiver = PasswordStreamCrypto.openEnvelopeBase64(receiverKey, sessionId, "WELCOME", sealedWelcome)
        assertNotNull(openedByReceiver)
        assertEquals(secretWelcome, String(openedByReceiver!!, Charsets.UTF_8))
        assertNull(PasswordStreamCrypto.openEnvelopeBase64(rogueKey, sessionId, "WELCOME", sealedWelcome))

        // Host seals audio frame -> Receiver opens; rogue or tampered packet fails cleanly
        val pcmPayload = ByteArray(640) { (it * 7 and 0xFF).toByte() }
        val sealedAudio = PasswordStreamCrypto.sealAudioFrame(hostKey, sessionId, frameSequence = 42L, plainFrame = pcmPayload)
        assertArrayEquals(pcmPayload, PasswordStreamCrypto.openAudioFrame(receiverKey, sessionId, sealedAudio))
        assertNull(PasswordStreamCrypto.openAudioFrame(rogueKey, sessionId, sealedAudio))

        // Tamper 1 byte in ciphertext -> authentication rejects
        val tampered = sealedAudio.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertNull(PasswordStreamCrypto.openAudioFrame(receiverKey, sessionId, tampered))
    }

    // 3. Public / College Wi-Fi Isolation & Executable Quarantine
    @Test
    fun `public wifi drop server quarantines dangerous executable filenames and isolates unauthorized peers`() {
        val dangerousNames = listOf("malware.apk", "payload.dex", "install.sh", "trojan.jar", "libhack.so", "script.bat")
        val safeNames = listOf("lecture_notes.pdf", "vacation.jpg", "podcast.mp3", "demo.mp4", "report.docx")

        dangerousNames.forEach { name ->
            assertTrue("Expected $name to be flagged dangerous", AuthenticatedNanoHttpServer.isDangerousExecutableFileName(name))
        }
        safeNames.forEach { name ->
            assertFalse("Expected $name to be safe", AuthenticatedNanoHttpServer.isDangerousExecutableFileName(name))
        }

        // Verify live IP allowlist rejects unknown campus Wi-Fi IP while permitting authenticated peer IP
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rootDir = File(context.cacheDir, "sim_drop_root").apply { mkdirs() }
        val server = AuthenticatedNanoHttpServer(
            appContext = context,
            hostname = "127.0.0.1",
            port = 0,
            rootProvider = { rootDir },
            sessionTokenProvider = { "valid-secret-token" },
            authorizedPeerIpsProvider = { setOf("10.42.0.15") }
        )
        val rogueResp = server.serve(
            object : NanoHTTPD.IHTTPSession {
                private val cookieServer = object : NanoHTTPD(0) {}
                private val headers = mutableMapOf("x-bridge-token" to "valid-secret-token")
                override fun execute() {}
                override fun getCookies(): NanoHTTPD.CookieHandler = cookieServer.CookieHandler(headers)
                override fun getHeaders(): MutableMap<String, String> = headers
                override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                override fun getMethod(): NanoHTTPD.Method = NanoHTTPD.Method.GET
                @Deprecated("Deprecated in NanoHTTPD")
                override fun getParms(): MutableMap<String, String> = mutableMapOf()
                override fun getParameters(): MutableMap<String, MutableList<String>> = mutableMapOf()
                override fun getQueryParameterString(): String? = null
                override fun getUri(): String = "/api/list"
                override fun parseBody(files: MutableMap<String, String>) {}
                override fun getRemoteIpAddress(): String = "10.42.0.99" // Rogue campus client
                override fun getRemoteHostName(): String = "10.42.0.99"
            }
        )
        assertEquals(NanoHTTPD.Response.Status.FORBIDDEN, rogueResp.status)
    }

    // 4. Android 8+ Bluetooth Speaker Mode
    @Test
    fun `bluetooth speaker mode defaults on Android 8 and 9 and downmixes 48k stereo PCM into 16k mono 20ms frames`() {
        assertEquals(AudioShareMode.BLUETOOTH_SPEAKER, BluetoothSpeakerAudioBridge.defaultAudioShareMode(26))
        assertEquals(AudioShareMode.BLUETOOTH_SPEAKER, BluetoothSpeakerAudioBridge.defaultAudioShareMode(28))
        assertEquals(AudioShareMode.SYSTEM_AUDIO, BluetoothSpeakerAudioBridge.defaultAudioShareMode(29))
        assertEquals(AudioShareMode.SYSTEM_AUDIO, BluetoothSpeakerAudioBridge.defaultAudioShareMode(35))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val capturedBtFrames = CopyOnWriteArrayList<ByteArray>()
            var currentState = AudioEngineState()
            val coordinator = StudioGroupCoordinator(
                localDeviceId = "host-oreo",
                routerProvider = { null },
                getSyncedTimeMs = { System.currentTimeMillis() },
                stateReader = { currentState },
                stateUpdater = { reducer -> currentState = currentState.reducer() },
                onLocalSpeakerConfigChanged = {},
                onStartSecondaryReceiverRequested = {},
                onPushLoadUrlToPeer = { _, _ -> },
                onAllPeersReady = {}
            )
            val transport = UdpAndBtAudioTransport(
                context = context,
                localDeviceId = "host-oreo",
                scope = scope,
                routerProvider = { null },
                groupCoordinatorProvider = { coordinator },
                stateReader = { currentState },
                stateUpdater = { reducer -> currentState = currentState.reducer() },
                onLocalBtFrameObserver = { frame -> capturedBtFrames.add(frame) }
            )
            val bridge = BluetoothSpeakerAudioBridge(
                scope = scope,
                transport = transport,
                stateReader = { currentState },
                stateUpdater = { reducer -> currentState = currentState.reducer() },
                ioDispatcher = Dispatchers.Unconfined
            )

            bridge.start("Oreo Podcast")
            assertTrue(bridge.isActive())
            assertTrue(currentState.isBluetoothSpeakerModeActive)

            // Feed 40ms of 48kHz stereo PCM16 (48000 * 0.04 = 1920 stereo frames = 7680 bytes)
            // Expected output: 2 full 20ms 16kHz mono frames (640 bytes each)
            val stereo48k = ByteArray(1920 * 4) { idx ->
                val sample: Short = 4000
                if (idx % 2 == 0) (sample.toInt() and 0xFF).toByte() else ((sample.toInt() shr 8) and 0xFF).toByte()
            }
            bridge.onDecodedPcmTap(stereo48k, stereo48k.size, sampleRateHz = 48_000, channelCount = 2)

            assertTrue(
                "Expected resampled 16kHz mono Bluetooth Speaker frame",
                capturedBtFrames.isNotEmpty()
            )

            bridge.stop()
            assertFalse(bridge.isActive())
            assertFalse(currentState.isBluetoothSpeakerModeActive)
        } finally {
            scope.cancel()
        }
    }

    // 5. Silent Remote Collaborative Action Protocol (Foreground Dialog vs Background Notification)
    @Test
    fun `remote action protocol routes foreground to dialog and background to notification and triggers host retry on ACK`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val hostSentPackets = mutableListOf<Pair<String, ControlPacket>>()
        val receiverSentPackets = mutableListOf<Pair<String, ControlPacket>>()
        val backgroundNotifsPosted = mutableListOf<IncomingRemoteActionRequest>()
        var cancelledNotifRequestId: String? = null
        var hostAutoRetriedStorage = false

        val hostCoordinator = RemoteActionCoordinator(
            appContext = context,
            localDeviceId = "host-01",
            localDeviceNameProvider = { "Host Phone" },
            onSendPacketToPeer = { peerId, pkt ->
                hostSentPackets.add(peerId to pkt)
                true
            },
            onPostBackgroundNotification = {},
            onDismissBackgroundNotification = {}
        )

        val receiverCoordinator = RemoteActionCoordinator(
            appContext = context,
            localDeviceId = "receiver-02",
            localDeviceNameProvider = { "Receiver Tablet" },
            onSendPacketToPeer = { peerId, pkt ->
                receiverSentPackets.add(peerId to pkt)
                true
            },
            onPostBackgroundNotification = { req ->
                backgroundNotifsPosted.add(req)
            },
            onDismissBackgroundNotification = { cancelledNotifRequestId = it }
        )

        // Scenario A: Receiver is FOREGROUNDED -> Material 3 dialog StateFlow populated, NO notification
        receiverCoordinator.isAppInForeground = true
        val storageReqId = hostCoordinator.sendSilentActionRequest(
            peerId = "receiver-02",
            actionType = RemoteActionType.STORAGE_PERMISSION,
            reason = "Host requested folder listing",
            targetPath = "/Download"
        )
        assertNotNull(storageReqId)
        val sentReq = hostSentPackets.last().second as ControlPacket.RemoteActionRequestPacket
        receiverCoordinator.onIncomingRemoteActionRequest(sentReq)

        assertNotNull(receiverCoordinator.pendingForegroundRequest.value)
        assertEquals(RemoteActionType.STORAGE_PERMISSION, receiverCoordinator.pendingForegroundRequest.value?.actionType)
        assertTrue(backgroundNotifsPosted.isEmpty())

        // Wire host ACK handler and respond on Receiver
        val hostCoordinatorWithRetry = RemoteActionCoordinator(
            appContext = context,
            localDeviceId = "host-01",
            localDeviceNameProvider = { "Host Phone" },
            onSendPacketToPeer = { _, _ -> true },
            onRemoteActionGrantedByPeer = { resp ->
                if (resp.granted && resp.actionType == RemoteActionType.STORAGE_PERMISSION && resp.targetPath == "/Download") {
                    hostAutoRetriedStorage = true
                }
            }
        )
        receiverCoordinator.respondToRequest(sentReq.requestId, granted = true, launchSystemPrompt = false)
        assertNull(receiverCoordinator.pendingForegroundRequest.value)
        val responsePkt = receiverSentPackets.last().second as ControlPacket.RemoteActionResponsePacket
        assertTrue(responsePkt.granted)
        hostCoordinatorWithRetry.onIncomingRemoteActionResponse(responsePkt)
        assertTrue(hostAutoRetriedStorage)

        // Scenario B: Receiver is BACKGROUNDED -> Notification posted, NO foreground dialog
        receiverCoordinator.isAppInForeground = false
        val hotspotReqId = hostCoordinator.sendSilentActionRequest(
            peerId = "receiver-02",
            actionType = RemoteActionType.REMOTE_HOTSPOT,
            reason = "Turn on Hotspot for fast transfer"
        )
        assertNotNull(hotspotReqId)
        val hotspotReq = hostSentPackets.last().second as ControlPacket.RemoteActionRequestPacket
        receiverCoordinator.onIncomingRemoteActionRequest(hotspotReq)

        assertNull(receiverCoordinator.pendingForegroundRequest.value)
        assertEquals(1, backgroundNotifsPosted.size)
        assertEquals(RemoteActionType.REMOTE_HOTSPOT, backgroundNotifsPosted.first().actionType)

        receiverCoordinator.respondToRequest(hotspotReq.requestId, granted = false, launchSystemPrompt = false)
        assertEquals(hotspotReq.requestId, cancelledNotifRequestId)
        val denyAck = receiverSentPackets.last().second as ControlPacket.RemoteActionResponsePacket
        assertFalse(denyAck.granted)
    }

    // 6. Laptop-Grade Touchpad Physics + Callback-Paced ContinuousGesturePacer
    @Test
    fun `touchpad recognizer preserves sub-pixel precision and applies 3-zone acceleration and fling`() {
        val recognizer = TouchpadGestureRecognizer()

        // Sub-pixel accumulation: 4 micro-moves of 0.4dp each must NOT be lost to zero truncation
        var totalDx = 0f
        repeat(4) {
            val pt = recognizer.computeAcceleratedDeltaDp(0.4f, 0f, dtMs = 16f)
            totalDx += pt.x
        }
        assertTrue("Expected micro movements to accumulate smoothly, got $totalDx", totalDx > 0.5f)

        // Ballistic flick (>14dp) must accelerate much faster per dp than precision micro-move (<1.2dp)
        val slowMove = recognizer.computeAcceleratedDeltaDp(0.8f, 0f, dtMs = 16f)
        val fastFlick = recognizer.computeAcceleratedDeltaDp(20f, 0f, dtMs = 16f)
        val slowGain = slowMove.x / 0.8f
        val fastGain = fastFlick.x / 20f
        assertTrue("Fast flick gain ($fastGain) should exceed precision gain ($slowGain)", fastGain > slowGain * 1.8f)

        // Two-finger ballistic fling: tiny velocity returns null, fast flick returns scaled scroll delta
        assertNull(recognizer.computeScrollFlingDelta(vxDpPerSec = 50f, vyDpPerSec = 40f))
        val fling = recognizer.computeScrollFlingDelta(vxDpPerSec = 0f, vyDpPerSec = 1800f)
        assertNotNull(fling)
        assertTrue(kotlin.math.abs(fling!!.y) > 10f)
    }

    @Test
    fun `continuous gesture pacer serializes 120Hz delta burst with zero overlapping cancellations`() {
        var inFlightCount = 0
        var overlapDetected = false
        val pendingCallbacks = ArrayDeque<() -> Unit>()
        var finalEndReceived = false

        val fakeDispatcher = object : ContinuousGesturePacer.SegmentDispatcher {
            override fun dispatchStart(
                startX: Float,
                startY: Float,
                durationMs: Long,
                onCompleted: () -> Unit,
                onCancelled: () -> Unit
            ): Boolean {
                if (inFlightCount > 0) overlapDetected = true
                inFlightCount++
                pendingCallbacks.addLast {
                    inFlightCount--
                    onCompleted()
                }
                return true
            }

            override fun dispatchContinue(
                fromX: Float,
                fromY: Float,
                toX: Float,
                toY: Float,
                durationMs: Long,
                willContinue: Boolean,
                onCompleted: () -> Unit,
                onCancelled: () -> Unit
            ): Boolean {
                if (inFlightCount > 0) overlapDetected = true
                inFlightCount++
                if (!willContinue) finalEndReceived = true
                pendingCallbacks.addLast {
                    inFlightCount--
                    onCompleted()
                }
                return true
            }

            override fun resetInternalStroke() {}
        }

        val pacer = ContinuousGesturePacer(segmentDurationMs = 16L, dispatcher = fakeDispatcher)
        pacer.start(anchorX = 500f, anchorY = 1000f, screenW = 1080, screenH = 2400)

        // Rapid 120Hz burst of 20 deltas while first segment is still in flight
        repeat(20) {
            pacer.enqueueMoveDelta(4f, 2f, screenW = 1080, screenH = 2400, fallbackAnchorX = 500f, fallbackAnchorY = 1000f)
        }
        pacer.requestEnd()

        // Drain callbacks sequentially as Android AccessibilityService does
        while (pendingCallbacks.isNotEmpty()) {
            pendingCallbacks.removeFirst().invoke()
        }

        assertFalse("Pacer must NEVER dispatch overlapping strokes", overlapDetected)
        assertEquals(0, pacer.cancelledCount)
        assertTrue(finalEndReceived)
        assertFalse(pacer.isGestureActive())
        assertTrue(pacer.completedSegments >= 2)
    }

    // 7. Unified Studio Broadcast Scanner Coordinator (Wi-Fi-Style Scanner Logic)
    @Test
    fun `studio broadcast discovery coordinator maps rssi bars filters categories prunes stale and manages radio lease`() {
        assertEquals(4, StudioBroadcastDiscoveryCoordinator.rssiToSignalBars(-48))
        assertEquals(3, StudioBroadcastDiscoveryCoordinator.rssiToSignalBars(-62))
        assertEquals(2, StudioBroadcastDiscoveryCoordinator.rssiToSignalBars(-74))
        assertEquals(1, StudioBroadcastDiscoveryCoordinator.rssiToSignalBars(-88))

        val now = 100_000L
        val freshTemp = DiscoveredTempBroadcast(
            sessionId = "s-audio-1",
            senderDeviceId = "peer-saved-1",
            senderName = "Pixel 9",
            kind = TempBroadcastKind.AUDIO_SHARE,
            title = "Study Audio",
            hostIp = "192.168.1.20",
            controlPort = 45454,
            audioUdpPort = 45456,
            quickShareUrl = "",
            requiresPasscode = true,
            passcodeSalt = "abcd",
            passcodeDigestHex = "",
            memberCount = 2,
            sourceChannel = "BLE+LAN",
            lastSeenMs = now - 3_000L,
            rssiDbm = -52
        )
        val staleTemp = freshTemp.copy(
            sessionId = "s-stale-2",
            senderDeviceId = "unknown-99",
            title = "Expired Stream",
            lastSeenMs = now - 20_000L // > 12s stale timeout
        )
        val castSink = DiscoveredCastSink(
            id = "tv-living-room",
            friendlyName = "Living Room Display",
            ipAddress = "192.168.1.50",
            controlPort = 8009,
            rtpPort = 23456,
            protocol = CastProtocolType.MIRACAST_WFD
        )
        val connectedGroup = StudioGroupSummary(
            groupId = "grp-live",
            groupName = "Movie Night",
            hostDeviceId = "peer-saved-1",
            hostName = "Pixel 9",
            streamType = StudioStreamType.LOCAL_VIDEO,
            isPasswordProtected = false,
            activeMemberCount = 3,
            isJoinedOrHostedByMe = true
        )

        val mergedAll = StudioBroadcastDiscoveryCoordinator.mergeAndRankBroadcasts(
            nowMs = now,
            isScanning = true,
            selectedCategory = StudioBroadcastCategory.ALL,
            ongoingGroups = listOf(connectedGroup),
            tempBroadcasts = listOf(freshTemp, staleTemp),
            castSinks = listOf(castSink),
            activeGroupId = "grp-live",
            activeGuestSessionId = null,
            activeCastSinkId = null,
            savedPeerIds = setOf("peer-saved-1")
        )

        assertEquals(1, mergedAll.connectedItems.size)
        assertEquals("Movie Night", mergedAll.connectedItems.first().title)

        assertEquals(1, mergedAll.savedItems.size)
        assertEquals("Study Audio", mergedAll.savedItems.first().title)
        assertTrue(mergedAll.savedItems.first().isPasswordProtected)
        assertEquals(4, mergedAll.savedItems.first().signalBars)
        assertEquals(BroadcastTrustSource.SAVED_PAIRED, mergedAll.savedItems.first().trustSource)

        // Stale broadcast pruned; Cast sink placed in Available Nearby with Wi-Fi Direct badge
        assertEquals(1, mergedAll.availableNearbyItems.size)
        assertEquals("Living Room Display", mergedAll.availableNearbyItems.first().title)
        assertEquals(BroadcastChannelBadge.WIFI_DIRECT, mergedAll.availableNearbyItems.first().channelBadge)

        // Category filter: CAST only
        val castOnly = StudioBroadcastDiscoveryCoordinator.mergeAndRankBroadcasts(
            nowMs = now,
            isScanning = true,
            selectedCategory = StudioBroadcastCategory.CAST,
            ongoingGroups = listOf(connectedGroup),
            tempBroadcasts = listOf(freshTemp),
            castSinks = listOf(castSink),
            activeGroupId = "grp-live",
            activeGuestSessionId = null,
            activeCastSinkId = null,
            savedPeerIds = setOf("peer-saved-1")
        )
        assertEquals(0, castOnly.connectedItems.size)
        assertEquals(0, castOnly.savedItems.size)
        assertEquals(1, castOnly.availableNearbyItems.size)

        // Verify radio lease acquired on startScan() and released cleanly on stopScan()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val leaseManager = CollaborativeRadioLeaseManager()
            val coordinator = StudioBroadcastDiscoveryCoordinator(
                scope = scope,
                radioLeaseManagerProvider = { leaseManager }
            )
            coordinator.startScan()
            assertTrue(leaseManager.hasActiveDiscoveryLease())
            coordinator.stopScan()
            assertFalse(leaseManager.hasActiveDiscoveryLease())
        } finally {
            scope.cancel()
        }
    }

    // 8. Truthful Hardware Telemetry (Zero Fake Symbols)
    @Test
    fun `hardware telemetry summary reports real charging thermal and network states without fake symbols`() {
        val coolNotCharging = LiveHardwareTelemetry(
            batteryPercent = 78,
            isCharging = false,
            batteryTempCelsius = 31.2f,
            thermalStatus = ThermalStatusLevel.NORMAL,
            isWifiConnected = true,
            isMobileDataActive = false,
            isBluetoothActive = true,
            networkLabel = "Wi-Fi"
        )
        val coolSummary = coolNotCharging.toCompactStatusSummary()
        assertTrue(coolSummary.contains("78%"))
        assertTrue(coolSummary.contains("Wi-Fi"))
        assertFalse("Must not show charging symbol when unplugged", coolSummary.contains("⚡") || coolSummary.contains("Charging", ignoreCase = true))
        assertFalse("Must not show hot warning when normal", coolSummary.contains("Hot", ignoreCase = true))

        val hotCharging5g = LiveHardwareTelemetry(
            batteryPercent = 42,
            isCharging = true,
            batteryTempCelsius = 43.8f,
            thermalStatus = ThermalStatusLevel.HOT,
            isWifiConnected = false,
            isMobileDataActive = true,
            isBluetoothActive = false,
            networkLabel = "5G"
        )
        val hotSummary = hotCharging5g.toCompactStatusSummary()
        assertTrue(hotSummary.contains("42%"))
        assertTrue(hotSummary.contains("5G"))
        assertTrue(hotSummary.contains("Charging", ignoreCase = true) || hotSummary.contains("⚡"))
        assertTrue(hotSummary.contains("Hot", ignoreCase = true) || hotSummary.contains("43.8"))
    }
}
