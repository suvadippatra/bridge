package com.omni.bridge.security

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pure-Kotlin RFC 8439 ChaCha20-Poly1305 + Draft-IRTFCFRG-XChaCha20-Poly1305 (24-byte extended nonce)
 * authenticated encryption engine for packet and resource token sealing.
 *
 * Works identically on Android 8.0/8.1 (SDK 26..27) and Android 9..15 (SDK 28..35) with zero JCE
 * provider dependencies.
 *
 * Wire format of [seal]:
 * `[24-byte nonce || ciphertext (N bytes) || 16-byte Poly1305 tag]`
 */
object XChaCha20Poly1305Engine {

    const val KEY_BYTES = 32
    const val XNONCE_BYTES = 24
    const val TAG_BYTES = 16
    const val OVERHEAD_BYTES = XNONCE_BYTES + TAG_BYTES

    private val secureRandom = SecureRandom()

    fun generateKey(): ByteArray = ByteArray(KEY_BYTES).also { secureRandom.nextBytes(it) }

    fun generateNonce(): ByteArray = ByteArray(XNONCE_BYTES).also { secureRandom.nextBytes(it) }

    /**
     * Derives a 32-byte XChaCha20-Poly1305 key from arbitrary key material or session token string.
     */
    fun deriveKey32(secretMaterial: ByteArray, contextInfo: String = "bridge-xchacha20-v1"): ByteArray {
        val salt = "omni-bridge-xchacha20-salt".toByteArray(Charsets.UTF_8)
        return BlindTagGenerator.hkdfSha256(
            ikm = if (secretMaterial.isNotEmpty()) secretMaterial else salt,
            salt = salt,
            info = contextInfo.toByteArray(Charsets.UTF_8),
            length = KEY_BYTES
        )
    }

    fun deriveKey32(secretString: String, contextInfo: String = "bridge-xchacha20-v1"): ByteArray {
        return deriveKey32(secretString.toByteArray(Charsets.UTF_8), contextInfo)
    }

    /**
     * Encrypts and authenticates [plaintext] with a freshly generated 24-byte extended nonce.
     * Returns `[24-byte nonce || ciphertext || 16-byte Poly1305 tag]`.
     */
    fun seal(
        key32: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray = ByteArray(0)
    ): ByteArray {
        val nonce24 = generateNonce()
        return sealWithNonce(key32, nonce24, plaintext, associatedData)
    }

    /**
     * Encrypts and authenticates [plaintext] with an explicit 24-byte [nonce24].
     * Returns `[24-byte nonce || ciphertext || 16-byte Poly1305 tag]`.
     */
    fun sealWithNonce(
        key32: ByteArray,
        nonce24: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray = ByteArray(0)
    ): ByteArray {
        require(key32.size == KEY_BYTES) { "XChaCha20-Poly1305 requires a 32-byte key (got ${key32.size})" }
        require(nonce24.size == XNONCE_BYTES) { "XChaCha20-Poly1305 requires a 24-byte nonce (got ${nonce24.size})" }

        val subKey = hChaCha20(key32, nonce24.copyOfRange(0, 16))
        val chachaNonce12 = ByteArray(12)
        // RFC draft-irtf-cfrg-xchacha: 4 zero bytes followed by the last 8 bytes of the 24-byte nonce
        System.arraycopy(nonce24, 16, chachaNonce12, 4, 8)

        val polyKeyBlock = chacha20Block(subKey, 0, chachaNonce12)
        val polyKey = polyKeyBlock.copyOfRange(0, 32)

        val ciphertext = chacha20Xor(subKey, 1, chachaNonce12, plaintext)
        val tag = poly1305Mac(polyKey, associatedData, ciphertext)

        val out = ByteArray(XNONCE_BYTES + ciphertext.size + TAG_BYTES)
        System.arraycopy(nonce24, 0, out, 0, XNONCE_BYTES)
        System.arraycopy(ciphertext, 0, out, XNONCE_BYTES, ciphertext.size)
        System.arraycopy(tag, 0, out, XNONCE_BYTES + ciphertext.size, TAG_BYTES)
        return out
    }

    /**
     * Verifies and decrypts `[24-byte nonce || ciphertext || 16-byte tag]`.
     * Returns `null` if authentication fails or input is malformed.
     */
    fun open(
        key32: ByteArray,
        sealedBytes: ByteArray,
        associatedData: ByteArray = ByteArray(0)
    ): ByteArray? {
        if (key32.size != KEY_BYTES || sealedBytes.size < OVERHEAD_BYTES) return null

        val nonce24 = sealedBytes.copyOfRange(0, XNONCE_BYTES)
        val cipherLen = sealedBytes.size - OVERHEAD_BYTES
        val ciphertext = sealedBytes.copyOfRange(XNONCE_BYTES, XNONCE_BYTES + cipherLen)
        val receivedTag = sealedBytes.copyOfRange(XNONCE_BYTES + cipherLen, sealedBytes.size)

        val subKey = hChaCha20(key32, nonce24.copyOfRange(0, 16))
        val chachaNonce12 = ByteArray(12)
        System.arraycopy(nonce24, 16, chachaNonce12, 4, 8)

        val polyKeyBlock = chacha20Block(subKey, 0, chachaNonce12)
        val polyKey = polyKeyBlock.copyOfRange(0, 32)

        val expectedTag = poly1305Mac(polyKey, associatedData, ciphertext)
        if (!MessageDigest.isEqual(receivedTag, expectedTag)) {
            return null
        }

        return chacha20Xor(subKey, 1, chachaNonce12, ciphertext)
    }

    /**
     * Verifies that the wire nonce in [sealedBytes] matches [expectedNonce24] in constant time,
     * then authenticates and decrypts the payload.
     */
    fun openWithExpectedNonce(
        key32: ByteArray,
        expectedNonce24: ByteArray,
        sealedBytes: ByteArray,
        associatedData: ByteArray = ByteArray(0)
    ): ByteArray? {
        if (key32.size != KEY_BYTES || expectedNonce24.size != XNONCE_BYTES || sealedBytes.size < OVERHEAD_BYTES) {
            return null
        }
        val wireNonce = sealedBytes.copyOfRange(0, XNONCE_BYTES)
        if (!MessageDigest.isEqual(wireNonce, expectedNonce24)) {
            return null
        }
        return open(key32, sealedBytes, associatedData)
    }

    /**
     * Seals an ordered stream chunk (e.g., for file transfer or Bluetooth RFCOMM chunked transfer),
     * binding [chunkIndex] and [isFinalChunk] into the authenticated associated data to prevent
     * chunk reordering or truncation attacks.
     */
    fun sealChunk(
        key32: ByteArray,
        transferId: String,
        chunkIndex: Int,
        isFinalChunk: Boolean,
        plaintextChunk: ByteArray
    ): ByteArray {
        val aad = buildChunkAad(transferId, chunkIndex, isFinalChunk)
        return seal(key32, plaintextChunk, aad)
    }

    fun sealChunk(
        key32: ByteArray,
        transferId: String,
        chunkIndex: Int,
        plaintextChunk: ByteArray
    ): ByteArray = sealChunk(key32, transferId, chunkIndex, false, plaintextChunk)

    /**
     * Opens an ordered stream chunk sealed with [sealChunk].
     */
    fun openChunk(
        key32: ByteArray,
        transferId: String,
        chunkIndex: Int,
        isFinalChunk: Boolean,
        sealedChunk: ByteArray
    ): ByteArray? {
        val aad = buildChunkAad(transferId, chunkIndex, isFinalChunk)
        return open(key32, sealedChunk, aad)
    }

    fun openChunk(
        key32: ByteArray,
        transferId: String,
        chunkIndex: Int,
        sealedChunk: ByteArray
    ): ByteArray? = openChunk(key32, transferId, chunkIndex, false, sealedChunk)

    private fun buildChunkAad(transferId: String, chunkIndex: Int, isFinal: Boolean): ByteArray {
        val idBytes = transferId.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(idBytes.size + 5).order(ByteOrder.BIG_ENDIAN)
            .put(idBytes)
            .putInt(chunkIndex)
            .put(if (isFinal) 1.toByte() else 0.toByte())
            .array()
    }

    /**
     * HChaCha20 derives a 256-bit subkey from a 256-bit master key and a 128-bit (16-byte) nonce prefix.
     */
    internal fun hChaCha20(key32: ByteArray, nonce16: ByteArray): ByteArray {
        val state = IntArray(16)
        // "expand 32-byte k"
        state[0] = 0x61707865
        state[1] = 0x3320646e
        state[2] = 0x79622d32
        state[3] = 0x6b206574

        val keyBuf = ByteBuffer.wrap(key32).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 8) {
            state[4 + i] = keyBuf.getInt(i * 4)
        }
        val nonceBuf = ByteBuffer.wrap(nonce16).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 4) {
            state[12 + i] = nonceBuf.getInt(i * 4)
        }

        chachaQuarterRounds(state)

        val out = ByteArray(32)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 4) {
            outBuf.putInt(i * 4, state[i])
        }
        for (i in 0 until 4) {
            outBuf.putInt((4 + i) * 4, state[12 + i])
        }
        return out
    }

    private fun chacha20Block(key32: ByteArray, counter: Int, nonce12: ByteArray): ByteArray {
        val initialState = IntArray(16)
        initialState[0] = 0x61707865
        initialState[1] = 0x3320646e
        initialState[2] = 0x79622d32
        initialState[3] = 0x6b206574

        val keyBuf = ByteBuffer.wrap(key32).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 8) {
            initialState[4 + i] = keyBuf.getInt(i * 4)
        }
        initialState[12] = counter
        val nonceBuf = ByteBuffer.wrap(nonce12).order(ByteOrder.LITTLE_ENDIAN)
        initialState[13] = nonceBuf.getInt(0)
        initialState[14] = nonceBuf.getInt(4)
        initialState[15] = nonceBuf.getInt(8)

        val working = initialState.copyOf()
        chachaQuarterRounds(working)

        val out = ByteArray(64)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 16) {
            outBuf.putInt(i * 4, working[i] + initialState[i])
        }
        return out
    }

    private fun chacha20Xor(key32: ByteArray, initialCounter: Int, nonce12: ByteArray, input: ByteArray): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        val output = ByteArray(input.size)
        var offset = 0
        var counter = initialCounter
        while (offset < input.size) {
            val keystream = chacha20Block(key32, counter, nonce12)
            val blockLen = minOf(64, input.size - offset)
            for (i in 0 until blockLen) {
                output[offset + i] = (input[offset + i].toInt() xor keystream[i].toInt()).toByte()
            }
            offset += blockLen
            counter++
        }
        return output
    }

    private fun chachaQuarterRounds(s: IntArray) {
        repeat(10) {
            // Column rounds
            quarterRound(s, 0, 4, 8, 12)
            quarterRound(s, 1, 5, 9, 13)
            quarterRound(s, 2, 6, 10, 14)
            quarterRound(s, 3, 7, 11, 15)
            // Diagonal rounds
            quarterRound(s, 0, 5, 10, 15)
            quarterRound(s, 1, 6, 11, 12)
            quarterRound(s, 2, 7, 8, 13)
            quarterRound(s, 3, 4, 9, 14)
        }
    }

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = (s[d] xor s[a]).rotateLeft(16)
        s[c] += s[d]; s[b] = (s[b] xor s[c]).rotateLeft(12)
        s[a] += s[b]; s[d] = (s[d] xor s[a]).rotateLeft(8)
        s[c] += s[d]; s[b] = (s[b] xor s[c]).rotateLeft(7)
    }

    /**
     * RFC 8439 Poly1305 AEAD authenticator over `[AAD || pad16(AAD) || Ciphertext || pad16(Ciphertext) || lenLE64(AAD) || lenLE64(Ciphertext)]`.
     */
    private fun poly1305Mac(polyKey32: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        val aadPad = (16 - (aad.size % 16)) % 16
        val ctPad = (16 - (ciphertext.size % 16)) % 16
        val totalLen = aad.size + aadPad + ciphertext.size + ctPad + 16
        val macInput = ByteArray(totalLen)
        var pos = 0
        if (aad.isNotEmpty()) {
            System.arraycopy(aad, 0, macInput, pos, aad.size)
            pos += aad.size + aadPad
        }
        if (ciphertext.isNotEmpty()) {
            System.arraycopy(ciphertext, 0, macInput, pos, ciphertext.size)
            pos += ciphertext.size + ctPad
        }
        ByteBuffer.wrap(macInput, pos, 16).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(aad.size.toLong())
            .putLong(ciphertext.size.toLong())

        return poly1305Compute(polyKey32, macInput)
    }

    /**
     * Constant-time 26-bit limb Poly1305 computation (Donna 32/64 algorithm).
     */
    private fun poly1305Compute(key32: ByteArray, msg: ByteArray): ByteArray {
        val r0 = (u32le(key32, 0)) and 0x3ffffffL
        val r1 = (u32le(key32, 3) ushr 2) and 0x3ffff03L
        val r2 = (u32le(key32, 6) ushr 4) and 0x3ffc0ffL
        val r3 = (u32le(key32, 9) ushr 6) and 0x3f03fffL
        val r4 = (u32le(key32, 12) ushr 8) and 0x00fffffL

        val s1 = r1 * 5L
        val s2 = r2 * 5L
        val s3 = r3 * 5L
        val s4 = r4 * 5L

        var h0 = 0L
        var h1 = 0L
        var h2 = 0L
        var h3 = 0L
        var h4 = 0L

        var offset = 0
        while (offset < msg.size) {
            val blockLen = minOf(16, msg.size - offset)
            val block = ByteArray(17)
            System.arraycopy(msg, offset, block, 0, blockLen)
            block[blockLen] = 1

            h0 += u32le(block, 0) and 0x3ffffffL
            h1 += (u32le(block, 3) ushr 2) and 0x3ffffffL
            h2 += (u32le(block, 6) ushr 4) and 0x3ffffffL
            h3 += (u32le(block, 9) ushr 6) and 0x3ffffffL
            h4 += (u32le(block, 12) ushr 8) or ((block[16].toLong() and 0xffL) shl 24)

            val d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1
            var d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2
            var d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3
            var d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4
            var d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0

            var c = d0 ushr 26; h0 = d0 and 0x3ffffffL; d1 += c
            c = d1 ushr 26; h1 = d1 and 0x3ffffffL; d2 += c
            c = d2 ushr 26; h2 = d2 and 0x3ffffffL; d3 += c
            c = d3 ushr 26; h3 = d3 and 0x3ffffffL; d4 += c
            c = d4 ushr 26; h4 = d4 and 0x3ffffffL; h0 += c * 5L
            c = h0 ushr 26; h0 = h0 and 0x3ffffffL; h1 += c

            offset += blockLen
        }

        var c = h1 ushr 26; h1 = h1 and 0x3ffffffL; h2 += c
        c = h2 ushr 26; h2 = h2 and 0x3ffffffL; h3 += c
        c = h3 ushr 26; h3 = h3 and 0x3ffffffL; h4 += c
        c = h4 ushr 26; h4 = h4 and 0x3ffffffL; h0 += c * 5L
        c = h0 ushr 26; h0 = h0 and 0x3ffffffL; h1 += c

        var g0 = h0 + 5L; c = g0 ushr 26; g0 = g0 and 0x3ffffffL
        var g1 = h1 + c; c = g1 ushr 26; g1 = g1 and 0x3ffffffL
        var g2 = h2 + c; c = g2 ushr 26; g2 = g2 and 0x3ffffffL
        var g3 = h3 + c; c = g3 ushr 26; g3 = g3 and 0x3ffffffL
        val g4 = (h4 + c) - (1L shl 26)

        var mask = (g4 ushr 63) - 1L
        g0 = g0 and mask
        g1 = g1 and mask
        g2 = g2 and mask
        g3 = g3 and mask
        val g4Masked = g4 and mask
        mask = mask.inv()
        h0 = (h0 and mask) or g0
        h1 = (h1 and mask) or g1
        h2 = (h2 and mask) or g2
        h3 = (h3 and mask) or g3
        h4 = (h4 and mask) or g4Masked

        var f0 = ((h0 or (h1 shl 26)) and 0xffffffffL) + u32le(key32, 16)
        var f1 = (((h1 ushr 6) or (h2 shl 20)) and 0xffffffffL) + u32le(key32, 20)
        var f2 = (((h2 ushr 12) or (h3 shl 14)) and 0xffffffffL) + u32le(key32, 24)
        var f3 = (((h3 ushr 18) or (h4 shl 8)) and 0xffffffffL) + u32le(key32, 28)

        f1 += f0 ushr 32; f0 = f0 and 0xffffffffL
        f2 += f1 ushr 32; f1 = f1 and 0xffffffffL
        f3 += f2 ushr 32; f2 = f2 and 0xffffffffL

        val tag = ByteArray(16)
        ByteBuffer.wrap(tag).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(f0.toInt())
            .putInt(f1.toInt())
            .putInt(f2.toInt())
            .putInt(f3.toInt())
        return tag
    }

    private fun u32le(buf: ByteArray, offset: Int): Long {
        return (buf[offset].toLong() and 0xffL) or
            ((buf[offset + 1].toLong() and 0xffL) shl 8) or
            ((buf[offset + 2].toLong() and 0xffL) shl 16) or
            ((buf[offset + 3].toLong() and 0xffL) shl 24)
    }
}
