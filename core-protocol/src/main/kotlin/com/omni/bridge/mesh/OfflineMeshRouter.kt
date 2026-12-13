package com.omni.bridge.mesh

import java.security.MessageDigest

enum class MeshDeliveryStatus(val label: String) {
    STORED_LOCAL("Queued"),
    RELAYED("Relayed"),
    DELIVERED("Delivered")
}

data class MeshStoredEnvelope(
    val envelopeId: String,
    val originDeviceId: String,
    val originDeviceName: String,
    val targetDeviceId: String,
    val hopsRemaining: Int,
    val createdAtMs: Long,
    val ratchetMessageIndex: Int,
    val payloadCiphertextBase64: String,
    val isVoicePtt: Boolean = false,
    val contentDigestSha256: String = "",
    val senderPubKeyBase64: String = "",
    val senderX25519PubBase64: String = "",
    val ephemeralX25519PubBase64: String = "",
    val signatureBase64: String = "",
    val ratchetEpoch: Int = 0,
    val isX3dhDirect: Boolean = false
)

data class MeshIngestResult(
    val accepted: Boolean,
    val stored: MeshStoredEnvelope?,
    val relayCopy: MeshStoredEnvelope?
)

data class MeshChatMessage(
    val id: String,
    val senderDeviceId: String,
    val senderName: String,
    val text: String,
    val isFromLocal: Boolean,
    val targetDeviceId: String = "*",
    val isEncryptedE2e: Boolean = true,
    val isVoiceNote: Boolean = false,
    val voiceClipBase64: String = "",
    val hopsUsed: Int = 0,
    val deliveryStatus: MeshDeliveryStatus = MeshDeliveryStatus.DELIVERED,
    val timestampMs: Long = System.currentTimeMillis()
)

data class ActiveTypingPeer(
    val deviceId: String,
    val displayName: String,
    val expiresAtMs: Long
)

/**
 * Pure-Kotlin Store-and-Forward Epidemic Mesh Router:
 * - Enforces `MAX_HOPS = 7` TTL decrement and drops expired frames (`hopsRemaining <= 0`).
 * - Deduplicates envelopes via a bounded LRU `SeenSet` keyed by SHA-256 digest.
 * - Distinguishes fresh final-hop local delivery (`hopsRemaining == 1`) from duplicates/expired frames.
 * - Computes `StoreDigest` diffs so newly encountered offline peers automatically exchange missing envelopes.
 * - Supports export/restore snapshots for durable offline queue persistence across restarts.
 * - Tracks live typing indicators with a 3-second auto-expiry.
 */
class OfflineMeshRouter(
    private val maxSeenEntries: Int = 2048,
    private val maxStoredEnvelopes: Int = 256
) {
    private val seenSet = object : LinkedHashMap<String, Long>(maxSeenEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > maxSeenEntries
    }

    private val envelopeStore = LinkedHashMap<String, MeshStoredEnvelope>()
    private val typingPeers = LinkedHashMap<String, ActiveTypingPeer>()

    @Synchronized
    fun computeDigestKey(envelope: MeshStoredEnvelope): String {
        if (envelope.contentDigestSha256.isNotBlank()) return envelope.contentDigestSha256
        val material = "${envelope.envelopeId}|${envelope.originDeviceId}|${envelope.createdAtMs}|${envelope.ratchetEpoch}|${envelope.payloadCiphertextBase64}"
        return MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Ingests an incoming or locally generated envelope, returning full local-delivery & relay status.
     * Final-hop envelopes (`hopsRemaining == 1`) return `accepted = true`, `stored != null`, and `relayCopy = null`
     * so the destination node decrypts and renders the message locally without forwarding it further.
     */
    @Synchronized
    fun ingestEnvelopeDetailed(envelope: MeshStoredEnvelope): MeshIngestResult {
        if (envelope.hopsRemaining <= 0) return MeshIngestResult(accepted = false, stored = null, relayCopy = null)
        val digest = computeDigestKey(envelope)
        if (seenSet.containsKey(digest)) return MeshIngestResult(accepted = false, stored = null, relayCopy = null)
        seenSet[digest] = System.currentTimeMillis()

        val normalized = envelope.copy(
            hopsRemaining = envelope.hopsRemaining.coerceAtMost(MAX_HOPS),
            contentDigestSha256 = digest
        )
        envelopeStore[normalized.envelopeId] = normalized
        while (envelopeStore.size > maxStoredEnvelopes) {
            val first = envelopeStore.keys.firstOrNull() ?: break
            envelopeStore.remove(first)
        }
        val nextHops = normalized.hopsRemaining - 1
        val relay = if (nextHops > 0) normalized.copy(hopsRemaining = nextHops) else null
        return MeshIngestResult(accepted = true, stored = normalized, relayCopy = relay)
    }

    /**
     * Ingests an incoming or locally generated envelope.
     * Returns a decremented copy to relay if it is fresh and has `hopsRemaining > 1`, or `null` if duplicate/expired/final-hop.
     */
    @Synchronized
    fun ingestEnvelope(envelope: MeshStoredEnvelope): MeshStoredEnvelope? =
        ingestEnvelopeDetailed(envelope).relayCopy

    @Synchronized
    fun exportStoredEnvelopes(limit: Int = maxStoredEnvelopes): List<MeshStoredEnvelope> {
        val values = envelopeStore.values.toList()
        return if (values.size <= limit) values else values.takeLast(limit)
    }

    @Synchronized
    fun restoreStoredEnvelopes(envelopes: List<MeshStoredEnvelope>): Int {
        var restored = 0
        envelopes.forEach { raw ->
            if (raw.hopsRemaining <= 0 || raw.envelopeId.isBlank()) return@forEach
            val digest = computeDigestKey(raw)
            if (seenSet.containsKey(digest)) return@forEach
            seenSet[digest] = raw.createdAtMs.coerceAtLeast(1L)
            val normalized = raw.copy(
                hopsRemaining = raw.hopsRemaining.coerceAtMost(MAX_HOPS),
                contentDigestSha256 = digest
            )
            envelopeStore[normalized.envelopeId] = normalized
            restored++
        }
        while (envelopeStore.size > maxStoredEnvelopes) {
            val first = envelopeStore.keys.firstOrNull() ?: break
            envelopeStore.remove(first)
        }
        return restored
    }

    @Synchronized
    fun currentStoreDigestIds(): Set<String> = envelopeStore.keys.toSet()

    @Synchronized
    fun computeEnvelopesMissingFromPeer(remoteKnownIds: Set<String>): List<MeshStoredEnvelope> {
        return envelopeStore.values.filter { it.envelopeId !in remoteKnownIds && it.hopsRemaining > 0 }
    }

    @Synchronized
    fun updateTyping(deviceId: String, displayName: String, isTyping: Boolean, nowMs: Long = System.currentTimeMillis()): List<ActiveTypingPeer> {
        if (isTyping) {
            typingPeers[deviceId] = ActiveTypingPeer(
                deviceId = deviceId,
                displayName = displayName.ifBlank { deviceId },
                expiresAtMs = nowMs + TYPING_TIMEOUT_MS
            )
        } else {
            typingPeers.remove(deviceId)
        }
        return activeTypingPeers(nowMs)
    }

    @Synchronized
    fun activeTypingPeers(nowMs: Long = System.currentTimeMillis()): List<ActiveTypingPeer> {
        val expired = typingPeers.values.filter { it.expiresAtMs <= nowMs }.map { it.deviceId }
        expired.forEach { typingPeers.remove(it) }
        return typingPeers.values.toList()
    }

    @Synchronized
    fun seenCount(): Int = seenSet.size

    @Synchronized
    fun storedCount(): Int = envelopeStore.size

    companion object {
        const val MAX_HOPS = 7
        const val TYPING_TIMEOUT_MS = 3_000L
    }
}
