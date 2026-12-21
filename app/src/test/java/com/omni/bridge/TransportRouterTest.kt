package com.omni.bridge

import android.bluetooth.BluetoothClass
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.transport.BleRoleBeaconAndHandoverManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransportRouterTest {

    @Test
    fun `backoff schedule matches 3s 6s 15s 30s`() {
        assertArrayEquals(
            longArrayOf(3_000L, 6_000L, 15_000L, 30_000L),
            TransportRouter.BACKOFF_STEPS_MS
        )
    }

    @Test
    fun `router initializes cleanly and toggles hub and backpack states`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)

        assertTrue(router.peers.first().isEmpty())
        assertFalse(router.health.value.isStarted)

        router.setRole(hubMode = false)
        assertFalse(router.health.value.isHubRole)

        router.setBackpackMode(enabled = true)
        assertTrue(router.health.value.isBackpackMode)
        assertTrue(router.getLocalPeerSnapshot().isBackpackMode)

        assertEquals(BluetoothRfcommTransport.CONTROL_UUID.toString(), "8c6e4b20-7f1a-4b1e-9d2a-010203040501")
        assertEquals(BluetoothRfcommTransport.AUDIO_UUID.toString(), "8c6e4b20-7f1a-4b1e-9d2a-010203040502")

        router.destroy()
    }

    @Test
    fun `BluetoothRfcommTransport filters out audio and wearable devices unless manually selected or advertising bridge UUID`() {
        assertEquals(
            BtDeviceClassIcon.AUDIO,
            BluetoothRfcommTransport.classifyBtDevice(BluetoothClass.Device.Major.AUDIO_VIDEO)
        )
        assertEquals(
            BtDeviceClassIcon.AUDIO,
            BluetoothRfcommTransport.classifyBtDevice(BluetoothClass.Device.Major.WEARABLE)
        )
        assertFalse(
            BluetoothRfcommTransport.isRfcommEligiblePeer(
                majorClass = BluetoothClass.Device.Major.AUDIO_VIDEO,
                sdpUuids = emptyList(),
                manuallySelected = false
            )
        )
        assertFalse(
            BluetoothRfcommTransport.isRfcommEligiblePeer(
                majorClass = BluetoothClass.Device.Major.WEARABLE,
                sdpUuids = emptyList(),
                manuallySelected = false
            )
        )

        assertEquals(
            BtDeviceClassIcon.PHONE,
            BluetoothRfcommTransport.classifyBtDevice(BluetoothClass.Device.Major.PHONE)
        )
        assertEquals(
            BtDeviceClassIcon.TABLET,
            BluetoothRfcommTransport.classifyBtDevice(BluetoothClass.Device.Major.COMPUTER)
        )
        assertTrue(
            BluetoothRfcommTransport.isRfcommEligiblePeer(
                majorClass = BluetoothClass.Device.Major.PHONE,
                sdpUuids = emptyList(),
                manuallySelected = false
            )
        )
        assertTrue(
            BluetoothRfcommTransport.isRfcommEligiblePeer(
                majorClass = BluetoothClass.Device.Major.COMPUTER,
                sdpUuids = emptyList(),
                manuallySelected = false
            )
        )

        assertTrue(
            BluetoothRfcommTransport.isRfcommEligiblePeer(
                majorClass = BluetoothClass.Device.Major.UNCATEGORIZED,
                sdpUuids = listOf(BluetoothRfcommTransport.CONTROL_UUID),
                manuallySelected = false
            )
        )
        assertTrue(
            BluetoothRfcommTransport.isRfcommEligiblePeer(
                majorClass = BluetoothClass.Device.Major.UNCATEGORIZED,
                sdpUuids = emptyList(),
                manuallySelected = true
            )
        )
    }

    @Test
    fun `HandshakeHelloPacket deduplicates peerMap across Bluetooth and TCP and supports unlimited peers`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)

        // 1. Peer 1 arrives over Bluetooth RFCOMM -> unverified until PairConfirmPacket(accepted = true)
        router.processIncomingPacketForTest(
            peerKey = "bt-AA:BB:CC:DD:EE:01",
            btAddress = "AA:BB:CC:DD:EE:01",
            fallbackName = "Galaxy Tab S9",
            rawPacket = ControlPacket.HandshakeHelloPacket(
                deviceId = "node-tab01",
                deviceName = "Galaxy Tab S9",
                isTablet = true
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        // Unsaved peer stays hidden in VERIFYING until mutual pairing confirms
        assertEquals(0, router.peers.value.size)

        router.processIncomingPacketForTest(
            peerKey = "node-tab01",
            btAddress = "AA:BB:CC:DD:EE:01",
            fallbackName = "Galaxy Tab S9",
            rawPacket = ControlPacket.PairRequestPacket(
                sessionId = "pair-1",
                initiatorDeviceId = "node-tab01",
                initiatorDeviceName = "Galaxy Tab S9",
                initiatorRole = TopologyMode.RECEIVER,
                initiatorNonce = "nonce-1",
                transport = TransportType.BLUETOOTH_RFCOMM
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        router.processIncomingPacketForTest(
            peerKey = "node-tab01",
            btAddress = "AA:BB:CC:DD:EE:01",
            fallbackName = "Galaxy Tab S9",
            rawPacket = ControlPacket.PairConfirmPacket(
                sessionId = "pair-1",
                senderDeviceId = "node-tab01",
                senderDeviceName = "Galaxy Tab S9",
                senderRole = TopologyMode.RECEIVER,
                accepted = true,
                verificationCode = "123456",
                sessionAuthToken = "tok-tab01"
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )

        var currentPeers = router.peers.value
        assertEquals(1, currentPeers.size)
        assertEquals("node-tab01", currentPeers.first().deviceId)
        assertTrue(currentPeers.first().isTablet)
        assertEquals(TransportType.BLUETOOTH_RFCOMM, currentPeers.first().activeTransport)

        // 2. Same Peer 1 connects over Hotspot TCP -> deduplicated to 1 entry
        router.processIncomingPacketForTest(
            peerKey = "lan-192.168.43.1",
            btAddress = null,
            fallbackName = "Galaxy Tab S9",
            rawPacket = ControlPacket.HandshakeHelloPacket(
                deviceId = "node-tab01",
                deviceName = "Galaxy Tab S9",
                isTablet = true
            ),
            transport = TransportType.HOTSPOT_AP
        )

        currentPeers = router.peers.value
        assertEquals(1, currentPeers.size)
        assertEquals(TransportType.HOTSPOT_AP, currentPeers.first().activeTransport)

        // 3. Peer 2 connects & confirms -> accepted (2 peers total)
        router.processIncomingPacketForTest(
            peerKey = "bt-AA:BB:CC:DD:EE:02",
            btAddress = "AA:BB:CC:DD:EE:02",
            fallbackName = "Pixel 9 Pro",
            rawPacket = ControlPacket.HandshakeHelloPacket(
                deviceId = "node-phone02",
                deviceName = "Pixel 9 Pro",
                isTablet = false
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        router.processIncomingPacketForTest(
            peerKey = "node-phone02",
            btAddress = "AA:BB:CC:DD:EE:02",
            fallbackName = "Pixel 9 Pro",
            rawPacket = ControlPacket.PairRequestPacket(
                sessionId = "pair-2",
                initiatorDeviceId = "node-phone02",
                initiatorDeviceName = "Pixel 9 Pro",
                initiatorRole = TopologyMode.HOST,
                initiatorNonce = "nonce-2",
                transport = TransportType.BLUETOOTH_RFCOMM
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        router.processIncomingPacketForTest(
            peerKey = "node-phone02",
            btAddress = "AA:BB:CC:DD:EE:02",
            fallbackName = "Pixel 9 Pro",
            rawPacket = ControlPacket.PairConfirmPacket(
                sessionId = "pair-2",
                senderDeviceId = "node-phone02",
                senderDeviceName = "Pixel 9 Pro",
                senderRole = TopologyMode.HOST,
                accepted = true,
                verificationCode = "234567",
                sessionAuthToken = "tok-phone02"
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        assertEquals(2, router.peers.value.size)

        // 4. Peer 3 connects & confirms -> accepted (no 2-device limit!)
        router.processIncomingPacketForTest(
            peerKey = "bt-AA:BB:CC:DD:EE:03",
            btAddress = "AA:BB:CC:DD:EE:03",
            fallbackName = "Extra Device",
            rawPacket = ControlPacket.HandshakeHelloPacket(
                deviceId = "node-extra03",
                deviceName = "Extra Device",
                isTablet = false
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        router.processIncomingPacketForTest(
            peerKey = "node-extra03",
            btAddress = "AA:BB:CC:DD:EE:03",
            fallbackName = "Extra Device",
            rawPacket = ControlPacket.PairRequestPacket(
                sessionId = "pair-3",
                initiatorDeviceId = "node-extra03",
                initiatorDeviceName = "Extra Device",
                initiatorRole = TopologyMode.RECEIVER,
                initiatorNonce = "nonce-3",
                transport = TransportType.BLUETOOTH_RFCOMM
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        router.processIncomingPacketForTest(
            peerKey = "node-extra03",
            btAddress = "AA:BB:CC:DD:EE:03",
            fallbackName = "Extra Device",
            rawPacket = ControlPacket.PairConfirmPacket(
                sessionId = "pair-3",
                senderDeviceId = "node-extra03",
                senderDeviceName = "Extra Device",
                senderRole = TopologyMode.RECEIVER,
                accepted = true,
                verificationCode = "345678",
                sessionAuthToken = "tok-extra03"
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        assertEquals(3, router.peers.value.size)
        assertTrue(router.peers.value.any { it.deviceId == "node-extra03" })

        router.settingsStore.removeSavedPeer("node-tab01")
        router.settingsStore.removeSavedPeer("node-phone02")
        router.settingsStore.removeSavedPeer("node-extra03")
        router.destroy()
    }

    @Test
    fun `HotspotWakeCommand respects password privacy and HotspotPasswordResponsePacket auto-joins when allowed`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)
        router.settingsStore.removeSavedPeer("node-host01")

        // 0. Unsaved peer HotspotWakeCommand is blocked by zero-trust least-privilege default
        router.processIncomingPacketForTest(
            peerKey = "node-host01",
            btAddress = "AA:BB:CC:DD:EE:99",
            fallbackName = "SIM Host",
            rawPacket = ControlPacket.HotspotWakeCommand(
                enableHotspot = true,
                preferredSsid = "HostShare_5G",
                preferredPassphrase = null,
                targetIp = "192.168.43.1"
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        assertFalse(router.hotspotWakeController.state.value.needsHotspotPasswordFromHost)

        // Save peer as trusted owner device before verifying password privacy flow
        router.settingsStore.saveOrUpdatePeer(
            SavedPeerRecord(
                deviceId = "node-host01",
                customName = "SIM Host",
                btMac = "AA:BB:CC:DD:EE:99",
                trustTier = PeerTrustTier.OWNER_TRUSTED
            )
        )

        // 1. Host sends HotspotWakeCommand WITHOUT passphrase -> Receiver marks needsHotspotPasswordFromHost = true
        router.processIncomingPacketForTest(
            peerKey = "node-host01",
            btAddress = "AA:BB:CC:DD:EE:99",
            fallbackName = "SIM Host",
            rawPacket = ControlPacket.HotspotWakeCommand(
                enableHotspot = true,
                preferredSsid = "HostShare_5G",
                preferredPassphrase = null,
                targetIp = "192.168.43.1"
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )

        var wakeState = router.hotspotWakeController.state.value
        assertTrue(wakeState.needsHotspotPasswordFromHost)
        assertEquals("HostShare_5G", wakeState.pendingRemoteHotspotSsid)

        // 2. Host responds with HotspotPasswordResponsePacket(allowed = false)
        router.processIncomingPacketForTest(
            peerKey = "node-host01",
            btAddress = "AA:BB:CC:DD:EE:99",
            rawPacket = ControlPacket.HotspotPasswordResponsePacket(
                allowed = false,
                reason = "Password sharing is OFF in Host Settings. Connect before Backpack Mode or enable sharing on Host."
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        wakeState = router.hotspotWakeController.state.value
        assertTrue(wakeState.needsHotspotPasswordFromHost)
        assertTrue(wakeState.hotspotPasswordDenialReason?.contains("Password sharing is OFF") == true)

        // 3. Host enables sharing and responds with HotspotPasswordResponsePacket(allowed = true)
        router.processIncomingPacketForTest(
            peerKey = "node-host01",
            btAddress = "AA:BB:CC:DD:EE:99",
            rawPacket = ControlPacket.HotspotPasswordResponsePacket(
                allowed = true,
                ssid = "HostShare_5G",
                passphrase = "secretPassword99",
                preferredBand = HotspotBand.BAND_5GHZ,
                targetIp = "192.168.43.1"
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        wakeState = router.hotspotWakeController.state.value
        assertFalse(wakeState.needsHotspotPasswordFromHost)
        assertEquals("HostShare_5G", wakeState.boundRemoteHotspotSsid)
        assertEquals("192.168.43.1", wakeState.boundRemoteTargetIp)

        router.destroy()
    }

    @Test
    fun `WifiDirectQrPairingManager strips Bluetooth MAC and encodes Wi-Fi Direct group credentials via ZXing`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)

        val payload = ControlPacket.QrPairingPayload(
            deviceId = "node-qrhost",
            deviceName = "Pixel 9 Host",
            btMac = "11:22:33:44:55:66",
            wifiDirectMac = "66:55:44:33:22:11",
            topologyMode = TopologyMode.HOST,
            lastKnownIp = "192.168.49.1",
            wifiDirectSsid = "DIRECT-XY-Pixel9",
            wifiDirectPassphrase = "p2pPassword88",
            groupOwnerIp = "192.168.49.1",
            controlPort = 45455,
            sessionAuthToken = "AbCdEfGh12345678"
        )

        val qrBitmap = WifiDirectQrPairingManager.generateQrBitmap(payload, sizePx = 320)
        assertNotNull(qrBitmap)
        assertEquals(320, qrBitmap.width)

        val decoded = WifiDirectQrPairingManager.decodeQrPayloadFromBitmap(qrBitmap)
        assertNotNull(decoded)
        // Bluetooth is Tap-to-Connect ONLY; QR code strips btMac
        assertEquals("", decoded?.btMac)
        assertEquals("DIRECT-XY-Pixel9", decoded?.wifiDirectSsid)
        assertEquals("p2pPassword88", decoded?.wifiDirectPassphrase)
        assertEquals("192.168.49.1", decoded?.groupOwnerIp)
        assertEquals(45455, decoded?.controlPort)
        assertEquals("AbCdEfGh12345678", decoded?.sessionAuthToken)

        router.connectFromQrPayload(decoded!!)
        // Unverified QR scan must not prematurely save the peer on only one side before socket handshake
        assertEquals(null, router.settingsStore.getSavedPeer("node-qrhost"))

        // HandshakeHelloPacket alone does not save the peer before the Host verifies the QR token
        router.processIncomingPacketForTest(
            peerKey = "lan-192.168.49.1",
            btAddress = null,
            fallbackName = "Pixel 9 Host",
            rawPacket = ControlPacket.HandshakeHelloPacket(
                deviceId = "node-qrhost",
                deviceName = "Pixel 9 Host",
                topologyMode = TopologyMode.HOST
            ),
            transport = TransportType.HOTSPOT_AP
        )
        assertEquals(null, router.settingsStore.getSavedPeer("node-qrhost"))

        val qrIntent = router.pendingOutboundPairIntents["node-qrhost"]
        assertNotNull(qrIntent)
        // Once the Host auto-accepts the QR session token and confirms mutual pairing, both sides save
        router.processIncomingPacketForTest(
            peerKey = "lan-192.168.49.1",
            btAddress = null,
            fallbackName = "Pixel 9 Host",
            rawPacket = ControlPacket.PairChallengeResponsePacket(
                sessionId = qrIntent!!.sessionId,
                responderDeviceId = "node-qrhost",
                responderDeviceName = "Pixel 9 Host",
                responderRole = TopologyMode.HOST,
                initiatorNonce = qrIntent.initiatorNonce,
                responderNonce = "nonceB",
                verificationCode = "123456",
                autoAcceptedSavedPeer = true,
                sessionAuthToken = "AbCdEfGh12345678"
            ),
            transport = TransportType.HOTSPOT_AP
        )
        val saved = router.settingsStore.getSavedPeer("node-qrhost")
        assertNotNull(saved)
        assertEquals("", saved?.btMac)
        assertEquals("DIRECT-XY-Pixel9", saved?.savedHotspotSsid)
        assertEquals("p2pPassword88", saved?.savedHotspotPassword)
        assertEquals("AbCdEfGh12345678", saved?.sessionAuthToken)

        router.destroy()
    }

    @Test
    fun `HeartbeatAndSignalMonitor maps 512-byte timed burst RTT into smooth 3-sample EMA percentage`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val monitor = HeartbeatAndSignalMonitor(ctx)

        val burst = monitor.createTimedBurstPing(nowNanoTime = 1_000_000_000L)
        assertEquals(512, burst.payload512B.length)
        assertFalse(burst.isEcho)

        // Verify RTT bracket boundaries:
        // rttMs <= 18 -> 95..100%
        assertTrue(HeartbeatAndSignalMonitor.mapRttMsToStrengthPercent(5L) in 95..100)
        assertEquals(95, HeartbeatAndSignalMonitor.mapRttMsToStrengthPercent(18L))
        // rttMs in 19..60 -> 65..94%
        assertEquals(94, HeartbeatAndSignalMonitor.mapRttMsToStrengthPercent(19L))
        assertEquals(65, HeartbeatAndSignalMonitor.mapRttMsToStrengthPercent(60L))
        // rttMs in 61..150 -> 25..64%
        assertEquals(64, HeartbeatAndSignalMonitor.mapRttMsToStrengthPercent(61L))
        assertEquals(25, HeartbeatAndSignalMonitor.mapRttMsToStrengthPercent(150L))
        // rttMs > 150 -> 10..24%
        assertEquals(24, HeartbeatAndSignalMonitor.mapRttMsToStrengthPercent(151L))
        assertEquals(10, HeartbeatAndSignalMonitor.mapRttMsToStrengthPercent(500L))

        // Verify 3-sample EMA smoothing (alpha = 0.5)
        val echo = monitor.createBurstEcho(burst)
        assertTrue(echo.isEcho)
        // Sample 1: 10ms RTT -> instant ~97%
        val firstPct = monitor.onBurstEchoReceived(
            peerKey = "node-peer1",
            btAddress = "AA:BB:CC:DD:EE:11",
            echoPacket = echo,
            receivedNanoTime = 1_000_000_000L + 10_000_000L
        )
        assertTrue(firstPct in 95..100)

        // Sample 2: sudden spike to 120ms RTT -> EMA prevents erratic jump straight to 38%
        val secondPct = monitor.recordMeasuredRtt(
            peerKey = "node-peer1",
            btAddress = "AA:BB:CC:DD:EE:11",
            rttMs = 120L
        )
        assertTrue(secondPct in 60..75)
        assertEquals(secondPct, monitor.getPeerBtSignalPercent("AA:BB:CC:DD:EE:11"))
    }

    @Test
    fun `Wake-on-Demand queues Calls, SMS, and Files when Default Device is asleep and flushes upon reconnect`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)
        router.settingsStore.setWakeOnDemandCommandsEnabled(true)
        router.settingsStore.setBackgroundAutoReconnectDefault(true)

        // Seed a verified Default Device that is currently offline/asleep
        val testSecret = "sleephost-pairwise-secret-hex"
        router.settingsStore.upsertSavedPeer(
            SavedPeerRecord(
                deviceId = "node-sleephost",
                customName = "Sleeping SIM Host",
                btMac = "AA:BB:CC:DD:EE:77",
                lastIp = "192.168.1.77",
                hasSimCard = true,
                topologyMode = TopologyMode.HOST,
                isDefault = true,
                pairwiseSecretHex = testSecret
            )
        )
        assertEquals(0, router.peers.value.size)
        assertEquals(0, router.pendingWakeCommandCountForTest())

        // Send Call, SMS, and Remote File directory listing while disconnected -> queued for wake
        val callQueued = router.sendPacket(
            ControlPacket.CallActionCommand(
                cmd = CallActionType.DIAL,
                dialNumber = "+15550199"
            )
        )
        val smsQueued = router.sendPacket(
            ControlPacket.SendSmsCommand(
                recipient = "+15550199",
                body = "Wake up and send SMS"
            )
        )
        val filesQueued = router.sendPacket(
            ControlPacket.BtFileListPacket(
                requestPath = "/storage/emulated/0"
            )
        )
        assertTrue(callQueued)
        assertTrue(smsQueued)
        assertTrue(filesQueued)
        assertEquals(3, router.pendingWakeCommandCountForTest())

        // Unverified HandshakeHelloPacket alone must NOT flush queued wake commands
        router.processIncomingPacketForTest(
            peerKey = "node-sleephost",
            btAddress = "AA:BB:CC:DD:EE:77",
            fallbackName = "Sleeping SIM Host",
            rawPacket = ControlPacket.HandshakeHelloPacket(
                deviceId = "node-sleephost",
                deviceName = "Sleeping SIM Host",
                isTablet = false
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        assertEquals(3, router.pendingWakeCommandCountForTest())

        // Once the saved Default Device proves its pairwise secret via PairRequestPacket, the queue flushes
        val sessionId = "wake-pair-1"
        val nonce = "wake-nonce-1"
        val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply {
            init(javax.crypto.spec.SecretKeySpec(testSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        }
        val validHmac = mac.doFinal("$sessionId|$nonce|node-sleephost".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        router.processIncomingPacketForTest(
            peerKey = "node-sleephost",
            btAddress = "AA:BB:CC:DD:EE:77",
            fallbackName = "Sleeping SIM Host",
            rawPacket = ControlPacket.PairRequestPacket(
                sessionId = sessionId,
                initiatorDeviceId = "node-sleephost",
                initiatorDeviceName = "Sleeping SIM Host",
                initiatorRole = TopologyMode.HOST,
                initiatorNonce = nonce,
                savedTokenHmac = validHmac
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        assertEquals(0, router.pendingWakeCommandCountForTest())

        router.settingsStore.removeSavedPeer("node-sleephost")
        router.destroy()
    }

    @Test
    fun `BleRoleBeacon payload fits strictly within 19 bytes and resolves friendly names without raw MAC`() {
        val encoded = BleRoleBeaconAndHandoverManager.encodeServiceData(
            deviceId = "node-abcdef1234",
            deviceName = "Samsung Galaxy S24 Ultra",
            role = TopologyMode.HOST,
            isTablet = false
        )
        assertTrue("BLE service data must be <= 19 bytes to stay inside 31B AD packet", encoded.size <= 19)

        // When scan response provides full friendly name extending short 10B prefix, prefer full friendly name
        val decodedWithScanResp = BleRoleBeaconAndHandoverManager.decodeServiceData(
            raw = encoded,
            macAddress = "AA:BB:CC:DD:EE:10",
            fallbackName = "Samsung Galaxy S24 Ultra",
            rssi = -52
        )
        assertNotNull(decodedWithScanResp)
        assertEquals("Samsung Galaxy S24 Ultra", decodedWithScanResp?.deviceName)
        assertEquals(TopologyMode.HOST, decodedWithScanResp?.role)

        // When fallback is a raw MAC, never display raw MAC as device name
        val decodedWithRawMac = BleRoleBeaconAndHandoverManager.decodeServiceData(
            raw = encoded,
            macAddress = "AA:BB:CC:DD:EE:10",
            fallbackName = "AA:BB:CC:DD:EE:10",
            rssi = -60
        )
        assertNotNull(decodedWithRawMac)
        assertFalse(BleRoleBeaconAndHandoverManager.isRawMacAddress(decodedWithRawMac!!.deviceName))
        assertEquals("Samsung Ga", decodedWithRawMac.deviceName)
    }

    @Test
    fun `initiatePairingWithPeer waits for live socket before PIN and promotes verified peer while rejecting declined peer`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)

        // 1. Initiate pairing -> sets connectingPeerId, does NOT show fake local PIN before live socket!
        router.initiatePairingWithPeer(
            peerDeviceId = "node-livepeer",
            peerDeviceName = "OnePlus 13",
            peerRole = TopologyMode.HOST,
            transport = TransportType.LAN_MDNS,
            ipAddress = ""
        )
        assertEquals("node-livepeer", router.connectingPeerId.value)
        assertNull(router.health.value.pendingPairingSession)
        assertTrue(router.peers.value.isEmpty())

        // 2. Unsolicited/mismatched PairChallengeResponsePacket(autoAcceptedSavedPeer = true) for unsaved peer
        // must NOT silently promote; it drops to explicit 6-digit PIN verification
        router.processIncomingPacketForTest(
            peerKey = "node-livepeer",
            rawPacket = ControlPacket.PairChallengeResponsePacket(
                sessionId = "pair-auto",
                responderDeviceId = "node-livepeer",
                responderDeviceName = "OnePlus 13",
                responderRole = TopologyMode.HOST,
                initiatorNonce = "1111",
                responderNonce = "2222",
                verificationCode = "654321",
                autoAcceptedSavedPeer = true,
                sessionAuthToken = "tok-oneplus"
            ),
            transport = TransportType.LAN_MDNS
        )
        assertTrue(router.peers.value.isEmpty())
        assertNotNull(router.health.value.pendingPairingSession)
        val pendingSessionId = router.health.value.pendingPairingSession!!.sessionId

        // 2b. Matching PairConfirmPacket(accepted = true) for the active pending session promotes peer
        router.processIncomingPacketForTest(
            peerKey = "node-livepeer",
            rawPacket = ControlPacket.PairConfirmPacket(
                sessionId = pendingSessionId,
                senderDeviceId = "node-livepeer",
                senderDeviceName = "OnePlus 13",
                senderRole = TopologyMode.HOST,
                accepted = true,
                verificationCode = router.health.value.pendingPairingSession!!.verificationCode,
                sessionAuthToken = "tok-oneplus"
            ),
            transport = TransportType.LAN_MDNS
        )
        assertNull(router.connectingPeerId.value)
        assertNull(router.health.value.pendingPairingSession)
        assertEquals(1, router.peers.value.size)
        assertEquals("node-livepeer", router.peers.value.first().deviceId)
        assertNotNull(router.settingsStore.getSavedPeer("node-livepeer"))

        // 3. Declined PairConfirmPacket does NOT leak into connectedPeers
        router.processIncomingPacketForTest(
            peerKey = "node-declined",
            rawPacket = ControlPacket.PairConfirmPacket(
                sessionId = "pair-decline",
                senderDeviceId = "node-declined",
                senderDeviceName = "Stranger Phone",
                senderRole = TopologyMode.RECEIVER,
                accepted = false,
                verificationCode = "000000"
            ),
            transport = TransportType.LAN_MDNS
        )
        assertTrue(router.peers.value.none { it.deviceId == "node-declined" })

        // 4. LanDiscoveryAndTcpTransport allows pairing control packets pre-auth
        assertTrue(
            LanDiscoveryAndTcpTransport.isPairingControlPacket(
                ControlPacket.PairRequestPacket("s1", "a", "A", TopologyMode.HOST, "n1", TransportType.LAN_MDNS)
            )
        )
        assertTrue(
            LanDiscoveryAndTcpTransport.isPairingControlPacket(
                ControlPacket.PairChallengeResponsePacket("s1", "b", "B", TopologyMode.RECEIVER, "n1", "n2", "123456")
            )
        )
        assertTrue(
            LanDiscoveryAndTcpTransport.isPairingControlPacket(
                ControlPacket.PairConfirmPacket("s1", "b", "B", TopologyMode.RECEIVER, true, "123456")
            )
        )

        router.settingsStore.removeSavedPeer("node-livepeer")
        router.destroy()
    }

    @Test
    fun `Asn1DerCertBuilder sets ECDSA digitalSignature-only KeyUsage and backdates notBefore by 365 days`() {
        val kpg = java.security.KeyPairGenerator.getInstance("EC")
        kpg.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val now = java.util.Date()

        val cert = com.omni.bridge.security.Asn1DerCertBuilder.buildSelfSignedEcCert(
            subjectCn = "Bridge-Node-Test",
            keyPair = kp
        )

        val keyUsage = cert.keyUsage
        assertNotNull("Certificate must include KeyUsage extension", keyUsage)
        assertTrue("digitalSignature (bit 0) must be set for ECDSA mTLS", keyUsage!![0])
        assertFalse("keyEncipherment (bit 2) must NOT be set on EC P-256 certificates (RFC 5480)", keyUsage[2])
        cert.verify(kp.public)
        assertTrue("notBefore should be backdated ~365 days for offline clock skew tolerance", cert.notBefore.before(java.util.Date(now.time - 300L * 86_400_000L)))
    }

    @Test
    fun `BleRoleBeacon encodeServiceDataV2 preserves 10-byte inline friendly name when scan-response is unavailable`() {
        val fallbackV2 = BleRoleBeaconAndHandoverManager.encodeServiceDataV2(
            deviceId = "node-abcdef1234",
            deviceName = "Realme GT 6 Pro",
            role = TopologyMode.RECEIVER,
            isTablet = false,
            l2capPsm = 129,
            blindTag = null,
            maxInlineNameBytes = 10
        )
        assertTrue(
            "Fallback V2 service data without blindTag must stay <= 22 bytes",
            fallbackV2.size <= BleRoleBeaconAndHandoverManager.MAX_SERVICE_DATA_V2_BYTES
        )
        val decoded = BleRoleBeaconAndHandoverManager.decodeServiceData(
            raw = fallbackV2,
            macAddress = "55:44:33:22:11:00",
            fallbackName = "",
            rssi = -55
        )
        assertNotNull(decoded)
        assertEquals("Realme GT", decoded?.deviceName)
        assertEquals(129, decoded?.l2capPsm)
        assertEquals(TopologyMode.RECEIVER, decoded?.role)
    }

    @Test
    fun `RfcommFrameMux negotiate triggers timeout callback and fails closed on stalled input stream`() {
        val pipedIn = java.io.PipedInputStream()
        val pipedOut = java.io.PipedOutputStream(pipedIn)
        val sinkOut = java.io.ByteArrayOutputStream()
        var timeoutClosed = false

        val startMs = System.currentTimeMillis()
        val thrown = runCatching {
            com.omni.bridge.transport.RfcommFrameMux.negotiate(
                rawInput = pipedIn,
                rawOutput = sinkOut,
                linkKey = null,
                isInitiator = true,
                negotiationTimeoutMs = 250L,
                onTimeoutClose = {
                    timeoutClosed = true
                    runCatching { pipedIn.close() }
                    runCatching { pipedOut.close() }
                }
            )
        }.exceptionOrNull()
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue("Timeout watchdog must invoke onTimeoutClose when remote peer does not send magic header", timeoutClosed)
        assertTrue(
            "Stalled stream must fail closed with SecurityException instead of falling back to plaintext (got $thrown)",
            thrown is SecurityException
        )
        assertTrue("Negotiation should unblock promptly after 250ms timeout", elapsedMs < 3_000L)
    }

    @Test
    fun `BluetoothRfcommTransport deduplicates rotating BLE RPAs into a single row and prunes powered-off devices`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)
        val bt = router.bluetoothTransport

        val t0 = System.currentTimeMillis() - 3_500L
        // Same physical Android 8 Host rotates its BLE RPA three times with different RSSI values
        bt.upsertBleBeaconPeer(
            macAddress = "41:AA:11:22:33:01",
            deviceName = "Asus ASUS_X00RD",
            rssi = -78,
            peerDeviceId = "node-asus01",
            advertisedRole = TopologyMode.HOST,
            l2capPsm = 0,
            seenAtEpochMs = t0
        )
        bt.upsertBleBeaconPeer(
            macAddress = "52:BB:11:22:33:02",
            deviceName = "Asus ASUS_X00RD",
            rssi = -72,
            peerDeviceId = "node-asus01",
            advertisedRole = TopologyMode.HOST,
            l2capPsm = 0,
            seenAtEpochMs = t0 + 1_500L
        )
        bt.upsertBleBeaconPeer(
            macAddress = "63:CC:11:22:33:03",
            deviceName = "ASUS_X00RD",
            rssi = -64,
            peerDeviceId = "node-asus01",
            advertisedRole = TopologyMode.HOST,
            l2capPsm = 0,
            seenAtEpochMs = t0 + 3_000L
        )

        val entries = bt.discoveredDevices.value
        assertEquals("Rotating BLE RPAs for same Host must collapse into 1 row, never 3", 1, entries.size)
        val single = entries.first()
        assertEquals("63:CC:11:22:33:03", single.bleMacAddress)
        assertTrue(single.isBleRpaOnly)
        assertEquals(-64, single.rssi)

        // With preferClassicOnly = true (Android 8 Host with l2capPsm == 0), BLE RPA must NOT be returned
        assertNull(
            "Must not dial random BLE RPA when Classic MAC is required",
            bt.findMacByDeviceIdOrName("node-asus01", "Asus ASUS_X00RD", preferClassicOnly = true)
        )

        // When Host is powered off and stops advertising for > 8s, pruneStaleDiscoveredDevices removes it
        bt.pruneStaleDiscoveredDevices(nowMs = t0 + 15_000L)
        assertTrue("Powered-off device must vanish from Nearby Hosts list", bt.discoveredDevices.value.isEmpty())

        router.destroy()
    }

    @Test
    fun `BluetoothRfcommTransport matches manufacturer-prefixed and short Bluetooth names and device IDs`() {
        assertTrue(BluetoothRfcommTransport.namesLikelySameDevice("Asus ASUS_X00RD", "ASUS_X00RD"))
        assertTrue(BluetoothRfcommTransport.namesLikelySameDevice("ASUS_X00RD", "Asus ASUS_X00RD"))
        assertTrue(BluetoothRfcommTransport.namesLikelySameDevice("Samsung Galaxy S24", "Samsung Ga"))
        assertFalse(BluetoothRfcommTransport.namesLikelySameDevice("Pixel 9 Pro", "ASUS_X00RD"))
        assertFalse(BluetoothRfcommTransport.namesLikelySameDevice("AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF"))

        assertTrue(BluetoothRfcommTransport.deviceIdsMatch("node-a1b2c3d4", "node-a1b2c3"))
        assertTrue(BluetoothRfcommTransport.deviceIdsMatch("node-a1b2c3", "node-a1b2c3d4"))
        assertFalse(BluetoothRfcommTransport.deviceIdsMatch("node-a1b2c3d4", "node-ffff0000"))
        assertFalse(BluetoothRfcommTransport.deviceIdsMatch("", "node-a1b2c3d4"))
    }

    @Test
    fun `BluetoothRfcommTransport merges delayed Classic inquiry hit with existing BLE RPA into single row`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)
        val bt = router.bluetoothTransport

        val now = System.currentTimeMillis()
        // Step 1: Android 8 Host is initially seen only via rotating BLE RPA
        bt.upsertBleBeaconPeer(
            macAddress = "41:AA:11:22:33:99",
            deviceName = "Asus ASUS_X00RD",
            rssi = -70,
            peerDeviceId = "node-asus08",
            advertisedRole = TopologyMode.HOST,
            l2capPsm = 0,
            seenAtEpochMs = now
        )
        assertEquals(1, bt.discoveredDevices.value.size)
        assertTrue(bt.discoveredDevices.value.first().isBleRpaOnly)

        // Step 2: Delayed Classic ACTION_NAME_CHANGED / inquiry resolves real Classic BR/EDR MAC
        bt.upsertClassicInquiryHit(
            classicMac = "BC:EE:7B:11:22:33",
            deviceName = "ASUS_X00RD",
            rssi = -58,
            supportsUuid = true,
            nowMs = now + 400L
        )

        val entries = bt.discoveredDevices.value
        assertEquals("Classic inquiry hit must merge with BLE RPA into 1 row", 1, entries.size)
        val merged = entries.first()
        assertEquals("BC:EE:7B:11:22:33", merged.classicMacAddress)
        assertEquals("41:AA:11:22:33:99", merged.bleMacAddress)
        assertEquals("node-asus08", merged.peerDeviceId)
        assertFalse(merged.isBleRpaOnly)
        assertEquals(
            "BC:EE:7B:11:22:33",
            bt.findMacByDeviceIdOrName("node-asus08", "Asus ASUS_X00RD", preferClassicOnly = true)
        )

        router.destroy()
    }

    @Test
    fun `WifiDirectQrPairingManager preserves btMac and l2capPsm for Bluetooth QR mode`() {
        val payload = ControlPacket.QrPairingPayload(
            deviceId = "node-bt8host",
            deviceName = "ASUS_X00RD",
            btMac = "BC:EE:7B:11:22:33",
            l2capPsm = 128,
            qrTransportMode = QrTransportMode.BLUETOOTH,
            topologyMode = TopologyMode.HOST,
            sessionAuthToken = "BtToken123456789"
        )
        val bmp = WifiDirectQrPairingManager.generateQrBitmap(payload, sizePx = 320)
        assertNotNull(bmp)
        val decoded = WifiDirectQrPairingManager.decodeQrPayloadFromBitmap(bmp!!)
        assertNotNull(decoded)
        assertEquals("BC:EE:7B:11:22:33", decoded?.btMac)
        assertEquals(128, decoded?.l2capPsm)
        assertEquals(QrTransportMode.BLUETOOTH, decoded?.qrTransportMode)
        assertEquals("BtToken123456789", decoded?.sessionAuthToken)
    }

    @Test
    fun `PEER_SERVICE_STOPPED adds peer to dormantStoppedPeers and suppresses reconnect retries`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val router = TransportRouter(ctx)

        router.processIncomingPacketForTest(
            peerKey = "node-peer-stop",
            btAddress = "aa:bb:cc:dd:ee:99",
            fallbackName = "Peer Stop",
            rawPacket = ControlPacket.PairRequestPacket(
                sessionId = "pair-stop-1",
                initiatorDeviceId = "node-peer-stop",
                initiatorDeviceName = "Peer Stop",
                initiatorRole = TopologyMode.RECEIVER,
                initiatorNonce = "nonce-stop-1",
                transport = TransportType.BLUETOOTH_RFCOMM
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        router.processIncomingPacketForTest(
            peerKey = "node-peer-stop",
            btAddress = "aa:bb:cc:dd:ee:99",
            fallbackName = "Peer Stop",
            rawPacket = ControlPacket.PairConfirmPacket(
                sessionId = "pair-stop-1",
                senderDeviceId = "node-peer-stop",
                senderDeviceName = "Peer Stop",
                senderRole = TopologyMode.RECEIVER,
                accepted = true,
                verificationCode = "654321",
                sessionAuthToken = "tok-stop-1"
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        assertEquals(1, router.peers.value.size)

        router.processIncomingPacketForTest(
            peerKey = "node-peer-stop",
            btAddress = "aa:bb:cc:dd:ee:99",
            fallbackName = "Peer Stop",
            rawPacket = ControlPacket.PeerLifecycleSignalPacket(
                senderDeviceId = "node-peer-stop",
                signal = PeerLifecycleSignal.PEER_SERVICE_STOPPED,
                reason = "Service stopped cleanly"
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )

        assertTrue(router.peers.value.isEmpty())
        val dormant = router.dormantStoppedPeersForTest()
        assertTrue(dormant.contains("node-peer-stop"))
        assertTrue(dormant.contains("AA:BB:CC:DD:EE:99"))
        assertFalse(router.health.value.isAutoHealing)

        router.processIncomingPacketForTest(
            peerKey = "node-peer-stop",
            btAddress = "aa:bb:cc:dd:ee:99",
            fallbackName = "Peer Stop",
            rawPacket = ControlPacket.PeerLifecycleSignalPacket(
                senderDeviceId = "node-peer-stop",
                signal = PeerLifecycleSignal.PEER_RESUMED,
                reason = "Service resumed"
            ),
            transport = TransportType.BLUETOOTH_RFCOMM
        )
        val afterResume = router.dormantStoppedPeersForTest()
        assertFalse(afterResume.contains("node-peer-stop"))
        assertFalse(afterResume.contains("AA:BB:CC:DD:EE:99"))

        router.destroy()
    }

    @Test
    fun `WifiDirectTransport buildLiveBridgePeers excludes unavailable peers and expired dns entries`() {
        val now = 200_000L
        val livePeer = android.net.wifi.p2p.WifiP2pDevice().apply {
            deviceAddress = "02:AA:BB:CC:DD:01"
            deviceName = "Live Tablet"
            status = android.net.wifi.p2p.WifiP2pDevice.AVAILABLE
        }
        val offlineCachedPeer = android.net.wifi.p2p.WifiP2pDevice().apply {
            deviceAddress = "02:AA:BB:CC:DD:02"
            deviceName = "Offline Cached Device"
            status = android.net.wifi.p2p.WifiP2pDevice.UNAVAILABLE
        }
        val failedPeer = android.net.wifi.p2p.WifiP2pDevice().apply {
            deviceAddress = "02:AA:BB:CC:DD:03"
            deviceName = "Failed Peer"
            status = android.net.wifi.p2p.WifiP2pDevice.FAILED
        }

        val livePeers = WifiDirectTransport.buildLiveBridgePeers(
            devices = listOf(livePeer, offlineCachedPeer, failedPeer),
            rolesByAddress = mapOf(
                "02:AA:BB:CC:DD:01" to TopologyMode.HOST,
                "02:AA:BB:CC:DD:99" to TopologyMode.RECEIVER
            ),
            idsByAddress = mapOf(
                "02:AA:BB:CC:DD:01" to "node-live",
                "02:AA:BB:CC:DD:99" to "node-stale-dns"
            ),
            namesByAddress = mapOf(
                "02:AA:BB:CC:DD:01" to "Live Tablet",
                "02:AA:BB:CC:DD:99" to "Stale DNS Peer"
            ),
            dnsSeenAtByAddress = mapOf(
                "02:AA:BB:CC:DD:01" to (now - 2_000L),
                "02:AA:BB:CC:DD:99" to (now - WifiDirectTransport.DNS_SD_STALE_TTL_MS - 5_000L)
            ),
            nowMs = now
        )

        assertEquals(1, livePeers.size)
        assertEquals("02:AA:BB:CC:DD:01", livePeers.first().deviceAddress)
        assertEquals("Live Tablet", livePeers.first().deviceName)
        assertTrue(livePeers.first().isBridgeVerified)
    }
}



