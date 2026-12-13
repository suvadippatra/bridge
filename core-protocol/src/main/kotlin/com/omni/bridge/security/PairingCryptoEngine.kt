package com.omni.bridge.security

import com.google.crypto.tink.subtle.X25519
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cert-bound HMAC-SHA256 challenge-response authentication to prevent MitM relay attacks
 * during pairing and WebSocket/TCP handshakes.
 */
object PairingChallengeAuth {

    fun generateChallengeNonceHex(byteLength: Int = 16): String {
        val bytes = ByteArray(byteLength.coerceAtLeast(16))
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun computeProofHex(
        challengeHex: String,
        clientCertFingerprint: String,
        serverCertFingerprint: String,
        pairingCode: String
    ): String {
        val keyBytes = pairingCode.trim().uppercase().toByteArray(Charsets.UTF_8)
        val payload = listOf(
            challengeHex.trim().lowercase(),
            clientCertFingerprint.trim().lowercase(),
            serverCertFingerprint.trim().lowercase(),
            "bridge-cert-bound-v1"
        ).joinToString("|").toByteArray(Charsets.UTF_8)

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        val digest = mac.doFinal(payload)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun verifyProof(
        expectedChallengeHex: String,
        clientCertFingerprint: String,
        serverCertFingerprint: String,
        pairingCode: String,
        submittedProofHex: String
    ): Boolean {
        val expected = computeProofHex(
            challengeHex = expectedChallengeHex,
            clientCertFingerprint = clientCertFingerprint,
            serverCertFingerprint = serverCertFingerprint,
            pairingCode = pairingCode
        )
        val a = expected.lowercase().toByteArray(Charsets.UTF_8)
        val b = submittedProofHex.trim().lowercase().toByteArray(Charsets.UTF_8)
        return a.size == b.size && MessageDigest.isEqual(a, b)
    }
}

/**
 * Hardened PAKE authenticator using PBKDF2-HMAC-SHA256 (210,000 iterations) + ephemeral X25519
 * key exchange + cert-fingerprint-bound transcript MAC + 5-attempt exponential lockout.
 */
object HardenedPakeAuth {
    const val PBKDF2_ITERATIONS = 210_000
    const val PBKDF2_KEY_BITS = 256
    const val MAX_FAILED_ATTEMPTS = 5
    const val BASE_LOCKOUT_MS = 30_000L
    private const val MAX_LOCKOUT_EXPONENT = 10

    private data class AttemptState(
        val failedCount: Int = 0,
        val lockedUntilMs: Long = 0L
    )

    private val attemptStates = ConcurrentHashMap<String, AttemptState>()

    fun generateEphemeralKeyPair(): X25519KeyPair {
        val priv = X25519.generatePrivateKey()
        val pub = X25519.publicFromPrivate(priv)
        return X25519KeyPair(priv, pub)
    }

    fun computeEphemeralSharedSecret(localEphPriv: ByteArray, remoteEphPub: ByteArray): ByteArray {
        return X25519.computeSharedSecret(localEphPriv, remoteEphPub)
    }

    fun derivePakeKey(pairingSecret: String, pakeNonce: String): ByteArray {
        val normalizedSecret = pairingSecret.trim().toCharArray()
        val salt = "bridge-pake-salt|${pakeNonce.trim()}".toByteArray(Charsets.UTF_8)
        val spec = PBEKeySpec(normalizedSecret, salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            normalizedSecret.fill('\u0000')
        }
    }

    fun deriveSessionAuthKey(
        pairingSecret: String,
        pakeNonce: String,
        ephemeralSharedSecret: ByteArray
    ): ByteArray {
        val pakeKey = derivePakeKey(pairingSecret, pakeNonce)
        return BlindTagGenerator.hkdfSha256(
            ikm = ephemeralSharedSecret,
            salt = pakeKey,
            info = "bridge-hardened-pake-v2".toByteArray(Charsets.UTF_8),
            length = 32
        )
    }

    fun computeTranscriptMacHex(
        sessionAuthKey: ByteArray,
        clientCertFingerprint: String,
        serverCertFingerprint: String,
        pakeNonce: String,
        clientEphPub: ByteArray,
        serverEphPub: ByteArray
    ): String {
        val transcript = listOf(
            clientCertFingerprint.trim().lowercase(),
            serverCertFingerprint.trim().lowercase(),
            pakeNonce.trim().lowercase(),
            clientEphPub.joinToString("") { "%02x".format(it) },
            serverEphPub.joinToString("") { "%02x".format(it) },
            "bridge-hardened-pake-transcript-v2"
        ).joinToString("|").toByteArray(Charsets.UTF_8)

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sessionAuthKey, "HmacSHA256"))
        return mac.doFinal(transcript).joinToString("") { "%02x".format(it) }
    }

    fun isLockedOut(peerKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val state = attemptStates[peerKey] ?: return false
        return state.lockedUntilMs > nowMs
    }

    fun remainingLockoutMs(peerKey: String, nowMs: Long = System.currentTimeMillis()): Long {
        val state = attemptStates[peerKey] ?: return 0L
        return (state.lockedUntilMs - nowMs).coerceAtLeast(0L)
    }

    fun resetAttempts(peerKey: String) {
        attemptStates.remove(peerKey)
    }

    fun verifyTranscriptMac(
        peerKey: String,
        sessionAuthKey: ByteArray,
        clientCertFingerprint: String,
        serverCertFingerprint: String,
        pakeNonce: String,
        clientEphPub: ByteArray,
        serverEphPub: ByteArray,
        submittedMacHex: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (isLockedOut(peerKey, nowMs)) return false

        val expectedHex = computeTranscriptMacHex(
            sessionAuthKey = sessionAuthKey,
            clientCertFingerprint = clientCertFingerprint,
            serverCertFingerprint = serverCertFingerprint,
            pakeNonce = pakeNonce,
            clientEphPub = clientEphPub,
            serverEphPub = serverEphPub
        )
        val a = expectedHex.lowercase().toByteArray(Charsets.UTF_8)
        val b = submittedMacHex.trim().lowercase().toByteArray(Charsets.UTF_8)
        val valid = a.size == b.size && MessageDigest.isEqual(a, b)

        if (valid) {
            attemptStates.remove(peerKey)
            return true
        }

        attemptStates.compute(peerKey) { _, prev ->
            val nextCount = (prev?.failedCount ?: 0) + 1
            val lockUntil = if (nextCount >= MAX_FAILED_ATTEMPTS) {
                val shift = (nextCount - MAX_FAILED_ATTEMPTS).coerceAtMost(MAX_LOCKOUT_EXPONENT)
                nowMs + (BASE_LOCKOUT_MS shl shift)
            } else {
                0L
            }
            AttemptState(failedCount = nextCount, lockedUntilMs = lockUntil)
        }
        return false
    }
}

/**
 * Canonical 40-digit Safety Number Engine (Signal-inspired commutative verification).
 * Sorts `(localCertFingerprint, remoteCertFingerprint)` lexicographically so both sides derive
 * the exact same 40-digit number (`8 × 5` digit groups) regardless of who initiated the session.
 */
object SafetyNumberEngine {
    private const val HASH_ITERATIONS = 5200

    fun computeRaw40Digits(localFingerprint: String, remoteFingerprint: String): String {
        val a = localFingerprint.trim().lowercase()
        val b = remoteFingerprint.trim().lowercase()
        val ordered = if (a <= b) "$a|$b" else "$b|$a"

        val md = MessageDigest.getInstance("SHA-512")
        var state = md.digest("bridge-safety-v1|$ordered".toByteArray(Charsets.UTF_8))
        repeat(HASH_ITERATIONS) {
            md.reset()
            md.update(state)
            md.update(ordered.toByteArray(Charsets.UTF_8))
            state = md.digest()
        }

        // Convert 8 × 5-byte chunks (40 bytes) into 8 × 5-digit decimal groups = 40 digits
        return buildString(40) {
            for (group in 0 until 8) {
                val base = group * 5
                var value = 0L
                for (i in 0 until 5) {
                    value = (value shl 8) or (state[base + i].toLong() and 0xFFL)
                }
                val chunk5 = (value % 100_000L).toInt()
                append("%05d".format(chunk5))
            }
        }
    }

    fun computeFormatted40Digits(localFingerprint: String, remoteFingerprint: String): String {
        val raw = computeRaw40Digits(localFingerprint, remoteFingerprint)
        return raw.chunked(5).chunked(4).joinToString("\n") { row -> row.joinToString(" ") }
    }

    fun buildQrVerificationPayload(localFingerprint: String, remoteFingerprint: String): String {
        val raw = computeRaw40Digits(localFingerprint, remoteFingerprint)
        return "bridge-verify://v1/$raw"
    }
}

/**
 * Privacy-preserving rotating 8-byte Blind Tag generator (HKDF-SHA256) rotating every 60 seconds.
 * Prevents passive BLE/LAN trackers from correlating static device identifiers while allowing
 * trusted peers sharing [sharedSecret] to recognize each other with `±1` slot clock skew tolerance.
 */
object BlindTagGenerator {
    const val ROTATION_WINDOW_SECONDS = 60L
    const val TAG_BYTE_LENGTH = 8

    fun computeBlindTag(
        sharedSecret: ByteArray,
        epochSeconds: Long = System.currentTimeMillis() / 1000L
    ): ByteArray {
        val slot = epochSeconds / ROTATION_WINDOW_SECONDS
        return computeTagForSlot(sharedSecret, slot)
    }

    fun verifyBlindTag(
        sharedSecret: ByteArray,
        candidateTag: ByteArray,
        epochSeconds: Long = System.currentTimeMillis() / 1000L,
        skewSlots: Long = 1L
    ): Boolean {
        if (candidateTag.size != TAG_BYTE_LENGTH) return false
        val currentSlot = epochSeconds / ROTATION_WINDOW_SECONDS
        for (delta in -skewSlots..skewSlots) {
            val expected = computeTagForSlot(sharedSecret, currentSlot + delta)
            if (MessageDigest.isEqual(expected, candidateTag)) return true
        }
        return false
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(actualSalt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val input = ByteArray(t.size + info.size + 1)
            System.arraycopy(t, 0, input, 0, t.size)
            System.arraycopy(info, 0, input, t.size, info.size)
            input[input.lastIndex] = counter.toByte()
            t = hmacSha256(prk, input)
            val take = (length - offset).coerceAtMost(t.size)
            System.arraycopy(t, 0, out, offset, take)
            offset += take
            counter++
        }
        return out
    }

    private fun computeTagForSlot(sharedSecret: ByteArray, slot: Long): ByteArray {
        val slotBytes = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(slot).array()
        return hkdfSha256(
            ikm = sharedSecret,
            salt = "bridge-blind-tag-v1".toByteArray(Charsets.UTF_8),
            info = slotBytes,
            length = TAG_BYTE_LENGTH
        )
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
