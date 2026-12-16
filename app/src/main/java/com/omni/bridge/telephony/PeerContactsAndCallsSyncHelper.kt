package com.omni.bridge.telephony

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.ContactsContract
import android.util.Base64
import androidx.core.content.ContextCompat
import com.omni.bridge.CallLogRecord
import com.omni.bridge.ContactMutationOp
import com.omni.bridge.ControlPacket
import com.omni.bridge.PeerPersonalDataSnapshot
import com.omni.bridge.PersonalDataSyncManager
import com.omni.bridge.PersonalDataUiState
import com.omni.bridge.SyncedContactEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/**
 * Coordinates contacts and call-history querying, deduplication, paged streaming, remote
 * mutation commands, and per-peer snapshot updates for [PersonalDataSyncManager].
 */
class PeerContactsAndCallsSyncHelper(
    private val context: Context,
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<PersonalDataUiState>,
    private val cacheStore: PeerSentSmsCacheStore,
    private val omniContactsAndCallsEngine: OmniContactsAndCallsEngine,
    private val localDeviceIdProvider: () -> String,
    private val isBluetoothOnlyProvider: () -> Boolean,
    private val adaptivePageSizeProvider: () -> Int,
    private val onSendPacket: (ControlPacket) -> Boolean
) {
    @Volatile
    private var contactsAutoStreamJob: Job? = null

    @SuppressLint("Range")
    fun queryLocalContacts(
        maxContacts: Int = Int.MAX_VALUE,
        includeThumbnails: Boolean = !isBluetoothOnlyProvider()
    ): List<SyncedContactEntry> {
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) return emptyList()
        val rich = omniContactsAndCallsEngine.loadRichContacts(
            maxContacts = maxContacts.coerceAtMost(2_000),
            includeThumbnails = includeThumbnails
        )
        if (rich.isNotEmpty()) return rich

        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
        )

        val deduped = LinkedHashMap<String, SyncedContactEntry>()
        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)

                while (cursor.moveToNext() && deduped.size < maxContacts) {
                    val contactId = if (idIdx >= 0) cursor.getString(idIdx).orEmpty() else ""
                    val displayName = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                    val rawNumber = if (numIdx >= 0) cursor.getString(numIdx).orEmpty() else ""
                    val photoUri = if (photoIdx >= 0) cursor.getString(photoIdx) else null

                    val normalizedNumber = PersonalDataSyncManager.normalizePhone(rawNumber)
                    if (displayName.isBlank() || normalizedNumber.isBlank()) continue

                    val key = "${contactId}_$normalizedNumber"
                    if (!deduped.containsKey(key)) {
                        val thumbBase64 = if (
                            includeThumbnails &&
                            deduped.size < PersonalDataSyncManager.MAX_THUMBNAIL_CONTACTS &&
                            !photoUri.isNullOrBlank()
                        ) {
                            loadCompactThumbnailBase64(photoUri)
                        } else {
                            null
                        }
                        deduped[key] = SyncedContactEntry(
                            contactId = contactId.ifBlank { key },
                            displayName = displayName,
                            phoneNumber = rawNumber.trim(),
                            photoUri = photoUri,
                            thumbnailBase64 = thumbBase64
                        )
                    }
                }
            }
        }
        return deduped.values.toList()
    }

    fun sendOrExecuteContactMutation(
        command: ControlPacket.RemoteContactMutationCommand,
        isHubRole: Boolean
    ): Boolean {
        return if (isHubRole && hasPermission(Manifest.permission.WRITE_CONTACTS)) {
            handleRemoteContactMutationCommand(command)
        } else {
            val sent = onSendPacket(command)
            if (sent) {
                val current = stateFlow.value.contacts.toMutableList()
                when (command.operation) {
                    ContactMutationOp.CREATE -> {
                        val newEntry = SyncedContactEntry(
                            contactId = command.contactId.ifBlank { "remote-${System.currentTimeMillis()}" },
                            displayName = command.displayName.trim(),
                            phoneNumber = command.phoneNumber.trim(),
                            additionalPhones = command.additionalPhones,
                            emails = if (command.email.isNotBlank()) listOf(command.email.trim()) else emptyList(),
                            organization = command.organization.takeIf { it.isNotBlank() },
                            postalAddress = command.postalAddress.takeIf { it.isNotBlank() },
                            notes = command.notes.takeIf { it.isNotBlank() },
                            isStarred = command.isStarred
                        )
                        current.add(0, newEntry)
                    }
                    ContactMutationOp.UPDATE -> {
                        val idx = current.indexOfFirst { it.contactId == command.contactId }
                        val updatedEntry = SyncedContactEntry(
                            contactId = command.contactId,
                            displayName = command.displayName.trim(),
                            phoneNumber = command.phoneNumber.trim(),
                            additionalPhones = command.additionalPhones,
                            emails = if (command.email.isNotBlank()) listOf(command.email.trim()) else emptyList(),
                            organization = command.organization.takeIf { it.isNotBlank() },
                            postalAddress = command.postalAddress.takeIf { it.isNotBlank() },
                            notes = command.notes.takeIf { it.isNotBlank() },
                            isStarred = command.isStarred
                        )
                        if (idx >= 0) current[idx] = updatedEntry else current.add(0, updatedEntry)
                    }
                    ContactMutationOp.DELETE -> {
                        current.removeAll { it.contactId == command.contactId }
                    }
                }
                stateFlow.value = stateFlow.value.copy(
                    contacts = current,
                    lastStatusNote = "Sent contact ${command.operation.name.lowercase()} for ${command.displayName}"
                )
            }
            sent
        }
    }

    fun handleRemoteContactMutationCommand(command: ControlPacket.RemoteContactMutationCommand): Boolean {
        val ok = omniContactsAndCallsEngine.executeContactMutation(command)
        if (ok) {
            scope.launch {
                syncContactsToPeers(pageOffset = 0, pageSize = adaptivePageSizeProvider())
            }
            stateFlow.value = stateFlow.value.copy(
                lastStatusNote = "Applied contact ${command.operation.name.lowercase()}: ${command.displayName}"
            )
        } else {
            stateFlow.value = stateFlow.value.copy(
                lastStatusNote = "Contact ${command.operation.name.lowercase()} failed (check WRITE_CONTACTS)"
            )
        }
        return ok
    }

    fun syncContactsToPeers(
        pageOffset: Int = 0,
        pageSize: Int = adaptivePageSizeProvider(),
        autoStreamRemainingPages: Boolean = (pageOffset == 0)
    ): List<SyncedContactEntry> {
        val isBtOnly = isBluetoothOnlyProvider()
        val includeThumbs = !isBtOnly
        val allContacts = queryLocalContacts(maxContacts = 2_000, includeThumbnails = includeThumbs)
        val safeOffset = pageOffset.coerceAtLeast(0)
        val effectivePageSize = if (pageOffset == 0) {
            if (isBtOnly) pageSize.coerceAtLeast(80) else pageSize.coerceAtLeast(150)
        } else {
            pageSize.coerceAtLeast(1)
        }
        val page = allContacts.drop(safeOffset).take(effectivePageSize)
        val hasMore = (safeOffset + page.size) < allContacts.size
        val now = System.currentTimeMillis()
        val packet = ControlPacket.ContactsSyncPacket(
            contacts = page,
            syncedAtMs = now,
            pageOffset = safeOffset,
            hasMore = hasMore,
            sourceDeviceId = localDeviceIdProvider()
        )
        val sent = onSendPacket(packet)
        val merged = if (safeOffset > 0) {
            dedupeAndSortContacts(stateFlow.value.contacts + page)
        } else {
            dedupeAndSortContacts(allContacts)
        }
        stateFlow.value = stateFlow.value.copy(
            contacts = merged,
            hasMoreContacts = hasMore,
            lastContactsSyncMs = now,
            lastStatusNote = if (sent) {
                if (hasMore) "Syncing ${page.size}/${allContacts.size} contacts..."
                else "Synced ${allContacts.size} contacts to peer(s)"
            } else {
                "Loaded ${merged.size} local contacts"
            }
        )
        cacheStore.persistPeerSnapshot(stateFlow.value)

        if (autoStreamRemainingPages && sent && hasMore) {
            contactsAutoStreamJob?.cancel()
            val streamChunkSize = if (isBtOnly) 80 else 150
            val pacingMs = if (isBtOnly) 85L else 20L
            contactsAutoStreamJob = scope.launch {
                var nextOffset = safeOffset + page.size
                while (nextOffset < allContacts.size) {
                    delay(pacingMs)
                    val nextSlice = allContacts.drop(nextOffset).take(streamChunkSize)
                    if (nextSlice.isEmpty()) break
                    val moreRemaining = (nextOffset + nextSlice.size) < allContacts.size
                    val sentPage = onSendPacket(
                        ControlPacket.ContactsSyncPacket(
                            contacts = nextSlice,
                            syncedAtMs = System.currentTimeMillis(),
                            pageOffset = nextOffset,
                            hasMore = moreRemaining,
                            sourceDeviceId = localDeviceIdProvider()
                        )
                    )
                    if (!sentPage) break
                    nextOffset += nextSlice.size
                    stateFlow.value = stateFlow.value.copy(
                        hasMoreContacts = moreRemaining,
                        lastStatusNote = if (moreRemaining) {
                            "Syncing $nextOffset/${allContacts.size} contacts..."
                        } else {
                            "Synced all ${allContacts.size} contacts"
                        }
                    )
                }
            }
        }
        return merged
    }

    fun onRemoteContactsReceived(packet: ControlPacket.ContactsSyncPacket, fallbackPeerId: String = "") {
        val sourceId = packet.sourceDeviceId.ifBlank { fallbackPeerId }.trim()
        val baseContacts = if (
            sourceId.isNotEmpty() &&
            stateFlow.value.activePeerId.isNotEmpty() &&
            sourceId != stateFlow.value.activePeerId
        ) {
            cacheStore.perPeerSnapshots[sourceId]?.contacts.orEmpty()
        } else {
            stateFlow.value.contacts
        }
        val merged = when {
            packet.pageOffset > 0 -> dedupeAndSortContacts(baseContacts + packet.contacts)
            packet.contacts.isNotEmpty() -> dedupeAndSortContacts(packet.contacts + baseContacts)
            else -> baseContacts
        }
        val now = if (packet.syncedAtMs > 0L) packet.syncedAtMs else System.currentTimeMillis()
        val canonicalPeerId = sourceId.ifBlank { stateFlow.value.activePeerId }.trim()
        if (canonicalPeerId.isNotEmpty()) {
            val prev = cacheStore.perPeerSnapshots[canonicalPeerId] ?: PeerPersonalDataSnapshot()
            cacheStore.perPeerSnapshots[canonicalPeerId] = prev.copy(contacts = merged, lastContactsSyncMs = now)
        }
        stateFlow.value = stateFlow.value.copy(
            activePeerId = canonicalPeerId,
            contacts = merged,
            hasMoreContacts = packet.hasMore,
            lastContactsSyncMs = now,
            lastStatusNote = if (packet.hasMore) {
                "Synced ${merged.size} contacts (loading more...)"
            } else {
                "Synced ${merged.size} contacts"
            }
        )
        cacheStore.persistPeerSnapshot(stateFlow.value)
    }

    @SuppressLint("MissingPermission")
    fun queryCallHistory(limit: Int = Int.MAX_VALUE, offset: Int = 0): List<CallLogRecord> {
        if (!hasPermission(Manifest.permission.READ_CALL_LOG)) return emptyList()
        return omniContactsAndCallsEngine.loadPagedCallLogs(
            limit = limit.coerceIn(1, 300),
            offset = offset.coerceAtLeast(0)
        )
    }

    fun sendOrExecuteCallLogDelete(callIds: List<Long>, isHubRole: Boolean): Boolean {
        val cleanIds = callIds.filter { it > 0L }.distinct()
        if (cleanIds.isEmpty()) return false
        return if (isHubRole && hasPermission(Manifest.permission.WRITE_CALL_LOG)) {
            handleRemoteCallLogDeleteCommand(ControlPacket.RemoteCallLogDeleteCommand(callIds = cleanIds))
        } else {
            val sent = onSendPacket(ControlPacket.RemoteCallLogDeleteCommand(callIds = cleanIds))
            if (sent) {
                stateFlow.value = stateFlow.value.copy(
                    callHistory = stateFlow.value.callHistory.filterNot { it.id in cleanIds },
                    lastStatusNote = "Deleted ${cleanIds.size} call log entry(s)"
                )
            }
            sent
        }
    }

    fun handleRemoteCallLogDeleteCommand(command: ControlPacket.RemoteCallLogDeleteCommand): Boolean {
        val deletedCount = omniContactsAndCallsEngine.deleteCallLogEntries(command.callIds)
        if (deletedCount > 0) {
            scope.launch {
                syncCallHistoryToPeers()
            }
            stateFlow.value = stateFlow.value.copy(
                lastStatusNote = "Deleted $deletedCount call log entry(s)"
            )
        }
        return deletedCount > 0
    }

    fun syncCallHistoryToPeers(
        sinceTimestampMs: Long = 0L,
        pageOffset: Int = 0,
        pageSize: Int = adaptivePageSizeProvider()
    ): List<CallLogRecord> {
        val allHistory = queryCallHistory(Int.MAX_VALUE)
            .filter { sinceTimestampMs <= 0L || it.timestampMs > sinceTimestampMs }
        val safeOffset = pageOffset.coerceAtLeast(0)
        val page = allHistory.drop(safeOffset).take(pageSize.coerceAtLeast(1))
        val hasMore = (safeOffset + page.size) < allHistory.size
        val now = System.currentTimeMillis()
        val packet = ControlPacket.CallHistorySyncPacket(
            entries = page,
            syncedAtMs = now,
            pageOffset = safeOffset,
            hasMore = hasMore,
            sourceDeviceId = localDeviceIdProvider()
        )
        val sent = onSendPacket(packet)
        val merged = if (safeOffset > 0) {
            (stateFlow.value.callHistory + page).distinctBy { "${it.id}_${it.timestampMs}" }
        } else if (sinceTimestampMs > 0L) {
            (page + stateFlow.value.callHistory).distinctBy { "${it.id}_${it.timestampMs}" }
                .sortedByDescending { it.timestampMs }
        } else {
            page
        }
        stateFlow.value = stateFlow.value.copy(
            callHistory = merged,
            hasMoreCallHistory = hasMore,
            lastCallHistorySyncMs = now,
            lastStatusNote = if (sent) {
                "Synced ${page.size} call log entries to peer(s)"
            } else {
                "Loaded ${merged.size} local call log entries"
            }
        )
        cacheStore.persistPeerSnapshot(stateFlow.value)
        return merged
    }

    fun onRemoteCallHistoryReceived(packet: ControlPacket.CallHistorySyncPacket, fallbackPeerId: String = "") {
        val sourceId = packet.sourceDeviceId.ifBlank { fallbackPeerId }.trim()
        val baseHistory = if (
            sourceId.isNotEmpty() &&
            stateFlow.value.activePeerId.isNotEmpty() &&
            sourceId != stateFlow.value.activePeerId
        ) {
            cacheStore.perPeerSnapshots[sourceId]?.callHistory.orEmpty()
        } else {
            stateFlow.value.callHistory
        }
        val cleanedEntries = packet.entries
            .filter { it.id > 0L && it.timestampMs > 0L }
            .distinctBy { "${it.id}_${it.timestampMs}" }
            .sortedByDescending { it.timestampMs }
        val merged = when {
            packet.pageOffset > 0 ->
                (baseHistory + cleanedEntries)
                    .distinctBy { "${it.id}_${it.timestampMs}" }
                    .sortedByDescending { it.timestampMs }
            else -> cleanedEntries
        }
        val now = if (packet.syncedAtMs > 0L) packet.syncedAtMs else System.currentTimeMillis()
        val canonicalPeerId = sourceId.ifBlank { stateFlow.value.activePeerId }.trim()
        if (canonicalPeerId.isNotEmpty()) {
            val prev = cacheStore.perPeerSnapshots[canonicalPeerId] ?: PeerPersonalDataSnapshot()
            cacheStore.perPeerSnapshots[canonicalPeerId] = prev.copy(callHistory = merged, lastCallHistorySyncMs = now)
        }
        stateFlow.value = stateFlow.value.copy(
            activePeerId = canonicalPeerId,
            callHistory = merged,
            hasMoreCallHistory = packet.hasMore,
            lastCallHistorySyncMs = now,
            lastStatusNote = "Received ${packet.entries.size} call log entries from SIM Host"
        )
        cacheStore.persistPeerSnapshot(stateFlow.value)
    }

    private fun dedupeAndSortContacts(items: List<SyncedContactEntry>): List<SyncedContactEntry> {
        return items
            .distinctBy { entry ->
                val cleanId = entry.contactId.trim()
                val normPhone = PersonalDataSyncManager.normalizePhone(entry.phoneNumber)
                if (cleanId.isNotEmpty() && normPhone.isNotEmpty()) "${cleanId}_$normPhone"
                else if (cleanId.isNotEmpty()) cleanId
                else "${entry.displayName.lowercase()}_$normPhone"
            }
            .sortedWith(
                compareByDescending<SyncedContactEntry> { it.isStarred }
                    .thenBy { it.displayName.lowercase() }
            )
    }

    private fun loadCompactThumbnailBase64(photoUriString: String): String? {
        return runCatching {
            val uri = Uri.parse(photoUriString)
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val bmp = BitmapFactory.decodeStream(stream) ?: return null
                val scaled = Bitmap.createScaledBitmap(bmp, 48, 48, true)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }
        }.getOrNull()
    }

    private fun hasPermission(permission: String): Boolean {
        return runCatching {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }
}
