package com.omni.bridge.telephony

import android.content.SharedPreferences
import com.omni.bridge.PacketCodec
import com.omni.bridge.PeerPersonalDataSnapshot
import com.omni.bridge.PersonalDataSyncManager
import com.omni.bridge.PersonalDataUiState
import com.omni.bridge.SentSmsCacheEntry
import com.omni.bridge.SmsMessageEntry
import com.omni.bridge.SmsThreadSummary
import kotlinx.serialization.encodeToString
import kotlin.math.abs

/**
 * Manages durable per-peer personal data snapshots and the local sent-via-Bridge SMS cache
 * (merging outgoing messages that Android's SMS provider hasn't indexed yet into threads).
 */
class PeerSentSmsCacheStore(
    private val cachePrefs: SharedPreferences,
    private val contactNameLookup: (String) -> String?
) {
    private val sentViaBridgeCache = mutableListOf<SentSmsCacheEntry>()
    val perPeerSnapshots: MutableMap<String, PeerPersonalDataSnapshot> = mutableMapOf()

    fun loadFromDisk() {
        loadSentSmsCacheFromDisk()
        loadPerPeerSnapshotsFromDisk()
    }

    fun recordSentSms(
        recipient: String,
        body: String,
        threadId: Long? = null,
        requestId: String = "sms-${System.currentTimeMillis()}",
        timestampMs: Long = System.currentTimeMillis(),
        simSlotIndex: Int = -1,
        deliveryState: String = "SENT",
        sentTimestampMs: Long = timestampMs,
        deliveredTimestampMs: Long = 0L
    ) {
        val cleanRecipient = recipient.trim()
        val cleanBody = body.trim()
        if (cleanRecipient.isEmpty() || cleanBody.isEmpty()) return
        val normalized = PersonalDataSyncManager.normalizePhone(cleanRecipient).takeLast(10)
        synchronized(sentViaBridgeCache) {
            sentViaBridgeCache.add(
                0,
                SentSmsCacheEntry(
                    requestId = requestId,
                    threadId = threadId,
                    recipient = cleanRecipient,
                    normalizedRecipient = normalized,
                    body = cleanBody,
                    timestampMs = timestampMs,
                    simSlotIndex = simSlotIndex,
                    deliveryState = deliveryState,
                    sentTimestampMs = sentTimestampMs,
                    deliveredTimestampMs = deliveredTimestampMs
                )
            )
            if (sentViaBridgeCache.size > PersonalDataSyncManager.MAX_SENT_CACHE_SIZE) {
                sentViaBridgeCache.removeAt(sentViaBridgeCache.lastIndex)
            }
            persistSentSmsCacheToDiskLocked()
        }
    }

    fun updateSentSmsDelivery(
        requestId: String,
        deliveryState: String,
        sentTimestampMs: Long,
        deliveredTimestampMs: Long
    ) {
        synchronized(sentViaBridgeCache) {
            val idx = sentViaBridgeCache.indexOfFirst { it.requestId == requestId }
            if (idx >= 0) {
                val prev = sentViaBridgeCache[idx]
                sentViaBridgeCache[idx] = prev.copy(
                    deliveryState = deliveryState,
                    sentTimestampMs = if (sentTimestampMs > 0L) sentTimestampMs else prev.sentTimestampMs,
                    deliveredTimestampMs = if (deliveredTimestampMs > 0L) deliveredTimestampMs else prev.deliveredTimestampMs
                )
                persistSentSmsCacheToDiskLocked()
            }
        }
    }

    fun mergeIntoThreadMessages(
        threadId: Long,
        providerMessages: List<SmsMessageEntry>,
        threadAddress: String? = null
    ): List<SmsMessageEntry> {
        val cachedSnapshot = synchronized(sentViaBridgeCache) { sentViaBridgeCache.toList() }
        if (cachedSnapshot.isEmpty()) return providerMessages

        val resolvedPhone = threadAddress?.let { PersonalDataSyncManager.normalizePhone(it).takeLast(10) }
            ?: providerMessages.firstOrNull()?.sender?.let { PersonalDataSyncManager.normalizePhone(it).takeLast(10) }
            ?: ""

        val missingEntries = cachedSnapshot.filter { cached ->
            val matchesThread = (cached.threadId != null && cached.threadId == threadId) ||
                (resolvedPhone.isNotEmpty() && cached.normalizedRecipient == resolvedPhone)
            if (!matchesThread) return@filter false
            val alreadyInProvider = providerMessages.any { msg ->
                msg.isOutgoing &&
                    msg.body.trim() == cached.body &&
                    abs(msg.timestampMs - cached.timestampMs) <= 60_000L
            }
            !alreadyInProvider
        }.map { cached ->
            SmsMessageEntry(
                messageId = cached.timestampMs,
                sender = cached.recipient,
                body = cached.body,
                timestampMs = cached.timestampMs,
                isOutgoing = true,
                isRead = true,
                simSlotIndex = cached.simSlotIndex,
                deliveryState = cached.deliveryState,
                sentTimestampMs = cached.sentTimestampMs,
                deliveredTimestampMs = cached.deliveredTimestampMs,
                simSlotLabel = if (cached.simSlotIndex >= 0) "SIM ${cached.simSlotIndex + 1}" else ""
            )
        }

        if (missingEntries.isEmpty()) return providerMessages
        return (providerMessages + missingEntries).sortedBy { it.timestampMs }
    }

    fun mergeIntoThreads(providerThreads: List<SmsThreadSummary>): List<SmsThreadSummary> {
        val cachedSnapshot = synchronized(sentViaBridgeCache) { sentViaBridgeCache.toList() }
        if (cachedSnapshot.isEmpty()) return providerThreads

        val result = providerThreads.toMutableList()
        cachedSnapshot.forEach { cached ->
            val targetIdx = result.indexOfFirst { summary ->
                (cached.threadId != null && summary.threadId == cached.threadId) ||
                    (cached.normalizedRecipient.isNotEmpty() &&
                        PersonalDataSyncManager.normalizePhone(summary.address).takeLast(10) == cached.normalizedRecipient)
            }
            val syntheticEntry = SmsMessageEntry(
                messageId = cached.timestampMs,
                sender = cached.recipient,
                body = cached.body,
                timestampMs = cached.timestampMs,
                isOutgoing = true,
                isRead = true,
                simSlotIndex = cached.simSlotIndex,
                deliveryState = cached.deliveryState,
                sentTimestampMs = cached.sentTimestampMs,
                deliveredTimestampMs = cached.deliveredTimestampMs,
                simSlotLabel = if (cached.simSlotIndex >= 0) "SIM ${cached.simSlotIndex + 1}" else ""
            )
            if (targetIdx >= 0) {
                val existing = result[targetIdx]
                val alreadyPresent = existing.recentMessages.any { msg ->
                    msg.isOutgoing &&
                        msg.body.trim() == cached.body &&
                        abs(msg.timestampMs - cached.timestampMs) <= 60_000L
                }
                if (!alreadyPresent) {
                    val updatedMsgs = (existing.recentMessages + syntheticEntry)
                        .sortedBy { it.timestampMs }
                        .takeLast(PersonalDataSyncManager.MAX_MESSAGES_PER_THREAD)
                    val newestTs = maxOf(existing.lastTimestampMs, cached.timestampMs)
                    val newestSnippet = if (cached.timestampMs >= existing.lastTimestampMs) cached.body else existing.snippet
                    result[targetIdx] = existing.copy(
                        snippet = newestSnippet,
                        lastTimestampMs = newestTs,
                        recentMessages = updatedMsgs
                    )
                }
            } else {
                val syntheticTid = cached.threadId ?: (abs(cached.normalizedRecipient.hashCode().toLong()) + 900_000L)
                result.add(
                    SmsThreadSummary(
                        threadId = syntheticTid,
                        address = cached.recipient,
                        contactName = contactNameLookup(cached.recipient),
                        snippet = cached.body,
                        lastTimestampMs = cached.timestampMs,
                        unreadCount = 0,
                        recentMessages = listOf(syntheticEntry)
                    )
                )
            }
        }
        return result.sortedByDescending { it.lastTimestampMs }
    }

    fun persistPeerSnapshot(state: PersonalDataUiState) {
        val pid = state.activePeerId.trim()
        if (pid.isEmpty()) return
        perPeerSnapshots[pid] = PeerPersonalDataSnapshot(
            contacts = state.contacts.take(150),
            callHistory = state.callHistory.take(100),
            smsThreads = state.smsThreads.take(60),
            hasMoreContacts = state.hasMoreContacts,
            hasMoreCallHistory = state.hasMoreCallHistory,
            hasMoreSmsThreads = state.hasMoreSmsThreads,
            activeThreadId = state.activeThreadId,
            lastContactsSyncMs = state.lastContactsSyncMs,
            lastCallHistorySyncMs = state.lastCallHistorySyncMs,
            lastSmsSyncMs = state.lastSmsSyncMs
        )
        persistPerPeerSnapshotsMap()
    }

    fun clearPeerCache(peerId: String): Boolean {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return false
        val keysToRemove = perPeerSnapshots.keys.filter { it.equals(cleanId, ignoreCase = true) }
        keysToRemove.forEach { perPeerSnapshots.remove(it) }
        persistPerPeerSnapshotsMap()
        return true
    }

    fun clearAll() {
        perPeerSnapshots.clear()
        synchronized(sentViaBridgeCache) {
            sentViaBridgeCache.clear()
        }
        runCatching {
            cachePrefs.edit().clear().apply()
        }
    }

    private fun persistPerPeerSnapshotsMap() {
        val encoded = runCatching {
            PacketCodec.json.encodeToString(perPeerSnapshots.toMap())
        }.getOrDefault("{}")
        cachePrefs.edit().putString(KEY_PER_PEER_SNAPSHOTS, encoded).apply()
    }

    private fun loadPerPeerSnapshotsFromDisk() {
        val raw = cachePrefs.getString(KEY_PER_PEER_SNAPSHOTS, "{}").orEmpty()
        val parsed = runCatching {
            PacketCodec.json.decodeFromString<Map<String, PeerPersonalDataSnapshot>>(raw)
        }.getOrDefault(emptyMap())
        perPeerSnapshots.clear()
        perPeerSnapshots.putAll(parsed)
    }

    private fun persistSentSmsCacheToDiskLocked() {
        val encoded = runCatching {
            PacketCodec.json.encodeToString(sentViaBridgeCache.toList())
        }.getOrDefault("[]")
        cachePrefs.edit().putString(KEY_SENT_SMS_CACHE, encoded).apply()
    }

    private fun loadSentSmsCacheFromDisk() {
        val raw = cachePrefs.getString(KEY_SENT_SMS_CACHE, "[]").orEmpty()
        val parsed = runCatching {
            PacketCodec.json.decodeFromString<List<SentSmsCacheEntry>>(raw)
        }.getOrDefault(emptyList())
        synchronized(sentViaBridgeCache) {
            sentViaBridgeCache.clear()
            sentViaBridgeCache.addAll(parsed.take(PersonalDataSyncManager.MAX_SENT_CACHE_SIZE))
        }
    }

    companion object {
        private const val KEY_SENT_SMS_CACHE = "sent_via_bridge_cache"
        private const val KEY_PER_PEER_SNAPSHOTS = "per_peer_snapshots"
    }
}
