package com.omni.bridge.transport

import com.google.crypto.tink.subtle.X25519
import com.omni.bridge.security.BlindTagGenerator
import com.omni.bridge.security.LinkCipherSuite
import com.omni.bridge.security.LinkRole
import com.omni.bridge.security.LinkSeal
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.UUID

/**
 * Result of negotiating a Bluetooth RFCOMM framing mode.
 * Always produces authenticated multiplexed binary frames (`[16B Channel UUID][4B BE Length][LinkSeal AEAD payload]`).
 * Legacy plaintext fallback has been removed; unauthenticated or timed-out streams fail closed.
 */
sealed class RfcommSessionChannel {
    data class MultiplexedEncrypted(
        val input: DataInputStream,
        val output: DataOutputStream,
        val seal: LinkSeal
    ) : RfcommSessionChannel()
}

data class RfcommMuxFrame(
    val channelUuid: UUID,
    val payload: ByteArray
)

/**
 * Multiplexed + LinkSeal AEAD frame engine for Bluetooth Classic RFCOMM sockets.
 *
 * Wire Handshake v2 (53 bytes, Forward-Secret Ephemeral X25519):
 * - `[0..3]` Magic `"SBMX"` (`0x53, 0x42, 0x4D, 0x58`)
 * - `[4]` Protocol version (`0x02`, with `0x01` PSK fallback reader)
 * - `[5..20]` 16-byte ephemeral session salt
 * - `[21..52]` 32-byte ephemeral X25519 public key (v2 only)
 *
 * Wire Frame:
 * - `[0..15]` 16-byte Channel UUID (big-endian MSB + LSB)
 * - `[16..19]` 4-byte big-endian encrypted frame length
 * - `[20..N]` Directional [LinkSeal] AEAD ciphertext (bound to Channel UUID as AAD)
 */
object RfcommFrameMux {

    private val MAGIC = byteArrayOf(0x53, 0x42, 0x4D, 0x58) // "SBMX"
    private const val PROTOCOL_VERSION_V1: Byte = 0x01
    private const val PROTOCOL_VERSION_V2: Byte = 0x02
    private const val SALT_BYTES = 16
    private const val X25519_PUB_BYTES = 32
    private const val HANDSHAKE_V2_BYTES = 4 + 1 + SALT_BYTES + X25519_PUB_BYTES // 53 bytes
    private const val MAX_FRAME_BYTES = 512 * 1024

    val MESH_CHANNEL_UUID: UUID = UUID.fromString("8c6e4b20-7f1a-4b1e-9d2a-010203040503")

    private data class RemoteHello(
        val version: Byte,
        val salt: ByteArray,
        val ephemeralPubKey: ByteArray?
    )

    @Volatile
    private var negotiationWatchdog: java.util.concurrent.ScheduledExecutorService? = null

    private fun getOrCreateWatchdog(): java.util.concurrent.ScheduledExecutorService {
        val existing = negotiationWatchdog
        if (existing != null && !existing.isShutdown) return existing
        return synchronized(this) {
            val current = negotiationWatchdog
            if (current != null && !current.isShutdown) {
                current
            } else {
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                    Thread(r, "RfcommMuxNegotiationWatchdog").apply { isDaemon = true }
                }.also { negotiationWatchdog = it }
            }
        }
    }

    fun shutdown() {
        synchronized(this) {
            runCatching { negotiationWatchdog?.shutdownNow() }
            negotiationWatchdog = null
        }
    }

    fun negotiate(
        rawInput: InputStream,
        rawOutput: OutputStream,
        linkKey: ByteArray?,
        isInitiator: Boolean,
        negotiationTimeoutMs: Long = 4_000L,
        onTimeoutClose: (() -> Unit)? = null,
        isPairedPeer: Boolean = false
    ): RfcommSessionChannel.MultiplexedEncrypted {
        val pushback = PushbackInputStream(rawInput, HANDSHAKE_V2_BYTES)
        val localSalt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val localEphPriv = X25519.generatePrivateKey()
        val localEphPub = X25519.publicFromPrivate(localEphPriv)
        val localHello = buildHelloHeaderV2(localSalt, localEphPub)
        val hasValidLinkKey = linkKey != null && linkKey.size >= 16
        if (isPairedPeer && !hasValidLinkKey) {
            throw SecurityException("Paired RFCOMM peer requires a valid linkKey for authenticated v2 key derivation")
        }

        val watchdogFuture = if (negotiationTimeoutMs > 0L && onTimeoutClose != null) {
            runCatching {
                getOrCreateWatchdog().schedule(
                    { runCatching { onTimeoutClose.invoke() } },
                    negotiationTimeoutMs,
                    java.util.concurrent.TimeUnit.MILLISECONDS
                )
            }.getOrNull()
        } else {
            null
        }

        val remoteHello = try {
            if (isInitiator) {
                rawOutput.write(localHello)
                rawOutput.flush()
                tryReadRemoteHello(pushback)
                    ?: throw SecurityException("RFCOMM encrypted handshake failed or timed out; plaintext fallback is prohibited")
            } else {
                val remote = tryReadRemoteHello(pushback)
                    ?: throw SecurityException("RFCOMM encrypted handshake failed or timed out; plaintext fallback is prohibited")
                val reply = if (remote.version == PROTOCOL_VERSION_V2) {
                    localHello
                } else {
                    buildHelloHeaderV1(localSalt)
                }
                rawOutput.write(reply)
                rawOutput.flush()
                remote
            }
        } finally {
            runCatching { watchdogFuture?.cancel(false) }
        }

        val combinedSalt = if (isInitiator) {
            combineSalts(localSalt, remoteHello.salt)
        } else {
            combineSalts(remoteHello.salt, localSalt)
        }
        val masterKey = if (remoteHello.version == PROTOCOL_VERSION_V2 && remoteHello.ephemeralPubKey != null) {
            val dhSecret = X25519.computeSharedSecret(localEphPriv, remoteHello.ephemeralPubKey)
            val mixPairedLinkKey = isPairedPeer && hasValidLinkKey
            val ikm = if (mixPairedLinkKey) {
                ByteArray(dhSecret.size + linkKey!!.size).also { buf ->
                    System.arraycopy(dhSecret, 0, buf, 0, dhSecret.size)
                    System.arraycopy(linkKey, 0, buf, dhSecret.size, linkKey.size)
                }
            } else {
                dhSecret
            }
            val infoLabel = if (mixPairedLinkKey) {
                "bridge-rfcomm-v2-paired-master".toByteArray(Charsets.UTF_8)
            } else {
                "bridge-rfcomm-v2-ephemeral-master".toByteArray(Charsets.UTF_8)
            }
            BlindTagGenerator.hkdfSha256(
                ikm = ikm,
                salt = combinedSalt,
                info = infoLabel,
                length = 32
            )
        } else if (hasValidLinkKey) {
            linkKey!!
        } else {
            throw SecurityException("RFCOMM v1 handshake requires a valid paired linkKey")
        }

        val seal = LinkSeal(
            masterKey = masterKey,
            role = if (isInitiator) LinkRole.INITIATOR else LinkRole.RESPONDER,
            sessionSalt = combinedSalt,
            preferredCipher = LinkCipherSuite.XCHACHA20_POLY1305
        )
        return RfcommSessionChannel.MultiplexedEncrypted(
            input = DataInputStream(pushback),
            output = DataOutputStream(rawOutput),
            seal = seal
        )
    }

    fun writeFrame(
        output: DataOutputStream,
        channelUuid: UUID,
        plaintext: ByteArray,
        seal: LinkSeal
    ) {
        val uuidBytes = uuidToBytes(channelUuid)
        val sealed = seal.seal(plaintext, associatedData = uuidBytes)
        output.write(uuidBytes)
        output.writeInt(sealed.size)
        output.write(sealed)
        output.flush()
    }

    fun readFrame(input: DataInputStream, seal: LinkSeal): RfcommMuxFrame? {
        val uuidBytes = ByteArray(16)
        input.readFully(uuidBytes)
        val len = input.readInt()
        if (len <= 0 || len > MAX_FRAME_BYTES) return null
        val sealed = ByteArray(len)
        input.readFully(sealed)
        val plaintext = seal.open(sealed, associatedData = uuidBytes) ?: return null
        return RfcommMuxFrame(channelUuid = bytesToUuid(uuidBytes), payload = plaintext)
    }

    private fun buildHelloHeaderV1(salt: ByteArray): ByteArray {
        val out = ByteArray(4 + 1 + SALT_BYTES)
        System.arraycopy(MAGIC, 0, out, 0, 4)
        out[4] = PROTOCOL_VERSION_V1
        System.arraycopy(salt, 0, out, 5, SALT_BYTES)
        return out
    }

    private fun buildHelloHeaderV2(salt: ByteArray, ephPub: ByteArray): ByteArray {
        val out = ByteArray(HANDSHAKE_V2_BYTES)
        System.arraycopy(MAGIC, 0, out, 0, 4)
        out[4] = PROTOCOL_VERSION_V2
        System.arraycopy(salt, 0, out, 5, SALT_BYTES)
        System.arraycopy(ephPub, 0, out, 5 + SALT_BYTES, X25519_PUB_BYTES)
        return out
    }

    private fun tryReadRemoteHello(input: PushbackInputStream): RemoteHello? {
        val first = input.read()
        if (first < 0) return null
        if (first.toByte() != MAGIC[0]) {
            input.unread(first)
            return null
        }
        val restMagic = ByteArray(4)
        restMagic[0] = first.toByte()
        var readSoFar = 1
        while (readSoFar < 4) {
            val n = input.read(restMagic, readSoFar, 4 - readSoFar)
            if (n < 0) return null
            readSoFar += n
        }
        if (restMagic[1] != MAGIC[1] || restMagic[2] != MAGIC[2] || restMagic[3] != MAGIC[3]) {
            input.unread(restMagic)
            return null
        }
        val versionByte = input.read()
        if (versionByte != PROTOCOL_VERSION_V1.toInt() && versionByte != PROTOCOL_VERSION_V2.toInt()) {
            return null
        }
        val remoteSalt = readExactBytes(input, SALT_BYTES) ?: return null
        val remotePub = if (versionByte == PROTOCOL_VERSION_V2.toInt()) {
            readExactBytes(input, X25519_PUB_BYTES) ?: return null
        } else {
            null
        }
        return RemoteHello(
            version = versionByte.toByte(),
            salt = remoteSalt,
            ephemeralPubKey = remotePub
        )
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray? {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            if (n < 0) return null
            offset += n
        }
        return out
    }

    private fun combineSalts(initiatorSalt: ByteArray, responderSalt: ByteArray): ByteArray {
        val combined = ByteArray(SALT_BYTES * 2)
        System.arraycopy(initiatorSalt, 0, combined, 0, SALT_BYTES)
        System.arraycopy(responderSalt, 0, combined, SALT_BYTES, SALT_BYTES)
        return combined
    }

    fun uuidToBytes(uuid: UUID): ByteArray {
        return ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putLong(uuid.mostSignificantBits)
            .putLong(uuid.leastSignificantBits)
            .array()
    }

    fun bytesToUuid(bytes: ByteArray): UUID {
        val bb = ByteBuffer.wrap(bytes, 0, 16).order(ByteOrder.BIG_ENDIAN)
        return UUID(bb.long, bb.long)
    }
}
