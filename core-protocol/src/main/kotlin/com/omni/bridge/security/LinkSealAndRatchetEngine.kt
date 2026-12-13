package com.omni.bridge.security

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.subtle.X25519
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sliding-window 64-bit sequence anti-replay guard for [LinkSeal].
 * Rejects duplicate sequence numbers and packets older than `highestSeq - 63`.
 */
class ReplayWindow {
    private var highestSeq: Long = -1L
    private var seenMask: Long = 0L

    @Synchronized
    fun canAccept(seq: Long): Boolean {
        if (seq < 0L) return false
        if (highestSeq < 0L) return true
        if (seq > highestSeq) return true
        val delta = highestSeq - seq
        if (delta >= 64L) return false
        val bit = 1L shl delta.toInt()
        return (seenMask and bit) == 0L
    }

    @Synchronized
    fun checkAndMark(seq: Long): Boolean {
        if (seq < 0L) return false
        if (highestSeq < 0L) {
            highestSeq = seq
            seenMask = 1L
            return true
        }
        if (seq > highestSeq) {
            val shift = seq - highestSeq
            seenMask = if (shift >= 64L) 1L else (seenMask shl shift.toInt()) or 1L
            highestSeq = seq
            return true
        }
        val delta = highestSeq - seq
        if (delta >= 64L) return false
        val bit = 1L shl delta.toInt()
        if ((seenMask and bit) != 0L) return false
        seenMask = seenMask or bit
        return true
    }
}

enum class LinkRole {
    INITIATOR,
    RESPONDER
}

enum class LinkCipherSuite(val wireTag: Byte) {
    AES_256_GCM(0x01),
    XCHACHA20_POLY1305(0x02)
}

/**
 * Authenticated Link-Layer frame encryption with monotonic 64-bit sequence counter & anti-replay window.
 * Supports dual-cipher operation:
 * - [LinkCipherSuite.XCHACHA20_POLY1305] (24-byte extended directional nonce + 32-byte key + 16-byte Poly1305 tag)
 * - [LinkCipherSuite.AES_256_GCM] (12-byte directional nonce + 32-byte key + 16-byte GCM tag)
 *
 * Derives distinct directional 256-bit subkeys (`i2r` vs `r2i`) bound to [sessionSalt] AND enforces
 * distinct 4-byte directional nonce prefixes (`sendDirectionTag != recvDirectionTag`) so two peers
 * sharing a link secret can never reuse a `(key, nonce)` pair or reflect frames back to the sender.
 */
class LinkSeal(
    masterKey: ByteArray,
    role: LinkRole,
    sessionSalt: ByteArray = ByteArray(0),
    val preferredCipher: LinkCipherSuite = LinkCipherSuite.AES_256_GCM
) {
    private val sendDirectionTag: Int = if (role == LinkRole.INITIATOR) TAG_INITIATOR_TO_RESPONDER else TAG_RESPONDER_TO_INITIATOR
    private val recvDirectionTag: Int = if (role == LinkRole.INITIATOR) TAG_RESPONDER_TO_INITIATOR else TAG_INITIATOR_TO_RESPONDER

    private val sendKeyBytes: ByteArray
    private val recvKeyBytes: ByteArray
    private val sendKeySpec: SecretKeySpec
    private val recvKeySpec: SecretKeySpec

    private val txSeq = AtomicLong(0L)
    private val replayWindow = ReplayWindow()

    init {
        require(sendDirectionTag != recvDirectionTag) {
            "LinkSeal send and receive direction tags must be distinct"
        }
        val salt = if (sessionSalt.isNotEmpty()) sessionSalt else "bridge-linkseal-v2".toByteArray(Charsets.UTF_8)
        val i2rKey = BlindTagGenerator.hkdfSha256(
            ikm = masterKey,
            salt = salt,
            info = "bridge-linkseal-i2r-v2".toByteArray(Charsets.UTF_8),
            length = 32
        )
        val r2iKey = BlindTagGenerator.hkdfSha256(
            ikm = masterKey,
            salt = salt,
            info = "bridge-linkseal-r2i-v2".toByteArray(Charsets.UTF_8),
            length = 32
        )
        if (role == LinkRole.INITIATOR) {
            sendKeyBytes = i2rKey
            recvKeyBytes = r2iKey
        } else {
            sendKeyBytes = r2iKey
            recvKeyBytes = i2rKey
        }
        sendKeySpec = SecretKeySpec(sendKeyBytes, "AES")
        recvKeySpec = SecretKeySpec(recvKeyBytes, "AES")
    }

    fun seal(plaintext: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray {
        return if (preferredCipher == LinkCipherSuite.XCHACHA20_POLY1305) {
            sealXChaCha20(plaintext, associatedData)
        } else {
            sealAesGcm(plaintext, associatedData)
        }
    }

    fun sealXChaCha20(plaintext: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray {
        val seq = txSeq.getAndIncrement()
        if (seq < 0L || seq == Long.MAX_VALUE) {
            throw GeneralSecurityException("LinkSeal sequence counter exhausted; rekey required")
        }
        val header = buildFrameHeader(LinkCipherSuite.XCHACHA20_POLY1305.wireTag, seq)
        val effectiveAad = combineHeaderAad(header, associatedData)
        val nonce24 = buildExtendedNonce24(sendDirectionTag, seq)
        val sealed = XChaCha20Poly1305Engine.sealWithNonce(sendKeyBytes, nonce24, plaintext, effectiveAad)
        val out = ByteArray(FRAME_HEADER_BYTES + sealed.size)
        System.arraycopy(header, 0, out, 0, FRAME_HEADER_BYTES)
        System.arraycopy(sealed, 0, out, FRAME_HEADER_BYTES, sealed.size)
        return out
    }

    fun sealAesGcm(plaintext: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray {
        val seq = txSeq.getAndIncrement()
        if (seq < 0L || seq == Long.MAX_VALUE) {
            throw GeneralSecurityException("LinkSeal sequence counter exhausted; rekey required")
        }
        val header = buildFrameHeader(LinkCipherSuite.AES_256_GCM.wireTag, seq)
        val nonce = buildNonce(sendDirectionTag, seq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sendKeySpec, GCMParameterSpec(128, nonce))
        cipher.updateAAD(header)
        if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
        val ct = cipher.doFinal(plaintext)

        val out = ByteArray(FRAME_HEADER_BYTES + ct.size)
        System.arraycopy(header, 0, out, 0, FRAME_HEADER_BYTES)
        System.arraycopy(ct, 0, out, FRAME_HEADER_BYTES, ct.size)
        return out
    }

    fun open(sealedFrame: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray? {
        if (sealedFrame.size < FRAME_HEADER_BYTES) return null
        val wireTag = sealedFrame[0]
        if (wireTag != preferredCipher.wireTag) return null

        val seq = ByteBuffer.wrap(sealedFrame, 1, 8).order(ByteOrder.BIG_ENDIAN).long
        if (!replayWindow.canAccept(seq)) return null

        val header = sealedFrame.copyOfRange(0, FRAME_HEADER_BYTES)
        val plaintext = when (preferredCipher) {
            LinkCipherSuite.XCHACHA20_POLY1305 -> {
                if (sealedFrame.size < FRAME_HEADER_BYTES + XChaCha20Poly1305Engine.OVERHEAD_BYTES) return null
                val inner = sealedFrame.copyOfRange(FRAME_HEADER_BYTES, sealedFrame.size)
                val expectedNonce24 = buildExtendedNonce24(recvDirectionTag, seq)
                val effectiveAad = combineHeaderAad(header, associatedData)
                XChaCha20Poly1305Engine.openWithExpectedNonce(
                    key32 = recvKeyBytes,
                    expectedNonce24 = expectedNonce24,
                    sealedBytes = inner,
                    associatedData = effectiveAad
                ) ?: return null
            }

            LinkCipherSuite.AES_256_GCM -> {
                if (sealedFrame.size < MIN_AES_GCM_FRAME_BYTES) return null
                val ct = sealedFrame.copyOfRange(FRAME_HEADER_BYTES, sealedFrame.size)
                val nonce = buildNonce(recvDirectionTag, seq)
                try {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, recvKeySpec, GCMParameterSpec(128, nonce))
                    cipher.updateAAD(header)
                    if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
                    cipher.doFinal(ct)
                } catch (_: GeneralSecurityException) {
                    return null
                }
            }
        }

        if (!replayWindow.checkAndMark(seq)) return null
        return plaintext
    }

    private fun buildFrameHeader(wireTag: Byte, seq: Long): ByteArray {
        return ByteBuffer.allocate(FRAME_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
            .put(wireTag)
            .putLong(seq)
            .array()
    }

    private fun combineHeaderAad(header: ByteArray, associatedData: ByteArray): ByteArray {
        if (associatedData.isEmpty()) return header
        val combined = ByteArray(header.size + associatedData.size)
        System.arraycopy(header, 0, combined, 0, header.size)
        System.arraycopy(associatedData, 0, combined, header.size, associatedData.size)
        return combined
    }

    private fun buildNonce(directionTag: Int, seq: Long): ByteArray {
        return ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(directionTag)
            .putLong(seq)
            .array()
    }

    private fun buildExtendedNonce24(directionTag: Int, seq: Long): ByteArray {
        return ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
            .putInt(directionTag)
            .putInt(directionTag xor 0x58434841)
            .putLong(seq)
            .putLong(seq.inv())
            .array()
    }

    companion object {
        private const val TAG_INITIATOR_TO_RESPONDER: Int = 0x49325231 // "I2R1"
        private const val TAG_RESPONDER_TO_INITIATOR: Int = 0x52324931 // "R2I1"
        private const val FRAME_HEADER_BYTES: Int = 1 + 8
        private const val AES_GCM_TAG_BYTES: Int = 16
        private const val MIN_AES_GCM_FRAME_BYTES: Int = FRAME_HEADER_BYTES + AES_GCM_TAG_BYTES
    }
}

data class X25519KeyPair(
    val privateKey: ByteArray,
    val publicKey: ByteArray
)

data class X3dhSessionSecrets(
    val rootKey: ByteArray,
    val sendChainKey: ByteArray,
    val recvChainKey: ByteArray
)

/**
 * X3DH (Extended Triple Diffie-Hellman) key agreement using Tink's X25519 + HKDF-SHA256
 * for offline asynchronous store-and-forward E2E Mesh Chat sessions.
 */
object X3dhProtocol {
    fun generateKeyPair(): X25519KeyPair {
        val priv = X25519.generatePrivateKey()
        val pub = X25519.publicFromPrivate(priv)
        return X25519KeyPair(priv, pub)
    }

    fun initiatorDeriveSession(
        localIdentityPriv: ByteArray,
        localEphemeralPriv: ByteArray,
        remoteIdentityPub: ByteArray,
        remoteSignedPreKeyPub: ByteArray
    ): X3dhSessionSecrets {
        val dh1 = X25519.computeSharedSecret(localIdentityPriv, remoteSignedPreKeyPub)
        val dh2 = X25519.computeSharedSecret(localEphemeralPriv, remoteIdentityPub)
        val dh3 = X25519.computeSharedSecret(localEphemeralPriv, remoteSignedPreKeyPub)
        return deriveFromTripleDh(dh1, dh2, dh3, isInitiator = true)
    }

    fun responderDeriveSession(
        localIdentityPriv: ByteArray,
        localSignedPreKeyPriv: ByteArray,
        remoteIdentityPub: ByteArray,
        remoteEphemeralPub: ByteArray
    ): X3dhSessionSecrets {
        val dh1 = X25519.computeSharedSecret(localSignedPreKeyPriv, remoteIdentityPub)
        val dh2 = X25519.computeSharedSecret(localIdentityPriv, remoteEphemeralPub)
        val dh3 = X25519.computeSharedSecret(localSignedPreKeyPriv, remoteEphemeralPub)
        return deriveFromTripleDh(dh1, dh2, dh3, isInitiator = false)
    }

    private fun deriveFromTripleDh(
        dh1: ByteArray,
        dh2: ByteArray,
        dh3: ByteArray,
        isInitiator: Boolean
    ): X3dhSessionSecrets {
        val ikm = ByteArray(dh1.size + dh2.size + dh3.size)
        System.arraycopy(dh1, 0, ikm, 0, dh1.size)
        System.arraycopy(dh2, 0, ikm, dh1.size, dh2.size)
        System.arraycopy(dh3, 0, ikm, dh1.size + dh2.size, dh3.size)

        val material = BlindTagGenerator.hkdfSha256(
            ikm = ikm,
            salt = "bridge-x3dh-v1".toByteArray(Charsets.UTF_8),
            info = "mesh-ratchet-keys".toByteArray(Charsets.UTF_8),
            length = 96
        )
        val rootKey = material.copyOfRange(0, 32)
        val chainA = material.copyOfRange(32, 64)
        val chainB = material.copyOfRange(64, 96)
        return if (isInitiator) {
            X3dhSessionSecrets(rootKey = rootKey, sendChainKey = chainA, recvChainKey = chainB)
        } else {
            X3dhSessionSecrets(rootKey = rootKey, sendChainKey = chainB, recvChainKey = chainA)
        }
    }
}

/**
 * Forward-secret Symmetric KDF Chain Ratchet for per-message E2E encryption in Offline Mesh Chat.
 * Supports out-of-order message arrival up to [MAX_SKIP] messages per chain.
 */
class SymmetricChainRatchet(
    initialChainKey: ByteArray
) {
    private var chainKey: ByteArray = initialChainKey.copyOf()
    private var messageNumber: Int = 0
    private val skippedKeys = LinkedHashMap<Int, ByteArray>()

    @Synchronized
    fun nextEncryptionKey(): Pair<Int, ByteArray> {
        val index = messageNumber
        val msgKey = hmac(chainKey, byteArrayOf(0x01))
        chainKey = hmac(chainKey, byteArrayOf(0x02))
        messageNumber++
        return index to msgKey
    }

    @Synchronized
    fun keyForIncomingIndex(index: Int): ByteArray? {
        if (index < 0) return null
        skippedKeys.remove(index)?.let { return it }
        if (index < messageNumber) return null
        if (index - messageNumber > MAX_SKIP) return null
        while (messageNumber < index) {
            val mk = hmac(chainKey, byteArrayOf(0x01))
            chainKey = hmac(chainKey, byteArrayOf(0x02))
            skippedKeys[messageNumber] = mk
            if (skippedKeys.size > MAX_SKIP) {
                val firstKey = skippedKeys.keys.firstOrNull()
                if (firstKey != null) skippedKeys.remove(firstKey)
            }
            messageNumber++
        }
        val targetKey = hmac(chainKey, byteArrayOf(0x01))
        chainKey = hmac(chainKey, byteArrayOf(0x02))
        messageNumber++
        return targetKey
    }

    fun encryptMessage(plaintext: ByteArray, associatedData: ByteArray = ByteArray(0)): Pair<Int, ByteArray> {
        val (idx, mk) = nextEncryptionKey()
        val nonce = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(0x4D455348)
            .putLong(idx.toLong())
            .array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(mk, "AES"), GCMParameterSpec(128, nonce))
        if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
        return idx to cipher.doFinal(plaintext)
    }

    fun decryptMessage(index: Int, ciphertext: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray? {
        val mk = keyForIncomingIndex(index) ?: return null
        val nonce = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(0x4D455348)
            .putLong(index.toLong())
            .array()
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(mk, "AES"), GCMParameterSpec(128, nonce))
            if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
            cipher.doFinal(ciphertext)
        }.getOrNull()
    }

    private fun hmac(key: ByteArray, input: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(input)
    }

    companion object {
        private const val MAX_SKIP = 64
    }
}

/**
 * Ed25519 digital signature utility using Google Tink for authenticating mesh bundles & peer beacons.
 */
object Ed25519IdentitySigner {
    fun generateKeyPair(): Pair<ByteArray, ByteArray> {
        val kp = Ed25519Sign.KeyPair.newKeyPair()
        return kp.privateKey to kp.publicKey
    }

    fun sign(privateKey: ByteArray, data: ByteArray): ByteArray =
        Ed25519Sign(privateKey).sign(data)

    fun verify(publicKey: ByteArray, signature: ByteArray, data: ByteArray): Boolean = runCatching {
        Ed25519Verify(publicKey).verify(signature, data)
        true
    }.getOrDefault(false)
}
