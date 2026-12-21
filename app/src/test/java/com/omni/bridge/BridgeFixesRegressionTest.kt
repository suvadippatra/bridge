package com.omni.bridge

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.transport.DiscoveredTempBroadcast
import com.omni.bridge.transport.TempBroadcastKind
import com.omni.bridge.transport.TempNearbyBroadcastEngine
import com.omni.bridge.ui.TouchpadDeltaCoalescer
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.MaterialThemePalette
import com.omni.bridge.ui.theme.NotificationThemeResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BridgeFixesRegressionTest {

    @Test
    fun `notification theme resolver returns distinct non-zero ARGB accents for all palettes and modes`() {
        val lightColors = MaterialThemePalette.entries.map { palette ->
            NotificationThemeResolver.resolvePalettePrimaryArgb(palette, useDark = false)
        }
        val darkColors = MaterialThemePalette.entries.map { palette ->
            NotificationThemeResolver.resolvePalettePrimaryArgb(palette, useDark = true)
        }

        lightColors.forEach { argb -> assertNotEquals(0, argb) }
        darkColors.forEach { argb -> assertNotEquals(0, argb) }
        assertEquals(MaterialThemePalette.entries.size, lightColors.toSet().size)
        assertEquals(MaterialThemePalette.entries.size, darkColors.toSet().size)

        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = context.getSharedPreferences(BridgeSettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("theme_mode", AppThemeMode.DAY.name)
            .putBoolean("dynamic_color_enabled", false)
            .putString("material_theme_palette", MaterialThemePalette.EMERALD.name)
            .commit()

        assertEquals(
            NotificationThemeResolver.resolvePalettePrimaryArgb(MaterialThemePalette.EMERALD, useDark = false),
            NotificationThemeResolver.resolveAccentArgb(context)
        )

        prefs.edit()
            .putString("theme_mode", AppThemeMode.NIGHT.name)
            .putString("material_theme_palette", MaterialThemePalette.WARM_COPPER.name)
            .commit()

        assertEquals(
            NotificationThemeResolver.resolvePalettePrimaryArgb(MaterialThemePalette.WARM_COPPER, useDark = true),
            NotificationThemeResolver.resolveAccentArgb(context)
        )
    }

    @Test
    fun `personal data sync manager isolates peer call logs, replaces stale rows on page 0, and clears all caches`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = PersonalDataSyncManager(
            context = context,
            localDeviceIdProvider = { "local-receiver" },
            onSendPacket = { true }
        )
        manager.clearAllPeerCaches()

        manager.setActivePeerId("peer-a")
        manager.onRemoteCallHistoryReceived(
            ControlPacket.CallHistorySyncPacket(
                entries = listOf(
                    CallLogRecord(
                        id = 101L,
                        number = "+15550001",
                        cachedName = "Alice",
                        callType = CallLogEntryType.INCOMING,
                        timestampMs = 1_700_000_100_000L,
                        durationSec = 42L,
                        simSlotIndex = 0
                    ),
                    CallLogRecord(
                        id = 0L,
                        number = "+15559999",
                        cachedName = "Invalid Zero Id",
                        callType = CallLogEntryType.MISSED,
                        timestampMs = 1_700_000_100_500L,
                        durationSec = 0L
                    ),
                    CallLogRecord(
                        id = 102L,
                        number = "+15558888",
                        cachedName = "Invalid Zero Timestamp",
                        callType = CallLogEntryType.OUTGOING,
                        timestampMs = 0L,
                        durationSec = 10L
                    )
                ),
                syncedAtMs = 1_700_000_200_000L,
                pageOffset = 0,
                hasMore = false,
                sourceDeviceId = "peer-a"
            )
        )

        assertEquals(1, manager.state.value.callHistory.size)
        assertEquals(101L, manager.state.value.callHistory.first().id)

        // Fresh page-0 snapshot must replace old rows rather than accumulating deleted/stale entries
        manager.onRemoteCallHistoryReceived(
            ControlPacket.CallHistorySyncPacket(
                entries = listOf(
                    CallLogRecord(
                        id = 205L,
                        number = "+15550002",
                        cachedName = "Bob",
                        callType = CallLogEntryType.OUTGOING,
                        timestampMs = 1_700_000_300_000L,
                        durationSec = 15L,
                        simSlotIndex = 1
                    )
                ),
                syncedAtMs = 1_700_000_400_000L,
                pageOffset = 0,
                hasMore = false,
                sourceDeviceId = "peer-a"
            )
        )
        assertEquals(1, manager.state.value.callHistory.size)
        assertEquals(205L, manager.state.value.callHistory.first().id)

        // Switching to a fresh peer without cached snapshot must clear previous peer's call history
        manager.setActivePeerId("peer-b")
        assertTrue(manager.state.value.callHistory.isEmpty())
        assertEquals("peer-b", manager.state.value.activePeerId)

        // Switching back to peer-a restores its snapshot until clearAllPeerCaches wipes all snapshots
        manager.setActivePeerId("peer-a")
        assertEquals(1, manager.state.value.callHistory.size)

        manager.clearAllPeerCaches()
        assertTrue(manager.state.value.callHistory.isEmpty())
        manager.setActivePeerId("peer-a")
        assertTrue(manager.state.value.callHistory.isEmpty())
    }

    @Test
    fun `temp nearby discovery merges BLE, Wi-Fi Direct, and LAN records preserving direct credentials and UDP audio port`() {
        val bleRecord = DiscoveredTempBroadcast(
            sessionId = "ble-AA:BB:CC",
            senderDeviceId = "ble-AA:BB:CC",
            senderName = "Nearby Device",
            kind = TempBroadcastKind.AUDIO_SHARE,
            title = "Audio Share",
            hostIp = "",
            controlPort = 45454,
            audioUdpPort = MultiSpeakerAudioEngine.UDP_AUDIO_PORT,
            quickShareUrl = "",
            requiresPasscode = false,
            passcodeSalt = "",
            passcodeDigestHex = "",
            memberCount = 1,
            sourceChannel = "BLE",
            lastSeenMs = 1_000L
        )

        val wifiDirectRecord = DiscoveredTempBroadcast(
            sessionId = "sess-42",
            senderDeviceId = "host-42",
            senderName = "Pixel Host",
            kind = TempBroadcastKind.AUDIO_SHARE,
            title = "Living Room Audio",
            hostIp = "192.168.49.1",
            controlPort = 45454,
            audioUdpPort = MultiSpeakerAudioEngine.UDP_AUDIO_PORT,
            quickShareUrl = "",
            requiresPasscode = true,
            passcodeSalt = "salt1234",
            passcodeDigestHex = "digest5678",
            memberCount = 2,
            sourceChannel = "Wi-Fi Direct",
            lastSeenMs = 2_000L,
            wifiDirectSsid = "DIRECT-XY-Bridge",
            wifiDirectPassphrase = "secret-pass",
            wifiDirectPeerAddress = "02:11:22:33:44:55"
        )

        val lanRecord = DiscoveredTempBroadcast(
            sessionId = "sess-42",
            senderDeviceId = "host-42",
            senderName = "Pixel Host",
            kind = TempBroadcastKind.AUDIO_SHARE,
            title = "Living Room Audio",
            hostIp = "192.168.1.44",
            controlPort = 45454,
            audioUdpPort = MultiSpeakerAudioEngine.UDP_AUDIO_PORT,
            quickShareUrl = "http://192.168.1.44:45457/temp",
            requiresPasscode = true,
            passcodeSalt = "salt1234",
            passcodeDigestHex = "digest5678",
            memberCount = 3,
            sourceChannel = "LAN",
            lastSeenMs = 3_000L
        )

        val afterWifiDirect = TempNearbyBroadcastEngine.mergeDiscoveredBroadcast(bleRecord, wifiDirectRecord)
        val merged = TempNearbyBroadcastEngine.mergeDiscoveredBroadcast(afterWifiDirect, lanRecord)

        assertEquals("sess-42", merged.sessionId)
        assertEquals("host-42", merged.senderDeviceId)
        assertEquals("Pixel Host", merged.senderName)
        assertEquals("Living Room Audio", merged.title)
        assertEquals("192.168.1.44", merged.hostIp)
        assertEquals("DIRECT-XY-Bridge", merged.wifiDirectSsid)
        assertEquals("secret-pass", merged.wifiDirectPassphrase)
        assertEquals("02:11:22:33:44:55", merged.wifiDirectPeerAddress)
        assertEquals(MultiSpeakerAudioEngine.UDP_AUDIO_PORT, merged.audioUdpPort)
        assertEquals(3, merged.memberCount)
        assertTrue(merged.sourceChannel.contains("BLE"))
        assertTrue(merged.sourceChannel.contains("Wi-Fi Direct"))
        assertTrue(merged.sourceChannel.contains("LAN"))
    }

    @Test
    fun `touchpad delta coalescer batches rapid deltas within 16ms and flushes exact totals without drift`() {
        val coalescer = TouchpadDeltaCoalescer(intervalMs = 16L)

        // First movement emits immediately so pointer latency starts at 0ms
        val first = coalescer.accumulate(2.5f, -1.5f, nowMs = 100L)
        assertNotNull(first)
        assertEquals(2.5f, first!!.first, 0.0001f)
        assertEquals(-1.5f, first.second, 0.0001f)

        // Subsequent movements within 16ms window are coalesced
        assertNull(coalescer.accumulate(1.25f, 3.0f, nowMs = 104L))
        assertNull(coalescer.accumulate(2.75f, -0.5f, nowMs = 110L))

        // At >= 16ms elapsed, accumulated deltas emit as a single burst
        val batched = coalescer.accumulate(1.0f, 2.5f, nowMs = 116L)
        assertNotNull(batched)
        assertEquals(5.0f, batched!!.first, 0.0001f)
        assertEquals(5.0f, batched.second, 0.0001f)

        // Remainder flushes cleanly on finger lift with zero drift
        assertNull(coalescer.accumulate(-3.5f, 4.25f, nowMs = 120L))
        val flushed = coalescer.flush(nowMs = 122L)
        assertNotNull(flushed)
        assertEquals(-3.5f, flushed!!.first, 0.0001f)
        assertEquals(4.25f, flushed.second, 0.0001f)

        // Subsequent flush returns null once drained
        assertNull(coalescer.flush(nowMs = 125L))
    }

    @Test
    fun `first-time unpaired TCP HandshakeHello stays open for PairRequest and PairConfirm while blocking unauthenticated data packets`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val received = CopyOnWriteArrayList<ControlPacket>()
        val pairConfirmLatch = CountDownLatch(1)
        val discoveredEndpoints = CopyOnWriteArrayList<String>()

        val freePort = ServerSocket(0).use { it.localPort }
        val server = LanDiscoveryAndTcpTransport(
            context = context,
            scope = scope,
            localDeviceId = "host-node-1",
            localDeviceName = "Host Pixel",
            peerAuthVerifier = { _, _ -> false }, // Simulates unpaired peer not yet saved
            onPeerEndpointDiscovered = { peerId, _, _, _ -> discoveredEndpoints.add(peerId) },
            onPacketReceived = { _, packet, _ ->
                received.add(packet)
                if (packet is ControlPacket.PairConfirmPacket && packet.accepted) {
                    pairConfirmLatch.countDown()
                }
            },
            onPeerDisconnected = { _, _ -> },
            customTcpPort = freePort
        )

        try {
            server.start(hubMode = true, topologyMode = TopologyMode.HOST)
            Thread.sleep(200L)

            // 1. First-time unpaired peer sends HandshakeHello -> PairRequest -> PairConfirm(accepted=true)
            Socket("127.0.0.1", freePort).use { client ->
                val writer = BufferedWriter(OutputStreamWriter(client.getOutputStream()))
                val hello = ControlPacket.HandshakeHelloPacket(
                    deviceId = "receiver-new-1",
                    deviceName = "New Tablet",
                    isTablet = true,
                    topologyMode = TopologyMode.RECEIVER
                )
                writer.write(PacketCodec.encodePacket(hello))
                writer.newLine()
                writer.flush()

                val pairReq = ControlPacket.PairRequestPacket(
                    sessionId = "sess-1",
                    initiatorDeviceId = "receiver-new-1",
                    initiatorDeviceName = "New Tablet",
                    initiatorRole = TopologyMode.RECEIVER,
                    initiatorNonce = "nonce1234"
                )
                writer.write(PacketCodec.encodePacket(pairReq))
                writer.newLine()
                writer.flush()

                val confirm = ControlPacket.PairConfirmPacket(
                    sessionId = "sess-1",
                    senderDeviceId = "receiver-new-1",
                    senderDeviceName = "New Tablet",
                    accepted = true,
                    verificationCode = "123456"
                )
                writer.write(PacketCodec.encodePacket(confirm))
                writer.newLine()
                writer.flush()

                assertTrue(
                    "PairConfirm must be delivered over the same socket after unpaired HandshakeHello",
                    pairConfirmLatch.await(3, TimeUnit.SECONDS)
                )
            }

            assertTrue(received.any { it is ControlPacket.HandshakeHelloPacket })
            assertTrue(received.any { it is ControlPacket.PairRequestPacket })
            assertTrue(received.any { it is ControlPacket.PairConfirmPacket && it.accepted })
            assertFalse(
                "Unauthenticated peer must not trigger onPeerEndpointDiscovered before auth",
                discoveredEndpoints.contains("receiver-new-1")
            )

            // 2. Unauthenticated socket sending non-pairing sensitive packet must be blocked immediately
            val blockedReceivedCountBefore = received.count { it is ControlPacket.RemoteInputCommandPacket }
            Socket("127.0.0.1", freePort).use { attacker ->
                val writer = BufferedWriter(OutputStreamWriter(attacker.getOutputStream()))
                writer.write(
                    PacketCodec.encodePacket(
                        ControlPacket.HandshakeHelloPacket(
                            deviceId = "unpaired-attacker",
                            deviceName = "Rogue",
                            topologyMode = TopologyMode.RECEIVER
                        )
                    )
                )
                writer.newLine()
                writer.write(
                    PacketCodec.encodePacket(
                        ControlPacket.RemoteInputCommandPacket(
                            commandJson = """{"type":"tap","x":0.5,"y":0.5}"""
                        )
                    )
                )
                writer.newLine()
                writer.flush()
                Thread.sleep(250L)
            }
            val blockedReceivedCountAfter = received.count { it is ControlPacket.RemoteInputCommandPacket }
            assertEquals(blockedReceivedCountBefore, blockedReceivedCountAfter)
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun `peer capability matrix serializes hasAccessibilityControl accurately`() {
        val matrix = PeerCapabilityMatrix(
            hasNotificationAccess = true,
            hasAccessibilityControl = true
        )
        val encoded = PacketCodec.encodePacket(
            ControlPacket.HandshakeHelloPacket(
                deviceId = "host-acc-1",
                deviceName = "Host",
                capabilities = matrix
            )
        )
        val decoded = PacketCodec.decodePacket(encoded) as ControlPacket.HandshakeHelloPacket
        assertTrue(decoded.capabilities.hasAccessibilityControl)
        assertTrue(decoded.capabilities.hasNotificationAccess)

        val defaultMatrix = PeerCapabilityMatrix()
        assertFalse(defaultMatrix.hasAccessibilityControl)
    }

    @Test
    fun `TransportSwitchCommand serializes and deserializes cleanly for Wi-Fi and Bluetooth handovers`() {
        val toWifi = ControlPacket.TransportSwitchCommand(
            requesterDeviceId = "receiver-1",
            requesterDeviceName = "Galaxy Tab",
            targetTransport = TransportType.LAN_MDNS,
            requesterLanIp = "192.168.1.42",
            requesterTcpPort = 45454,
            requesterHttpPort = 45457,
            preferWifiDirect = false,
            reason = "chat_file_transfer"
        )
        val encoded = PacketCodec.encodePacket(toWifi)
        val decoded = PacketCodec.decodePacket(encoded) as ControlPacket.TransportSwitchCommand
        assertEquals("receiver-1", decoded.requesterDeviceId)
        assertEquals("Galaxy Tab", decoded.requesterDeviceName)
        assertEquals(TransportType.LAN_MDNS, decoded.targetTransport)
        assertEquals("192.168.1.42", decoded.requesterLanIp)
        assertEquals(45454, decoded.requesterTcpPort)
        assertEquals(45457, decoded.requesterHttpPort)
        assertFalse(decoded.preferWifiDirect)
        assertEquals("chat_file_transfer", decoded.reason)

        val toBt = toWifi.copy(targetTransport = TransportType.BLUETOOTH_RFCOMM, reason = "user_switch_bt")
        val decodedBt = PacketCodec.decodePacket(PacketCodec.encodePacket(toBt)) as ControlPacket.TransportSwitchCommand
        assertEquals(TransportType.BLUETOOTH_RFCOMM, decodedBt.targetTransport)
    }

    @Test
    fun `BridgeSettingsStore persists same-Wi-Fi auto-switch and chat file auto-Wi-Fi settings`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val store = BridgeSettingsStore(context)
        assertTrue(store.autoSwitchSameWifiEnabled.value)
        assertTrue(store.chatAutoSwitchWifiForFiles.value)
        assertTrue(store.chatAutoDownloadIncomingFiles.value)

        store.setAutoSwitchSameWifiEnabled(false)
        store.setChatAutoSwitchWifiForFiles(false)
        store.setChatAutoDownloadIncomingFiles(false)

        val reloaded = BridgeSettingsStore(context)
        assertFalse(reloaded.autoSwitchSameWifiEnabled.value)
        assertFalse(reloaded.chatAutoSwitchWifiForFiles.value)
        assertFalse(reloaded.chatAutoDownloadIncomingFiles.value)

        // Restore defaults
        reloaded.setAutoSwitchSameWifiEnabled(true)
        reloaded.setChatAutoSwitchWifiForFiles(true)
        reloaded.setChatAutoDownloadIncomingFiles(true)
    }

    @Test
    fun `WifiDirectQrPairingManager invokes onFailed when group credentials are missing and no LAN IP exists`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val mgr = WifiDirectQrPairingManager(context)
        var joinedCalled = false
        var failedReason: String? = null

        mgr.joinScannedWifiDirectGroup(
            payload = ControlPacket.QrPairingPayload(
                deviceId = "peer-incomplete",
                deviceName = "Peer",
                wifiDirectSsid = "",
                wifiDirectPassphrase = "",
                lanIpv4 = "",
                groupOwnerIp = WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP
            ),
            onGroupJoined = { _, _ -> joinedCalled = true },
            onFailed = { reason -> failedReason = reason }
        )

        assertFalse(joinedCalled)
        assertNotNull(failedReason)
        assertTrue(failedReason!!.isNotBlank())
    }

    @Test
    fun `TempNearbyBroadcastEngine rejects empty-IP BLE-only join cleanly and UniversalCastEngine syncs Temp Cast sinks`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val engine = TempNearbyBroadcastEngine(
            context = context,
            scope = scope,
            localDeviceId = "guest-local-1",
            localDeviceNameProvider = { "Guest Phone" },
            localIpv4Provider = { "192.168.1.50" }
        )
        val castEngine = com.omni.bridge.cast.UniversalCastEngine(
            context = context,
            scope = scope
        )
        try {
            val bleOnly = DiscoveredTempBroadcast(
                sessionId = "ble-only-1",
                senderDeviceId = "ble-only-1",
                senderName = "Nearby Host",
                kind = TempBroadcastKind.CAST_STREAM,
                title = "Cast Display",
                hostIp = "",
                controlPort = 45992,
                audioUdpPort = MultiSpeakerAudioEngine.UDP_AUDIO_PORT,
                quickShareUrl = "",
                requiresPasscode = false,
                passcodeSalt = "",
                passcodeDigestHex = "",
                memberCount = 1,
                sourceChannel = "BLE",
                lastSeenMs = System.currentTimeMillis()
            )
            val result = engine.joinDiscoveredBroadcast(bleOnly)
            assertTrue(result.isFailure)
            assertNull(engine.state.value.activeGuestSession)
            assertFalse(engine.state.value.isJoiningDirectGroup)

            castEngine.syncTempNearbyCastSinks(
                listOf(
                    com.omni.bridge.cast.DiscoveredCastSink(
                        id = "temp-192.168.49.1",
                        friendlyName = "Living Room Tablet",
                        ipAddress = "192.168.49.1",
                        controlPort = com.omni.bridge.cast.UniversalCastEngine.CAST_CONTROL_PORT,
                        rtpPort = com.omni.bridge.cast.UniversalCastEngine.CAST_RTP_PORT,
                        protocol = com.omni.bridge.cast.CastProtocolType.BRIDGE_DIRECT
                    )
                )
            )
            assertTrue(castEngine.uiState.value.discoveredSinks.any { it.ipAddress == "192.168.49.1" })
            castEngine.syncTempNearbyCastSinks(emptyList())
            assertTrue(castEngine.uiState.value.discoveredSinks.none { it.id.startsWith("temp-") })
        } finally {
            engine.stopAll()
            castEngine.stopAll()
            scope.cancel()
        }
    }
}
