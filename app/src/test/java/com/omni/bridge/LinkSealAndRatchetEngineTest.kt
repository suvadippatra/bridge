package com.omni.bridge

import com.omni.bridge.security.LinkCipherSuite
import com.omni.bridge.security.LinkRole
import com.omni.bridge.security.LinkSeal
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LinkSealAndRatchetEngineTest {

    private val sharedSecret = "bridge-phase1-linkseal-secret".toByteArray(Charsets.UTF_8)
    private val sessionSalt = "phase1-salt-01".toByteArray(Charsets.UTF_8)

    @Test
    fun aesGcm_enforcesMinimum25ByteFrameAndRejectsTruncatedFrames() {
        val alice = LinkSeal(sharedSecret, LinkRole.INITIATOR, sessionSalt, LinkCipherSuite.AES_256_GCM)
        val bob = LinkSeal(sharedSecret, LinkRole.RESPONDER, sessionSalt, LinkCipherSuite.AES_256_GCM)

        // 1-byte plaintext -> 1-byte wireTag + 8-byte seq + 1-byte ciphertext + 16-byte GCM tag = 26 bytes
        val oneByte = byteArrayOf(0x42)
        val sealed26 = alice.sealAesGcm(oneByte)
        assertEquals(26, sealed26.size)
        assertArrayEquals(oneByte, bob.open(sealed26))

        // 25-byte frame (empty plaintext: 9-byte header + 16-byte tag) is the minimum valid frame;
        // anything <= 24 bytes must be rejected before cipher/replay processing
        val emptyPayload25 = alice.sealAesGcm(ByteArray(0))
        assertEquals(25, emptyPayload25.size)
        assertArrayEquals(ByteArray(0), bob.open(emptyPayload25))
        assertNull(bob.open(sealed26.copyOf(24)))
        assertNull(bob.open(emptyPayload25.copyOf(24)))
        assertNull(bob.open(ByteArray(9)))
        assertNull(bob.open(ByteArray(0)))
    }

    @Test
    fun aesGcm_tamperedSeqRejectedBeforeMutatingReplayWindow() {
        val alice = LinkSeal(sharedSecret, LinkRole.INITIATOR, sessionSalt, LinkCipherSuite.AES_256_GCM)
        val bob = LinkSeal(sharedSecret, LinkRole.RESPONDER, sessionSalt, LinkCipherSuite.AES_256_GCM)

        val msg0 = "frame-0".toByteArray()
        val msg1 = "frame-1".toByteArray()
        val frame0 = alice.sealAesGcm(msg0)
        val frame1 = alice.sealAesGcm(msg1)

        assertArrayEquals(msg0, bob.open(frame0))

        // Tamper with the 8-byte sequence header of frame1 (bytes 1..8, e.g., set seq = 99)
        val tamperedSeqFrame = frame1.copyOf()
        ByteBuffer.wrap(tamperedSeqFrame, 1, 8).order(ByteOrder.BIG_ENDIAN).putLong(99L)
        assertNull(bob.open(tamperedSeqFrame))

        // Original frame1 (seq = 1) must still open cleanly, proving ReplayWindow was not mutated
        val opened1 = bob.open(frame1)
        assertNotNull(opened1)
        assertArrayEquals(msg1, opened1)

        // Replaying frame1 again must be rejected by ReplayWindow
        assertNull(bob.open(frame1))
    }

    @Test
    fun xchacha20_tamperedSeqRejectedBeforeMutatingReplayWindow() {
        val alice = LinkSeal(sharedSecret, LinkRole.INITIATOR, sessionSalt, LinkCipherSuite.XCHACHA20_POLY1305)
        val bob = LinkSeal(sharedSecret, LinkRole.RESPONDER, sessionSalt, LinkCipherSuite.XCHACHA20_POLY1305)

        val msg0 = "xchacha-0".toByteArray()
        val msg1 = "xchacha-1".toByteArray()
        val frame0 = alice.sealXChaCha20(msg0)
        val frame1 = alice.sealXChaCha20(msg1)

        assertArrayEquals(msg0, bob.open(frame0))

        // Tamper with outer sequence header (bytes 1..8)
        val tampered = frame1.copyOf()
        ByteBuffer.wrap(tampered, 1, 8).order(ByteOrder.BIG_ENDIAN).putLong(500L)
        assertNull(bob.open(tampered))

        // Original frame1 must still open cleanly
        assertArrayEquals(msg1, bob.open(frame1))
        // Replay must be rejected
        assertNull(bob.open(frame1))
    }

    @Test
    fun crossCipherTagMismatchIsRejected() {
        val aliceXChaCha = LinkSeal(sharedSecret, LinkRole.INITIATOR, sessionSalt, LinkCipherSuite.XCHACHA20_POLY1305)
        val bobAesGcm = LinkSeal(sharedSecret, LinkRole.RESPONDER, sessionSalt, LinkCipherSuite.AES_256_GCM)

        val xchachaFrame = aliceXChaCha.seal("cross-cipher-payload".toByteArray())
        // Tamper with XChaCha magic/tag so XChaCha fails and fallback AES-GCM must also reject
        val corruptedXChaCha = xchachaFrame.copyOf()
        corruptedXChaCha[corruptedXChaCha.lastIndex] = (corruptedXChaCha.last().toInt() xor 0xFF).toByte()
        assertNull(bobAesGcm.open(corruptedXChaCha))

        // AES-GCM frame with corrupted tag must be rejected even on XChaCha-configured LinkSeal
        val aliceAes = LinkSeal(sharedSecret, LinkRole.INITIATOR, sessionSalt, LinkCipherSuite.AES_256_GCM)
        val bobXChaCha = LinkSeal(sharedSecret, LinkRole.RESPONDER, sessionSalt, LinkCipherSuite.XCHACHA20_POLY1305)
        val aesFrame = aliceAes.seal("aes-payload".toByteArray())
        val corruptedAes = aesFrame.copyOf()
        corruptedAes[corruptedAes.lastIndex] = (corruptedAes.last().toInt() xor 0x0F).toByte()
        assertNull(bobXChaCha.open(corruptedAes))
    }
}
