package com.omni.bridge

import com.omni.bridge.remote.TouchEdgeGesture
import com.omni.bridge.security.LinkCipherSuite
import com.omni.bridge.security.LinkSeal
import com.omni.bridge.security.ResourceDescriptor
import com.omni.bridge.security.ResourceKind
import com.omni.bridge.security.ResourceTokenSealer
import com.omni.bridge.security.XChaCha20Poly1305Engine
import com.omni.bridge.telephony.SmsProviderChangeBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OmniRemoteEngineAndEncryptionTest {

    @Test
    fun xchacha20Poly1305_sealsAndOpensWith24ByteExtendedNonce() {
        val key = XChaCha20Poly1305Engine.deriveKey32("bridge-xchacha20-master-secret")
        val plaintext = "Bridge Android 9+ & Android 8 E2EE Payload".encodeToByteArray()
        val aad = "packet-header-v1".encodeToByteArray()

        val sealed = XChaCha20Poly1305Engine.seal(key, plaintext, aad)
        assertEquals(plaintext.size + 24 + 16, sealed.size)

        val opened = XChaCha20Poly1305Engine.open(key, sealed, aad)
        assertNotNull(opened)
        assertArrayEquals(plaintext, opened)

        // Tamper with ciphertext byte -> Poly1305 authentication must reject
        val tampered = sealed.copyOf()
        tampered[30] = (tampered[30].toInt() xor 0x55).toByte()
        assertNull(XChaCha20Poly1305Engine.open(key, tampered, aad))
    }

    @Test
    fun xchacha20Poly1305_sealsAndOpensDeterministicFileTransferChunks() {
        val key = XChaCha20Poly1305Engine.deriveKey32("bt-file-transfer-session-key")
        val transferId = "tx-987654"
        val chunk0 = "First encrypted chunk over Bluetooth RFCOMM".encodeToByteArray()
        val chunk1 = "Second encrypted chunk over Bluetooth RFCOMM".encodeToByteArray()

        val sealed0 = XChaCha20Poly1305Engine.sealChunk(key, transferId, 0, chunk0)
        val sealed1 = XChaCha20Poly1305Engine.sealChunk(key, transferId, 1, chunk1)

        assertArrayEquals(chunk0, XChaCha20Poly1305Engine.openChunk(key, transferId, 0, sealed0))
        assertArrayEquals(chunk1, XChaCha20Poly1305Engine.openChunk(key, transferId, 1, sealed1))
        // Wrong chunk index must fail Poly1305 verification
        assertNull(XChaCha20Poly1305Engine.openChunk(key, transferId, 2, sealed0))
    }

    @Test
    fun resourceTokenSealer_sealsAndValidatesFileThumbnailMmsAndContactPhotoTokens() {
        val secretKey = XChaCha20Poly1305Engine.deriveKey32("resource-token-sealer-secret")

        val fileToken = ResourceTokenSealer.sealPath("/storage/emulated/0/DCIM/Camera/IMG_001.jpg", ResourceKind.FILE, secretKey)
        val thumbToken = ResourceTokenSealer.sealThumbnail("/storage/emulated/0/DCIM/Camera/IMG_001.jpg", 96, secretKey)
        val mmsToken = ResourceTokenSealer.sealMmsPart(42L, "image/jpeg", secretKey)
        val photoToken = ResourceTokenSealer.sealContactPhoto(108L, secretKey)

        val openedFile: ResourceDescriptor? = ResourceTokenSealer.openToken(fileToken, secretKey)
        assertNotNull(openedFile)
        assertEquals(ResourceKind.FILE, openedFile?.kind)
        assertEquals("/storage/emulated/0/DCIM/Camera/IMG_001.jpg", openedFile?.target)

        val openedThumb = ResourceTokenSealer.openToken(thumbToken, secretKey)
        assertNotNull(openedThumb)
        assertEquals(ResourceKind.THUMBNAIL, openedThumb?.kind)
        assertEquals(96, openedThumb?.sizePx)

        val openedMms = ResourceTokenSealer.openToken(mmsToken, secretKey)
        assertNotNull(openedMms)
        assertEquals(ResourceKind.MMS_PART, openedMms?.kind)
        assertEquals("42", openedMms?.target)
        assertEquals("image/jpeg", openedMms?.mimeType)

        val openedPhoto = ResourceTokenSealer.openToken(photoToken, secretKey)
        assertNotNull(openedPhoto)
        assertEquals(ResourceKind.CONTACT_PHOTO, openedPhoto?.kind)
        assertEquals("108", openedPhoto?.target)

        // Wrong secret key must return null
        val wrongKey = XChaCha20Poly1305Engine.deriveKey32("wrong-key")
        assertNull(ResourceTokenSealer.openToken(fileToken, wrongKey))
    }

    @Test
    fun linkSeal_supportsBothXChaCha20Poly1305AndAes256GcmBidirectionally() {
        val sharedSecret = "mutual-ecdh-session-secret".encodeToByteArray()

        for (suite in listOf(LinkCipherSuite.XCHACHA20_POLY1305, LinkCipherSuite.AES_256_GCM)) {
            val alice = LinkSeal(
                masterKey = sharedSecret,
                role = com.omni.bridge.security.LinkRole.INITIATOR,
                preferredCipher = suite
            )
            val bob = LinkSeal(
                masterKey = sharedSecret,
                role = com.omni.bridge.security.LinkRole.RESPONDER,
                preferredCipher = suite
            )

            val msg1 = "Frame 1 over ${suite.name}".encodeToByteArray()
            val encrypted1 = alice.seal(msg1)
            val decrypted1 = bob.open(encrypted1)
            assertArrayEquals(msg1, decrypted1)

            val msg2 = "Reply Frame 2 over ${suite.name}".encodeToByteArray()
            val encrypted2 = bob.seal(msg2)
            val decrypted2 = alice.open(encrypted2)
            assertArrayEquals(msg2, decrypted2)
        }
    }

    @Test
    fun peerCapabilityMatrix_resolvesOmniAndroid9PlusVsOreoAdaptive8Engine() {
        val oreo80 = PeerCapabilityMatrix(androidSdkVersion = 26)
        val oreo81 = PeerCapabilityMatrix(androidSdkVersion = 27)
        val pie9 = PeerCapabilityMatrix(androidSdkVersion = 28)
        val android14 = PeerCapabilityMatrix(androidSdkVersion = 34)

        assertEquals(RemoteEngineMode.OREO_ADAPTIVE_8, oreo80.resolvedEngineMode)
        assertEquals(RemoteEngineMode.OREO_ADAPTIVE_8, oreo81.resolvedEngineMode)
        assertEquals(RemoteEngineMode.OMNI_ANDROID_9_PLUS, pie9.resolvedEngineMode)
        assertEquals(RemoteEngineMode.OMNI_ANDROID_9_PLUS, android14.resolvedEngineMode)
        assertEquals(ActiveEncryptionSuite.XCHACHA20_POLY1305_MTLS, android14.encryptionSuite)
    }

    @Test
    fun smsProviderChangeBuffer_coalescesBurstNotificationsWithinDebounceWindow() {
        val counter = AtomicInteger(0)
        val latch = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val buffer = SmsProviderChangeBuffer(
            scope = scope,
            debounceMillis = 120L
        ) {
            counter.incrementAndGet()
            latch.countDown()
        }

        try {
            // Fire 5 rapid ContentObserver change events
            repeat(5) {
                buffer.recordChange(null)
            }
            assertTrue(latch.await(1500, TimeUnit.MILLISECONDS))
            assertEquals(1, counter.get())
        } finally {
            buffer.clear()
            scope.cancel()
        }
    }

    @Test
    fun touchEdgeGesture_classifiesInwardBezelSwipesForBackHomeRecentsAndNotifications() {
        // Left bezel inward swipe -> BACK
        val leftBack = TouchEdgeGesture.classifyNormalizedEdgeSwipe(
            startX = 0.01f,
            startY = 0.50f,
            endX = 0.25f,
            endY = 0.50f,
            durationMs = 180L
        )
        assertEquals(TouchEdgeGesture.BezelAction.BACK, leftBack)

        // Right bezel inward swipe -> BACK
        val rightBack = TouchEdgeGesture.classifyNormalizedEdgeSwipe(
            startX = 0.98f,
            startY = 0.50f,
            endX = 0.72f,
            endY = 0.50f,
            durationMs = 180L
        )
        assertEquals(TouchEdgeGesture.BezelAction.BACK, rightBack)

        // Bottom bezel quick upward swipe (< 28% travel, < 360ms) -> HOME
        val bottomHome = TouchEdgeGesture.classifyNormalizedEdgeSwipe(
            startX = 0.50f,
            startY = 0.98f,
            endX = 0.50f,
            endY = 0.78f,
            durationMs = 160L
        )
        assertEquals(TouchEdgeGesture.BezelAction.HOME, bottomHome)

        // Bottom bezel long-hold upward swipe -> RECENTS
        val bottomRecents = TouchEdgeGesture.classifyNormalizedEdgeSwipe(
            startX = 0.50f,
            startY = 0.98f,
            endX = 0.50f,
            endY = 0.65f,
            durationMs = 520L
        )
        assertEquals(TouchEdgeGesture.BezelAction.RECENTS, bottomRecents)

        // Top bezel downward swipe -> NOTIFICATIONS
        val topNotifs = TouchEdgeGesture.classifyNormalizedEdgeSwipe(
            startX = 0.50f,
            startY = 0.02f,
            endX = 0.50f,
            endY = 0.28f,
            durationMs = 200L
        )
        assertEquals(TouchEdgeGesture.BezelAction.NOTIFICATIONS, topNotifs)
    }
}
