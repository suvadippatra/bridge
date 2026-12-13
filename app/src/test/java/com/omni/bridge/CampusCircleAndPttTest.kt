package com.omni.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.audio.GroupPttFloorArbitrator
import com.omni.bridge.audio.LectureBackfillRequest
import com.omni.bridge.audio.LectureCaptureManager
import com.omni.bridge.audio.PttFloorResolution
import com.omni.bridge.security.BatteryBuddyAlert
import com.omni.bridge.security.FindMyController
import com.omni.bridge.security.LocationConsentChoice
import com.omni.bridge.security.LocationRequestPacket
import com.omni.bridge.security.TrustTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CampusCircleAndPttTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `isPacketAllowedForTier enforces zero-trust boundaries for GROUP_PEER`() {
        val router = TransportRouter(context)
        val coordinator = TransportPacketCoordinator(
            context = context,
            router = router,
            peerMap = ConcurrentHashMap()
        )
        try {
            val deniedForGroupPeer: List<ControlPacket> = listOf(
                ControlPacket.CallActionCommand(cmd = CallActionType.ANSWER),
                ControlPacket.SendSmsCommand(recipient = "+15551234567", body = "Hi"),
                ControlPacket.RemoteInputCommandPacket(senderDeviceId = "peer-1", commandJson = "{}"),
                ControlPacket.BtSmallFileTransferPacket(
                    transferId = "tx-1",
                    fileName = "secret.txt",
                    remotePath = "/sdcard/secret.txt"
                ),
                ControlPacket.RemoteCameraCommand(senderDeviceId = "peer-1", action = "START"),
                ControlPacket.UnknownControlPacket(rawType = "unknown_type")
            )

            for (packet in deniedForGroupPeer) {
                assertFalse(
                    "Expected GROUP_PEER to be denied ${packet::class.simpleName}",
                    coordinator.isPacketAllowedForTier(PeerTrustTier.GROUP_PEER, packet)
                )
                assertTrue(
                    "Expected OWNER_TRUSTED to be allowed ${packet::class.simpleName}",
                    coordinator.isPacketAllowedForTier(PeerTrustTier.OWNER_TRUSTED, packet)
                )
            }

            val allowedForGroupPeer: List<ControlPacket> = listOf(
                ControlPacket.MeshEnvelopePacket(
                    envelopeId = "env-1",
                    originDeviceId = "peer-1",
                    payloadCiphertextBase64 = "cipher"
                ),
                ControlPacket.WalkieTalkieCommand(isActive = true, senderDeviceId = "peer-1"),
                ControlPacket.PttFloorControlPacket(
                    groupId = "grp-1",
                    senderDeviceId = "peer-1",
                    action = PttFloorAction.REQUEST,
                    lamportTs = 1L
                ),
                ControlPacket.LocationRequestPacket(requesterDeviceId = "peer-1", groupId = "grp-1"),
                ControlPacket.LocationSharePacket(
                    senderDeviceId = "peer-1",
                    latitude = 37.422,
                    longitude = -122.084
                ),
                ControlPacket.QuickShareOfferPacket(
                    shareToken = "tok-1",
                    fileName = "notes.pdf",
                    mimeType = "application/pdf",
                    sizeBytes = 1024L,
                    downloadUrl = "http://127.0.0.1:45457/share/tok-1"
                ),
                ControlPacket.LectureBackfillRequest(
                    requesterDeviceId = "peer-1",
                    sessionId = "cs101",
                    fromSequence = 0,
                    toSequence = 10
                )
            )

            for (packet in allowedForGroupPeer) {
                assertTrue(
                    "Expected GROUP_PEER to be allowed ${packet::class.simpleName}",
                    coordinator.isPacketAllowedForTier(PeerTrustTier.GROUP_PEER, packet)
                )
            }
        } finally {
            coordinator.destroy()
            router.destroy()
        }
    }

    @Test
    fun `GroupPttFloorArbitrator resolves lamportTs and deviceId tie-breaks release deny and 15s expiry`() {
        val arbitrator = GroupPttFloorArbitrator()
        val t0 = 1_000_000L

        // Local claims floor at lamportTs = 1
        val localGrant = arbitrator.requestFloor(groupId = "campus-1", localDeviceId = "dev-a", nowMs = t0)
        assertEquals(PttFloorAction.GRANT, localGrant.action)
        assertEquals("dev-a", arbitrator.floorState.value.holderDeviceId)
        assertTrue(arbitrator.canLocalTransmit("dev-a", nowMs = t0 + 1_000L))

        // Peer with same lamportTs=1 but lexicographically higher deviceId ("dev-b" > "dev-a") wins tie-break
        val peerTieWin = arbitrator.onRemoteFloorPacket(
            packet = ControlPacket.PttFloorControlPacket(
                groupId = "campus-1",
                senderDeviceId = "dev-b",
                holderDeviceId = "dev-b",
                action = PttFloorAction.REQUEST,
                lamportTs = 1L
            ),
            localDeviceId = "dev-a",
            nowMs = t0 + 500L
        )
        assertTrue(peerTieWin is PttFloorResolution.YieldedToPeer)
        assertEquals("dev-b", arbitrator.floorState.value.holderDeviceId)
        assertFalse(arbitrator.canLocalTransmit("dev-a", nowMs = t0 + 1_000L))

        // Lower lamportTs or equal lamportTs with lower deviceId ("dev-0" < "dev-b") is denied
        val weakerClaim = arbitrator.onRemoteFloorPacket(
            packet = ControlPacket.PttFloorControlPacket(
                groupId = "campus-1",
                senderDeviceId = "dev-0",
                holderDeviceId = "dev-0",
                action = PttFloorAction.REQUEST,
                lamportTs = 1L
            ),
            localDeviceId = "dev-a",
            nowMs = t0 + 600L
        )
        assertTrue(weakerClaim is PttFloorResolution.Denied)
        assertEquals("dev-b", arbitrator.floorState.value.holderDeviceId)

        // DENY packet leaves current holder intact and returns Denied
        val denyRes = arbitrator.onRemoteFloorPacket(
            packet = ControlPacket.PttFloorControlPacket(
                groupId = "campus-1",
                senderDeviceId = "dev-c",
                action = PttFloorAction.DENY,
                lamportTs = 5L
            ),
            localDeviceId = "dev-a",
            nowMs = t0 + 700L
        )
        assertTrue(denyRes is PttFloorResolution.Denied)
        assertEquals("dev-b", arbitrator.floorState.value.holderDeviceId)

        // 15s MAX_HOLD_MS expiry evicts dev-b
        val afterExpiry = t0 + 500L + GroupPttFloorArbitrator.MAX_HOLD_MS
        assertTrue(arbitrator.isFloorExpired(nowMs = afterExpiry))
        assertTrue(arbitrator.canLocalTransmit("dev-a", nowMs = afterExpiry))
        assertNull(arbitrator.floorState.value.holderDeviceId)

        // Local re-claims and then releases
        arbitrator.requestFloor(groupId = "campus-1", localDeviceId = "dev-a", nowMs = afterExpiry)
        assertEquals("dev-a", arbitrator.floorState.value.holderDeviceId)
        val releasePkt = arbitrator.releaseFloor(groupId = "campus-1", localDeviceId = "dev-a", nowMs = afterExpiry + 100L)
        assertEquals(PttFloorAction.RELEASE, releasePkt.action)
        assertNull(arbitrator.floorState.value.holderDeviceId)
    }

    @Test
    fun `LectureCaptureManager sanitizes sessionId against path traversal and bounds backfill`() {
        assertEquals("etc_passwd", LectureCaptureManager.sanitizeSessionId("../../etc/passwd"))
        assertEquals("secret", LectureCaptureManager.sanitizeSessionId("..\\..\\secret"))
        assertEquals("lecture_default", LectureCaptureManager.sanitizeSessionId("   "))
        assertEquals("lecture_default", LectureCaptureManager.sanitizeSessionId(".."))
        assertEquals(64, LectureCaptureManager.sanitizeSessionId("a".repeat(120)).length)

        val manager = LectureCaptureManager(context)
        val sanitized = LectureCaptureManager.sanitizeSessionId("CS-101/../../evil")
        val sessionDir = File(File(context.filesDir, "lectures"), sanitized)
        sessionDir.mkdirs()
        try {
            // Create 520 encrypted chunk files (0..519)
            for (seq in 0L until 520L) {
                File(sessionDir, String.format("chunk_%06d.enc", seq)).writeBytes(byteArrayOf(1, 2, 3))
            }

            // Negative fromSeq or inverted range returns 0
            assertEquals(0, manager.serveBackfill(LectureBackfillRequest(sanitized, -1L, 5L)) {})
            assertEquals(0, manager.serveBackfill(LectureBackfillRequest(sanitized, 10L, 5L)) {})

            // Requesting 0..1000 is strictly bounded to MAX_BACKFILL_RANGE (500)
            val servedSeqs = mutableListOf<Long>()
            val count = manager.serveBackfill(
                LectureBackfillRequest(sessionId = "CS-101/../../evil", fromSeq = 0L, toSeq = 1000L)
            ) { chunk ->
                assertEquals(sanitized, chunk.sessionId)
                servedSeqs.add(chunk.seq)
            }
            assertEquals(LectureCaptureManager.MAX_BACKFILL_RANGE.toInt(), count)
            assertEquals(500, servedSeqs.size)
            assertEquals(0L, servedSeqs.first())
            assertEquals(499L, servedSeqs.last())
        } finally {
            sessionDir.deleteRecursively()
            manager.release()
        }
    }

    @Test
    fun `FindMyController enforces location consent choices and BatteryBuddy thresholds`() {
        val controller = FindMyController(
            context = context,
            localDeviceIdProvider = { "local-phone" },
            localDeviceNameProvider = { "Pixel Test" }
        )
        val t0 = 2_000_000L

        // Allow Once emits packet without persisting timed consent
        val req1 = LocationRequestPacket(
            requestId = "req-once",
            requesterDeviceId = "peer-1",
            trustTier = TrustTier.GROUP_TRUSTED,
            requestedAtMs = t0
        )
        controller.onIncomingLocationRequest(req1)
        val oncePacket = controller.respondToLocationRequest(
            requestId = "req-once",
            choice = LocationConsentChoice.ALLOW_ONCE,
            latitude = 37.42,
            longitude = -122.08,
            nowMs = t0
        )
        assertNotNull(oncePacket)
        assertEquals(LocationConsentChoice.ALLOW_ONCE, oncePacket?.consentChoice)
        assertFalse(controller.hasActiveLocationConsent("peer-1", nowMs = t0 + 1_000L))

        // Share 15m grants active consent for 15 minutes and expires afterward
        val req2 = LocationRequestPacket(
            requestId = "req-15m",
            requesterDeviceId = "peer-2",
            trustTier = TrustTier.GROUP_TRUSTED,
            requestedAtMs = t0
        )
        controller.onIncomingLocationRequest(req2)
        val timedPacket = controller.respondToLocationRequest(
            requestId = "req-15m",
            choice = LocationConsentChoice.SHARE_15M,
            latitude = 37.42,
            longitude = -122.08,
            nowMs = t0
        )
        assertNotNull(timedPacket)
        assertEquals(t0 + FindMyController.SHARE_15M_DURATION_MS, timedPacket?.expiresAtMs)
        assertTrue(controller.hasActiveLocationConsent("peer-2", nowMs = t0 + 60_000L))
        assertFalse(
            controller.hasActiveLocationConsent(
                "peer-2",
                nowMs = t0 + FindMyController.SHARE_15M_DURATION_MS + 1L
            )
        )

        // Deny returns null and clears any active timed consent
        val req3 = LocationRequestPacket(
            requestId = "req-deny",
            requesterDeviceId = "peer-3",
            trustTier = TrustTier.GROUP_TRUSTED,
            requestedAtMs = t0
        )
        controller.onIncomingLocationRequest(req3)
        controller.respondToLocationRequest(
            requestId = "req-deny",
            choice = LocationConsentChoice.SHARE_15M,
            latitude = 37.42,
            longitude = -122.08,
            nowMs = t0
        )
        assertTrue(controller.hasActiveLocationConsent("peer-3", nowMs = t0 + 1_000L))

        val req3Deny = LocationRequestPacket(
            requestId = "req-deny-2",
            requesterDeviceId = "peer-3",
            trustTier = TrustTier.GROUP_TRUSTED,
            requestedAtMs = t0 + 2_000L
        )
        controller.onIncomingLocationRequest(req3Deny)
        val denyPacket = controller.respondToLocationRequest(
            requestId = "req-deny-2",
            choice = LocationConsentChoice.DENY,
            nowMs = t0 + 2_000L
        )
        assertNull(denyPacket)
        assertFalse(controller.hasActiveLocationConsent("peer-3", nowMs = t0 + 2_000L))

        // Battery Buddy thresholds
        assertEquals(
            BatteryBuddyAlert.LOW_BATTERY_UNDER_15,
            controller.evaluateBatteryBuddyAlert(batteryPct = 14, isCharging = false)
        )
        assertEquals(
            BatteryBuddyAlert.NONE,
            controller.evaluateBatteryBuddyAlert(batteryPct = 15, isCharging = false)
        )
        assertEquals(
            BatteryBuddyAlert.CHARGE_LIMIT_80,
            controller.evaluateBatteryBuddyAlert(batteryPct = 85, isCharging = true)
        )
        assertEquals(
            BatteryBuddyAlert.FULLY_CHARGED_100,
            controller.evaluateBatteryBuddyAlert(batteryPct = 100, isCharging = true)
        )
        assertEquals(
            BatteryBuddyAlert.NONE,
            controller.evaluateBatteryBuddyAlert(
                batteryPct = 10,
                isCharging = false,
                alertBelow15Enabled = false
            )
        )
    }
}
