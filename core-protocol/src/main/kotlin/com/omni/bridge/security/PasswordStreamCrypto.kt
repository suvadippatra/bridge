package com.omni.bridge.security

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password-derived authenticated encryption and challenge-response proof engine for
 * Temp Nearby Broadcasts, Studio Audio Groups, and Password-Locked Audio/Screen Casting.
 *
 * Security invariants on shared / public / college Wi-Fi:
 * 1. Cleartext beacons ONLY carry minimal discovery metadata + random `saltHex` + `challengeNonceHex`.
 *    No password hash, no Quick Share URL, and no audio/control payload is ever broadcast in cleartext.
 * 2. Joining a locked session requires a fresh HMAC-SHA256 challenge-response proof bound to
 *    `(derivedKey, sessionId, challengeNonceHex, senderDeviceId)` so sniffing a beacon or replaying
 *    an old JOIN packet is rejected immediately.
 * 3. Every audio packet (UDP :45456 and Bluetooth RFCOMM), welcome secret, and relay command is
 *    AEAD-encrypted using XChaCha20-Poly1305 with a 256-bit key derived via PBKDF2-HMAC-SHA256 + HKDF.
 */
object PasswordStreamCrypto {
    private val secureRandom = SecureRandom()

    const val DEFAULT_PBKDF2_ITERATIONS = 16_000
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 16

    fun generateRandomHex(numBytes: Int = SALT_BYTES): String {
        val bytes = ByteArray(numBytes.coerceIn(8, 32))
        secureRandom.nextBytes(bytes)
        return bytes.toHexLower()
    }

    fun generateChallengeNonceHex(): String = generateRandomHex(NONCE_BYTES)

    /**
     * Derives a 32-byte session master key from a user passcode, random salt, and session context.
     */
    fun deriveStreamKey(
        passcode: String,
        saltHex: String,
        sessionId: String,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS
    ): ByteArray {
        val cleanPasscode = passcode.trim()
        val saltBytes = hexToBytes(saltHex).takeIf { it.isNotEmpty() }
            ?: saltHex.toByteArray(Charsets.UTF_8)
        val stretched = runCatching {
            val spec = PBEKeySpec(cleanPasscode.toCharArray(), saltBytes, iterations.coerceAtLeast(1_000), 256)
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        }.getOrElse {
            // Deterministic HMAC fallback for constrained JVMs
            hmacSha256(saltBytes, "$cleanPasscode|$sessionId".toByteArray(Charsets.UTF_8))
        }
        return BlindTagGenerator.hkdfSha256(
            ikm = stretched,
            salt = saltBytes,
            info = "bridge-pw-stream-v2|$sessionId".toByteArray(Charsets.UTF_8),
            length = 32
        )
    }

    /**
     * Computes a replay-resistant HMAC-SHA256 join proof bound to the host's challenge nonce and joiner's ID.
     */
    fun computeChallengeProofHex(
        derivedKey: ByteArray,
        sessionId: String,
        challengeNonceHex: String,
        senderDeviceId: String
    ): String {
        val material = "bridge-join-v2|$sessionId|$challengeNonceHex|$senderDeviceId"
            .toByteArray(Charsets.UTF_8)
        return hmacSha256(derivedKey, material).toHexLower()
    }

    /**
     * Constant-time verification of a joiner's HMAC-SHA256 challenge proof.
     */
    fun verifyChallengeProof(
        derivedKey: ByteArray,
        sessionId: String,
        challengeNonceHex: String,
        senderDeviceId: String,
        providedProofHex: String
    ): Boolean {
        if (providedProofHex.isBlank()) return false
        val expectedHex = computeChallengeProofHex(
            derivedKey = derivedKey,
            sessionId = sessionId,
            challengeNonceHex = challengeNonceHex,
            senderDeviceId = senderDeviceId
        )
        val a = expectedHex.lowercase().toByteArray(Charsets.UTF_8)
        val b = providedProofHex.trim().lowercase().toByteArray(Charsets.UTF_8)
        return a.size == b.size && MessageDigest.isEqual(a, b)
    }

    /**
     * Creates a directional [LinkSeal] for authenticating and encrypting broadcast UDP/BT audio streams.
     * Host uses [LinkRole.INITIATOR] (`seal` -> broadcast); listeners use [LinkRole.RESPONDER] (`open` <- host).
     */
    fun createBroadcastLinkSeal(
        derivedKey: ByteArray,
        sessionId: String,
        isHostBroadcaster: Boolean
    ): LinkSeal {
        return LinkSeal(
            masterKey = derivedKey,
            role = if (isHostBroadcaster) LinkRole.INITIATOR else LinkRole.RESPONDER,
            sessionSalt = "bridge-audio-cast|$sessionId".toByteArray(Charsets.UTF_8),
            preferredCipher = LinkCipherSuite.XCHACHA20_POLY1305
        )
    }

    /**
     * One-shot AEAD encryption (XChaCha20-Poly1305 with random 24-byte nonce) for control/welcome/relay
     * envelopes in password-locked broadcasts.
     */
    fun sealEnvelopeBase64(
        derivedKey: ByteArray,
        sessionId: String,
        aadContext: String,
        plaintext: ByteArray
    ): String {
        val encKey = BlindTagGenerator.hkdfSha256(
            ikm = derivedKey,
            salt = sessionId.toByteArray(Charsets.UTF_8),
            info = "bridge-envelope-aead|$aadContext".toByteArray(Charsets.UTF_8),
            length = 32
        )
        val nonce24 = ByteArray(24)
        secureRandom.nextBytes(nonce24)
        val aad = "$sessionId|$aadContext".toByteArray(Charsets.UTF_8)
        val sealed = XChaCha20Poly1305Engine.sealWithNonce(encKey, nonce24, plaintext, aad)
        return Base64.getEncoder().encodeToString(sealed)
    }

    /**
     * Opens an AEAD-encrypted envelope produced by [sealEnvelopeBase64]. Returns null on tamper or wrong key.
     */
    fun openEnvelopeBase64(
        derivedKey: ByteArray,
        sessionId: String,
        aadContext: String,
        sealedBase64: String
    ): ByteArray? {
        if (sealedBase64.isBlank()) return null
        return runCatching {
            val sealed = Base64.getDecoder().decode(sealedBase64)
            if (sealed.size < XChaCha20Poly1305Engine.OVERHEAD_BYTES) return null
            val encKey = BlindTagGenerator.hkdfSha256(
                ikm = derivedKey,
                salt = sessionId.toByteArray(Charsets.UTF_8),
                info = "bridge-envelope-aead|$aadContext".toByteArray(Charsets.UTF_8),
                length = 32
            )
            val expectedNonce24 = sealed.copyOfRange(0, 24)
            val aad = "$sessionId|$aadContext".toByteArray(Charsets.UTF_8)
            XChaCha20Poly1305Engine.openWithExpectedNonce(
                key32 = encKey,
                expectedNonce24 = expectedNonce24,
                sealedBytes = sealed,
                associatedData = aad
            )
        }.getOrNull()
    }

    /**
     * Stateless per-frame XChaCha20-Poly1305 stream encryption for multi-listener UDP/BT audio broadcasts.
     * Supports late joiners without desynchronizing replay counters by using `(frameSeq, streamSalt)` as nonce.
     */
    fun sealAudioFrame(
        derivedKey: ByteArray,
        sessionId: String,
        frameSequence: Long,
        plainFrame: ByteArray
    ): ByteArray {
        val frameKey = deriveAudioFrameKey(derivedKey, sessionId)
        val nonce24 = buildAudioFrameNonce24(sessionId, frameSequence)
        val header = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
            .put(AUDIO_FRAME_WIRE_TAG)
            .putLong(frameSequence)
            .array()
        val sealed = XChaCha20Poly1305Engine.sealWithNonce(frameKey, nonce24, plainFrame, header)
        val out = ByteArray(header.size + sealed.size)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(sealed, 0, out, header.size, sealed.size)
        return out
    }

    /**
     * Opens a password-encrypted broadcast audio frame produced by [sealAudioFrame].
     * Returns null if tampered or decrypted with a wrong password.
     */
    fun openAudioFrame(
        derivedKey: ByteArray,
        sessionId: String,
        sealedPacket: ByteArray
    ): ByteArray? {
        if (sealedPacket.size < 9 + XChaCha20Poly1305Engine.OVERHEAD_BYTES) return null
        if (sealedPacket[0] != AUDIO_FRAME_WIRE_TAG) return null
        val frameSequence = ByteBuffer.wrap(sealedPacket, 1, 8).order(ByteOrder.BIG_ENDIAN).long
        val header = sealedPacket.copyOfRange(0, 9)
        val inner = sealedPacket.copyOfRange(9, sealedPacket.size)
        val frameKey = deriveAudioFrameKey(derivedKey, sessionId)
        val expectedNonce24 = buildAudioFrameNonce24(sessionId, frameSequence)
        return XChaCha20Poly1305Engine.openWithExpectedNonce(
            key32 = frameKey,
            expectedNonce24 = expectedNonce24,
            sealedBytes = inner,
            associatedData = header
        )
    }

    private fun deriveAudioFrameKey(derivedKey: ByteArray, sessionId: String): ByteArray {
        return BlindTagGenerator.hkdfSha256(
            ikm = derivedKey,
            salt = sessionId.toByteArray(Charsets.UTF_8),
            info = "bridge-audio-frame-v2".toByteArray(Charsets.UTF_8),
            length = 32
        )
    }

    private fun buildAudioFrameNonce24(sessionId: String, seq: Long): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("bridge-audio-nonce|$sessionId".toByteArray(Charsets.UTF_8))
        val out = ByteArray(24)
        System.arraycopy(digest, 0, out, 0, 16)
        ByteBuffer.wrap(out, 16, 8).order(ByteOrder.BIG_ENDIAN).putLong(seq)
        return out
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.length < 2 || clean.length % 2 != 0) return ByteArray(0)
        return runCatching {
            ByteArray(clean.length / 2) { idx ->
                clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        }.getOrDefault(ByteArray(0))
    }

    private fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it) }

    const val AUDIO_FRAME_WIRE_TAG: Byte = 0x5A
}
