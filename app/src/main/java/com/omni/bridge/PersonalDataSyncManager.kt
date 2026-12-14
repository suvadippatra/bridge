package com.omni.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.omni.bridge.telephony.OmniContactsAndCallsEngine
import com.omni.bridge.telephony.OmniSmsMmsEngine
import com.omni.bridge.telephony.SmsProviderObserver
import com.omni.bridge.ui.theme.NotificationThemeResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import kotlin.math.abs

@Serializable
data class SentSmsCacheEntry(
    val requestId: String,
    val threadId: Long? = null,
    val recipient: String,
    val normalizedRecipient: String,
    val body: String,
    val timestampMs: Long,
    val simSlotIndex: Int = -1,
    val deliveryState: String = "SENT",
    val sentTimestampMs: Long = timestampMs,
    val deliveredTimestampMs: Long = 0L
)

@Serializable
data class PeerPersonalDataSnapshot(
    val contacts: List<SyncedContactEntry> = emptyList(),
    val callHistory: List<CallLogRecord> = emptyList(),
    val smsThreads: List<SmsThreadSummary> = emptyList(),
    val hasMoreContacts: Boolean = false,
    val hasMoreCallHistory: Boolean = false,
    val hasMoreSmsThreads: Boolean = false,
    val activeThreadId: Long? = null,
    val lastContactsSyncMs: Long = 0L,
    val lastCallHistorySyncMs: Long = 0L,
    val lastSmsSyncMs: Long = 0L
)

data class PersonalDataUiState(
    val isSmsSyncEnabled: Boolean = false,
    val activePeerId: String = "",
    val selectedSimSlotIndex: Int = -1,
    val contacts: List<SyncedContactEntry> = emptyList(),
    val compactContactsJson: String = "",
    val callHistory: List<CallLogRecord> = emptyList(),
    val smsThreads: List<SmsThreadSummary> = emptyList(),
    val hasMoreContacts: Boolean = false,
    val hasMoreCallHistory: Boolean = false,
    val hasMoreSmsThreads: Boolean = false,
    val activeThreadId: Long? = null,
    val activeThreadMessages: List<SmsMessageEntry> = emptyList(),
    val threadMessagesByThreadId: Map<Long, List<SmsMessageEntry>> = emptyMap(),
    val latestOtp: OtpMessagePayload? = null,
    val recentOtps: List<OtpMessagePayload> = emptyList(),
    val lastContactsSyncMs: Long = 0L,
    val lastCallHistorySyncMs: Long = 0L,
    val lastSmsSyncMs: Long = 0L,
    val lastStatusNote: String = "Personal data sync idle"
)

/**
 * Manages two-way Personal Data Synchronization between the SIM Host (bagged Tablet/Phone)
 * and Secondary Companion devices over Wi-Fi TCP or Bluetooth RFCOMM:
 *
 * 1. Contacts Sync (`ContactsContract.CommonDataKinds.Phone.CONTENT_URI`) with compact JSON + thumbnail.
 * 2. Call History Sync (`CallLog.Calls.CONTENT_URI`, latest 100 entries) on request or whenever a call ends.
 * 3. Two-Way SMS, Dual-SIM Selection & Live OTP Extractor:
 *    - Strictly partitions contacts, call logs, and SMS by `sourceDeviceId` so multiple connected
 *      phones never overwrite each other's data.
 *    - Supports Dual-SIM outgoing SMS via `SubscriptionManager` + `SmsManager.getSmsManagerForSubscriptionId`.
 *    - Auto-copies incoming 4-8 digit OTPs to clipboard when `autoCopyOtpEnabled` is true.
 */
class PersonalDataSyncManager(
    private val context: Context,
    private val localDeviceIdProvider: () -> String = { "" },
    private val autoCopyOtpProvider: () -> Boolean = { false },
    private val isBluetoothOnlyProvider: () -> Boolean = { false },
    private val onIncomingSmsForVoiceAnnouncement: (senderDisplayName: String, body: String, timestampMs: Long) -> Unit = { _, _, _ -> },
    private val onSendPacket: (ControlPacket) -> Boolean
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val cachePrefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_PERSONAL_DATA_CACHE, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(PersonalDataUiState())
    val state: StateFlow<PersonalDataUiState> = _state.asStateFlow()

    private val sentViaBridgeCache = mutableListOf<SentSmsCacheEntry>()
    private val perPeerSnapshots = mutableMapOf<String, PeerPersonalDataSnapshot>()

    val omniSmsMmsEngine = OmniSmsMmsEngine(context.applicationContext)
    val omniContactsAndCallsEngine = OmniContactsAndCallsEngine(context.applicationContext)

    private val smsProviderObserver = SmsProviderObserver(
        context = context.applicationContext,
        debounceMillis = 500L
    ) { changedUris ->
        if (changedUris.isEmpty()) return@SmsProviderObserver
        val uriStrings = changedUris.map { it.toString().lowercase() }
        val hasSmsOrMms = uriStrings.any { it.contains("sms") || it.contains("mms") }
        val hasCallLog = uriStrings.any { it.contains("call_log") }
        val hasContacts = uriStrings.any { it.contains("contacts") }

        if (smsSyncEnabled && hasSmsOrMms) {
            syncSmsThreadsToPeers()
        }
        if (hasCallLog) {
            syncCallHistoryToPeers()
        }
        if (hasContacts) {
            syncContactsToPeers()
        }
    }

    private var smsReceiverRegistered = false

    @Volatile
    private var smsSyncEnabled: Boolean = false

    @Volatile
    private var lastNotifiedRemoteSmsKey: String = ""

    init {
        loadSentSmsCacheFromDisk()
        loadPerPeerSnapshotsFromDisk()
    }

    private val smsReceivedReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (!smsSyncEnabled) return
            if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            if (messages.isNullOrEmpty()) return

            val sender = messages.firstOrNull()?.displayOriginatingAddress
                ?: messages.firstOrNull()?.originatingAddress
                ?: "Unknown"
            val combinedBody = messages.joinToString(separator = "") { it.displayMessageBody.orEmpty() }
            val timestamp = messages.firstOrNull()?.timestampMillis ?: System.currentTimeMillis()

            if (combinedBody.isNotBlank()) {
                onIncomingSmsCaptured(
                    sender = sender,
                    body = combinedBody,
                    timestampMs = timestamp
                )
            }
        }
    }

    fun start() {
        ensureOtpNotificationChannel()
        registerSmsReceiver()
        smsProviderObserver.register()
    }

    fun stop() {
        unregisterSmsReceiver()
        smsProviderObserver.unregister()
    }

    fun destroy() {
        stop()
        smsProviderObserver.shutdown()
        scope.cancel()
    }

    private fun adaptivePageSize(): Int =
        if (isBluetoothOnlyProvider()) BT_COMPACT_PAGE_SIZE else DEFAULT_PAGE_SIZE

    fun setSmsSyncEnabled(enabled: Boolean) {
        smsSyncEnabled = enabled
        if (enabled) {
            registerSmsReceiver()
            smsProviderObserver.register()
        } else {
            unregisterSmsReceiver()
            smsProviderObserver.unregister()
        }
        _state.value = _state.value.copy(
            isSmsSyncEnabled = enabled,
            lastStatusNote = if (enabled) "SMS & OTP Sync active" else "SMS & OTP Sync paused"
        )
    }

    fun setSelectedSimSlotIndex(slotIndex: Int) {
        _state.value = _state.value.copy(selectedSimSlotIndex = slotIndex.coerceIn(-1, 1))
    }

    // =========================================================================
    // Role-Aware Sync Direction Helpers (Host vs. Companion)
    // =========================================================================

    fun requestDataSyncFromHost(
        requestContacts: Boolean = false,
        requestCallLogs: Boolean = false,
        requestSms: Boolean = false,
        threadId: Long? = null,
        address: String? = null
    ): Boolean {
        val resolvedScope = when {
            threadId != null -> DataSyncScope.GET_THREAD_MESSAGES
            requestContacts && requestCallLogs && requestSms -> DataSyncScope.ALL
            requestContacts && !requestCallLogs && !requestSms -> DataSyncScope.CONTACTS
            requestCallLogs && !requestContacts && !requestSms -> DataSyncScope.CALL_HISTORY
            requestSms && !requestContacts && !requestCallLogs -> DataSyncScope.SMS_THREADS
            else -> DataSyncScope.ALL
        }
        val packet = DataSyncRequestPacket(
            scope = resolvedScope,
            requestContacts = requestContacts,
            requestCallLogs = requestCallLogs,
            requestSms = requestSms || threadId != null,
            threadId = threadId,
            address = address,
            requestedAtMs = System.currentTimeMillis()
        )
        val sent = onSendPacket(packet)
        val label = when {
            threadId != null -> "thread #$threadId messages"
            requestContacts && !requestCallLogs && !requestSms -> "Contacts"
            requestCallLogs && !requestContacts && !requestSms -> "Call Logs"
            requestSms && !requestContacts && !requestCallLogs -> "SMS conversations"
            else -> "all personal data"
        }
        _state.value = _state.value.copy(
            lastStatusNote = if (sent) {
                "Requested $label from SIM Host"
            } else {
                "SIM Host unreachable for $label request"
            }
        )
        return sent
    }

    fun setActivePeerId(peerId: String) {
        val cleanId = peerId.trim()
        if (cleanId == _state.value.activePeerId) return
        persistCurrentPeerSnapshot()
        val restored = perPeerSnapshots[cleanId]
        if (restored != null) {
            val map = restored.smsThreads.associate { it.threadId to it.recentMessages }
            val activeTid = restored.activeThreadId ?: restored.smsThreads.firstOrNull()?.threadId
            _state.value = _state.value.copy(
                activePeerId = cleanId,
                contacts = restored.contacts,
                callHistory = restored.callHistory,
                smsThreads = restored.smsThreads,
                threadMessagesByThreadId = map,
                activeThreadId = activeTid,
                activeThreadMessages = activeTid?.let { map[it] } ?: restored.smsThreads.firstOrNull()?.recentMessages ?: emptyList(),
                lastContactsSyncMs = restored.lastContactsSyncMs,
                lastCallHistorySyncMs = restored.lastCallHistorySyncMs,
                lastSmsSyncMs = restored.lastSmsSyncMs,
                hasMoreContacts = restored.hasMoreContacts,
                hasMoreCallHistory = restored.hasMoreCallHistory,
                hasMoreSmsThreads = restored.hasMoreSmsThreads,
                lastStatusNote = "Restored cached data for peer $cleanId"
            )
        } else {
            _state.value = _state.value.copy(
                activePeerId = cleanId,
                contacts = emptyList(),
                callHistory = emptyList(),
                smsThreads = emptyList(),
                threadMessagesByThreadId = emptyMap(),
                activeThreadId = null,
                activeThreadMessages = emptyList(),
                lastContactsSyncMs = 0L,
                lastCallHistorySyncMs = 0L,
                lastSmsSyncMs = 0L,
                hasMoreContacts = false,
                hasMoreCallHistory = false,
                hasMoreSmsThreads = false,
                lastStatusNote = if (cleanId.isNotEmpty()) "Waiting for sync from peer $cleanId" else "Ready"
            )
        }
    }

    fun clearAllPeerCaches() {
        perPeerSnapshots.clear()
        sentViaBridgeCache.clear()
        runCatching {
            context.getSharedPreferences(PREFS_PERSONAL_DATA_CACHE, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
        }
        _state.value = _state.value.copy(
            activePeerId = "",
            contacts = emptyList(),
            callHistory = emptyList(),
            smsThreads = emptyList(),
            threadMessagesByThreadId = emptyMap(),
            activeThreadId = null,
            activeThreadMessages = emptyList(),
            lastContactsSyncMs = 0L,
            lastCallHistorySyncMs = 0L,
            lastSmsSyncMs = 0L,
            hasMoreContacts = false,
            hasMoreCallHistory = false,
            hasMoreSmsThreads = false,
            lastStatusNote = "Cleared cached personal data"
        )
    }

    fun requestDeltaSync(
        scope: DataSyncScope,
        sinceTimestampMs: Long = resolveSinceTimestamp(scope),
        pageOffset: Int = 0,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        threadId: Long? = null
    ): Boolean {
        val pkt = ControlPacket.DeltaSyncRequestPacket(
            scope = scope,
            sinceTimestampMs = sinceTimestampMs,
            pageOffset = pageOffset.coerceAtLeast(0),
            pageSize = pageSize.coerceIn(1, 100),
            threadId = threadId
        )
        val sent = onSendPacket(pkt)
        _state.value = _state.value.copy(
            lastStatusNote = if (sent) {
                "Requested ${scope.name} delta sync (offset $pageOffset)"
            } else {
                "SIM Host unreachable for ${scope.name} delta sync"
            }
        )
        return sent
    }

    fun loadNextPage(scope: DataSyncScope, isHubRole: Boolean): Boolean {
        val currentState = _state.value
        val offset = when (scope) {
            DataSyncScope.CONTACTS -> currentState.contacts.size
            DataSyncScope.CALL_HISTORY -> currentState.callHistory.size
            DataSyncScope.SMS_THREADS -> currentState.smsThreads.size
            else -> 0
        }
        val pageSize = adaptivePageSize()
        val requestedRemote = requestDeltaSync(
            scope = scope,
            sinceTimestampMs = 0L,
            pageOffset = offset,
            pageSize = pageSize
        )
        if (isHubRole) {
            handleDeltaSyncRequest(
                ControlPacket.DeltaSyncRequestPacket(
                    scope = scope,
                    sinceTimestampMs = 0L,
                    pageOffset = offset,
                    pageSize = pageSize
                )
            )
        }
        return requestedRemote || isHubRole
    }

    fun syncOrRequestContacts(isHubRole: Boolean): Boolean {
        val pageSize = adaptivePageSize()
        val requestedRemote = requestDataSyncFromHost(requestContacts = true)
        val pushedLocal = if (isHubRole) {
            syncContactsToPeers(pageOffset = 0, pageSize = pageSize).isNotEmpty()
        } else {
            false
        }
        return requestedRemote || pushedLocal
    }

    fun syncOrRequestCallHistory(isHubRole: Boolean): Boolean {
        val pageSize = adaptivePageSize()
        val requestedRemote = requestDataSyncFromHost(requestCallLogs = true)
        val pushedLocal = if (isHubRole) {
            syncCallHistoryToPeers(pageOffset = 0, pageSize = pageSize).isNotEmpty()
        } else {
            false
        }
        return requestedRemote || pushedLocal
    }

    fun syncOrRequestSmsThreads(isHubRole: Boolean): Boolean {
        val pageSize = adaptivePageSize()
        val requestedRemote = requestDataSyncFromHost(requestSms = true)
        val pushedLocal = if (isHubRole) {
            syncSmsThreadsToPeers(pageOffset = 0, pageSize = pageSize).isNotEmpty()
        } else {
            false
        }
        return requestedRemote || pushedLocal
    }

    fun loadOrRequestThreadMessages(
        threadId: Long,
        address: String? = null,
        isHubRole: Boolean = true,
        requestRemoteIfNeeded: Boolean = true
    ): List<SmsMessageEntry> {
        val cached = _state.value.threadMessagesByThreadId[threadId]
            ?: _state.value.smsThreads.firstOrNull { it.threadId == threadId }?.recentMessages
            ?: emptyList()

        val isBtOnly = isBluetoothOnlyProvider()
        val messageLimit = if (isBtOnly) 35 else MAX_MESSAGES_PER_THREAD_DRILLDOWN
        var effectiveThreadId = threadId
        var localMessages = if (isHubRole && hasPermission(Manifest.permission.READ_SMS)) {
            querySmsThreadMessages(threadId = threadId, limit = messageLimit)
        } else {
            emptyList()
        }

        // Fallback: if remote peer's threadId didn't match local Telephony DB, resolve by normalized phone address
        if (localMessages.isEmpty() && isHubRole && !address.isNullOrBlank() && hasPermission(Manifest.permission.READ_SMS)) {
            val normAddr = normalizePhone(address).takeLast(10)
            if (normAddr.isNotEmpty()) {
                val matchedThread = querySmsConversations(maxThreads = 100, maxMessagesPerThread = 5)
                    .firstOrNull { normalizePhone(it.address).takeLast(10) == normAddr }
                if (matchedThread != null) {
                    effectiveThreadId = matchedThread.threadId
                    localMessages = querySmsThreadMessages(threadId = matchedThread.threadId, limit = messageLimit)
                }
            }
        }

        val resolvedMessages = if (localMessages.isNotEmpty()) localMessages else cached
        val updatedMap = if (resolvedMessages.isNotEmpty()) {
            _state.value.threadMessagesByThreadId + (threadId to resolvedMessages)
        } else {
            _state.value.threadMessagesByThreadId
        }
        _state.value = _state.value.copy(
            activeThreadId = threadId,
            activeThreadMessages = resolvedMessages,
            threadMessagesByThreadId = updatedMap
        )

        // Only ask remote SIM Host when triggered locally by user UI (NEVER when replying to an inbound DataSyncRequest!)
        if (requestRemoteIfNeeded) {
            requestDataSyncFromHost(
                requestContacts = false,
                requestCallLogs = false,
                requestSms = true,
                threadId = threadId,
                address = address
            )
        }

        if (localMessages.isNotEmpty()) {
            // Send ONLY the requested thread's messages (never dump the entire phone's SMS DB inside a single-thread reply!)
            val singleThreadSummary = _state.value.smsThreads.firstOrNull { it.threadId == effectiveThreadId || it.threadId == threadId }
                ?.copy(recentMessages = localMessages.takeLast(5))
            onSendPacket(
                ControlPacket.SmsSyncPacket(
                    threads = listOfNotNull(singleThreadSummary),
                    incomingOtp = null,
                    threadId = threadId,
                    threadMessages = localMessages,
                    sourceDeviceId = localDeviceIdProvider()
                )
            )
        }
        return resolvedMessages
    }

    // =========================================================================
    // 1. Contacts Sync
    // =========================================================================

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

                    val normalizedNumber = normalizePhone(rawNumber)
                    if (displayName.isBlank() || normalizedNumber.isBlank()) continue

                    val key = "${contactId}_$normalizedNumber"
                    if (!deduped.containsKey(key)) {
                        val thumbBase64 = if (includeThumbnails && deduped.size < MAX_THUMBNAIL_CONTACTS && !photoUri.isNullOrBlank()) {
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

    /**
     * Executes a Contact Create/Update/Delete locally (when SIM Host) or dispatches
     * [ControlPacket.RemoteContactMutationCommand] to the remote SIM Host.
     */
    fun sendOrExecuteContactMutation(
        command: ControlPacket.RemoteContactMutationCommand,
        isHubRole: Boolean
    ): Boolean {
        return if (isHubRole && hasPermission(Manifest.permission.WRITE_CONTACTS)) {
            handleRemoteContactMutationCommand(command)
        } else {
            val sent = onSendPacket(command)
            if (sent) {
                // Optimistically update local contacts state for snappy UI
                val current = _state.value.contacts.toMutableList()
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
                _state.value = _state.value.copy(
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
                syncContactsToPeers(pageOffset = 0, pageSize = adaptivePageSize())
            }
            _state.value = _state.value.copy(
                lastStatusNote = "Applied contact ${command.operation.name.lowercase()}: ${command.displayName}"
            )
        } else {
            _state.value = _state.value.copy(
                lastStatusNote = "Contact ${command.operation.name.lowercase()} failed (check WRITE_CONTACTS)"
            )
        }
        return ok
    }

    @Volatile
    private var contactsAutoStreamJob: Job? = null

    private fun dedupeAndSortContacts(items: List<SyncedContactEntry>): List<SyncedContactEntry> {
        return items
            .distinctBy { entry ->
                val cleanId = entry.contactId.trim()
                val normPhone = normalizePhone(entry.phoneNumber)
                if (cleanId.isNotEmpty() && normPhone.isNotEmpty()) "${cleanId}_$normPhone"
                else if (cleanId.isNotEmpty()) cleanId
                else "${entry.displayName.lowercase()}_$normPhone"
            }
            .sortedWith(
                compareByDescending<SyncedContactEntry> { it.isStarred }
                    .thenBy { it.displayName.lowercase() }
            )
    }

    fun syncContactsToPeers(
        pageOffset: Int = 0,
        pageSize: Int = adaptivePageSize(),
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
            dedupeAndSortContacts(_state.value.contacts + page)
        } else {
            dedupeAndSortContacts(allContacts)
        }
        _state.value = _state.value.copy(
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
        persistCurrentPeerSnapshot()

        // Automatically stream remaining contact pages in compact paced batches so ALL contacts
        // sync reliably without overflowing RFCOMM frames or stopping at page 0.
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
                    _state.value = _state.value.copy(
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
        val baseContacts = if (sourceId.isNotEmpty() && _state.value.activePeerId.isNotEmpty() && sourceId != _state.value.activePeerId) {
            perPeerSnapshots[sourceId]?.contacts.orEmpty()
        } else {
            _state.value.contacts
        }
        val merged = when {
            packet.pageOffset > 0 -> dedupeAndSortContacts(baseContacts + packet.contacts)
            packet.contacts.isNotEmpty() -> dedupeAndSortContacts(packet.contacts + baseContacts)
            else -> baseContacts
        }
        val now = if (packet.syncedAtMs > 0L) packet.syncedAtMs else System.currentTimeMillis()
        val canonicalPeerId = sourceId.ifBlank { _state.value.activePeerId }.trim()
        if (canonicalPeerId.isNotEmpty()) {
            val prev = perPeerSnapshots[canonicalPeerId] ?: PeerPersonalDataSnapshot()
            perPeerSnapshots[canonicalPeerId] = prev.copy(contacts = merged, lastContactsSyncMs = now)
        }
        _state.value = _state.value.copy(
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
        persistCurrentPeerSnapshot()
    }

    // =========================================================================
    // 2. Call History Sync (Latest 100 entries)
    // =========================================================================

    @SuppressLint("MissingPermission")
    fun queryCallHistory(limit: Int = Int.MAX_VALUE, offset: Int = 0): List<CallLogRecord> {
        if (!hasPermission(Manifest.permission.READ_CALL_LOG)) return emptyList()
        val paged = omniContactsAndCallsEngine.loadPagedCallLogs(
            limit = limit.coerceIn(1, 300),
            offset = offset.coerceAtLeast(0)
        )
        return paged
    }

    fun sendOrExecuteCallLogDelete(callIds: List<Long>, isHubRole: Boolean): Boolean {
        val cleanIds = callIds.filter { it > 0L }.distinct()
        if (cleanIds.isEmpty()) return false
        return if (isHubRole && hasPermission(Manifest.permission.WRITE_CALL_LOG)) {
            handleRemoteCallLogDeleteCommand(ControlPacket.RemoteCallLogDeleteCommand(callIds = cleanIds))
        } else {
            val sent = onSendPacket(ControlPacket.RemoteCallLogDeleteCommand(callIds = cleanIds))
            if (sent) {
                _state.value = _state.value.copy(
                    callHistory = _state.value.callHistory.filterNot { it.id in cleanIds },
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
            _state.value = _state.value.copy(
                lastStatusNote = "Deleted $deletedCount call log entry(s)"
            )
        }
        return deletedCount > 0
    }

    fun syncCallHistoryToPeers(
        sinceTimestampMs: Long = 0L,
        pageOffset: Int = 0,
        pageSize: Int = adaptivePageSize()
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
            (_state.value.callHistory + page).distinctBy { "${it.id}_${it.timestampMs}" }
        } else if (sinceTimestampMs > 0L) {
            (page + _state.value.callHistory).distinctBy { "${it.id}_${it.timestampMs}" }.sortedByDescending { it.timestampMs }
        } else {
            page
        }
        _state.value = _state.value.copy(
            callHistory = merged,
            hasMoreCallHistory = hasMore,
            lastCallHistorySyncMs = now,
            lastStatusNote = if (sent) {
                "Synced ${page.size} call log entries to peer(s)"
            } else {
                "Loaded ${merged.size} local call log entries"
            }
        )
        persistCurrentPeerSnapshot()
        return merged
    }

    fun onCallEnded() {
        scope.launch {
            delay(700L)
            syncCallHistoryToPeers()
        }
    }

    fun onRemoteCallHistoryReceived(packet: ControlPacket.CallHistorySyncPacket, fallbackPeerId: String = "") {
        val sourceId = packet.sourceDeviceId.ifBlank { fallbackPeerId }.trim()
        val baseHistory = if (sourceId.isNotEmpty() && _state.value.activePeerId.isNotEmpty() && sourceId != _state.value.activePeerId) {
            perPeerSnapshots[sourceId]?.callHistory.orEmpty()
        } else {
            _state.value.callHistory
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
        val canonicalPeerId = sourceId.ifBlank { _state.value.activePeerId }.trim()
        if (canonicalPeerId.isNotEmpty()) {
            val prev = perPeerSnapshots[canonicalPeerId] ?: PeerPersonalDataSnapshot()
            perPeerSnapshots[canonicalPeerId] = prev.copy(callHistory = merged, lastCallHistorySyncMs = now)
        }
        _state.value = _state.value.copy(
            activePeerId = canonicalPeerId,
            callHistory = merged,
            hasMoreCallHistory = packet.hasMore,
            lastCallHistorySyncMs = now,
            lastStatusNote = "Received ${packet.entries.size} call log entries from SIM Host"
        )
        persistCurrentPeerSnapshot()
    }

    // =========================================================================
    // 3. Two-Way SMS, Drill-Down Thread History & Live OTP Extractor
    // =========================================================================

    fun querySmsThreadMessages(
        threadId: Long,
        limit: Int = MAX_MESSAGES_PER_THREAD_DRILLDOWN
    ): List<SmsMessageEntry> {
        if (!hasPermission(Manifest.permission.READ_SMS)) return emptyList()
        val unified = omniSmsMmsEngine.loadThreadMessages(
            threadId = threadId,
            limit = limit
        )
        return mergeSentSmsCacheIntoThreadMessages(
            threadId = threadId,
            providerMessages = unified
        )
    }

    fun querySmsConversations(
        maxThreads: Int = Int.MAX_VALUE,
        maxMessagesPerThread: Int = MAX_MESSAGES_PER_THREAD
    ): List<SmsThreadSummary> {
        if (!hasPermission(Manifest.permission.READ_SMS)) {
            return mergeSentSmsCacheIntoThreads(emptyList())
        }
        val (threads, _) = omniSmsMmsEngine.loadThreadsAndMessages(
            maxMessages = MAX_SMS_ROWS_SCAN,
            maxMessagesPerThread = maxMessagesPerThread,
            resolveContactName = { addr -> lookupContactNameByNumber(addr) }
        )
        return mergeSentSmsCacheIntoThreads(threads.take(maxThreads))
    }

    fun syncSmsThreadsToPeers(
        incomingOtp: OtpMessagePayload? = null,
        sinceTimestampMs: Long = 0L,
        pageOffset: Int = 0,
        pageSize: Int = adaptivePageSize()
    ): List<SmsThreadSummary> {
        val isBtOnly = isBluetoothOnlyProvider()
        val effectivePageSize = if (isBtOnly) pageSize.coerceIn(1, 20) else pageSize.coerceAtLeast(1)
        val inlineMessagesCap = if (isBtOnly) 4 else MAX_MESSAGES_PER_THREAD
        val allThreads = querySmsConversations(maxMessagesPerThread = inlineMessagesCap)
            .filter { sinceTimestampMs <= 0L || it.lastTimestampMs > sinceTimestampMs }
        val safeOffset = pageOffset.coerceAtLeast(0)
        val page = allThreads.drop(safeOffset).take(effectivePageSize).map { thread ->
            if (isBtOnly) {
                thread.copy(
                    snippet = thread.snippet.take(240),
                    recentMessages = thread.recentMessages.takeLast(inlineMessagesCap).map { m ->
                        m.copy(body = m.body.take(600))
                    }
                )
            } else {
                thread
            }
        }
        val hasMore = (safeOffset + page.size) < allThreads.size
        val now = System.currentTimeMillis()
        val activeTid = _state.value.activeThreadId ?: page.firstOrNull()?.threadId
        val activeLimit = if (isBtOnly) 25 else MAX_MESSAGES_PER_THREAD_DRILLDOWN
        val activeMessages = if (activeTid != null) {
            querySmsThreadMessages(activeTid, activeLimit).ifEmpty {
                page.firstOrNull { it.threadId == activeTid }?.recentMessages ?: emptyList()
            }
        } else {
            emptyList()
        }
        val packet = ControlPacket.SmsSyncPacket(
            threads = page,
            incomingOtp = incomingOtp,
            threadId = activeTid,
            threadMessages = activeMessages,
            pageOffset = safeOffset,
            hasMore = hasMore,
            sourceDeviceId = localDeviceIdProvider()
        )
        val sent = onSendPacket(packet)
        val mergedThreads = when {
            safeOffset > 0 -> (_state.value.smsThreads + page).distinctBy { it.threadId }
            sinceTimestampMs > 0L -> (page + _state.value.smsThreads)
                .distinctBy { it.threadId }
                .sortedByDescending { it.lastTimestampMs }
            else -> page
        }
        val updatedThreadMap = if (activeTid != null && activeMessages.isNotEmpty()) {
            _state.value.threadMessagesByThreadId + (activeTid to activeMessages)
        } else {
            _state.value.threadMessagesByThreadId
        }
        _state.value = _state.value.copy(
            smsThreads = mergedThreads,
            hasMoreSmsThreads = hasMore,
            activeThreadId = activeTid,
            activeThreadMessages = activeMessages,
            threadMessagesByThreadId = updatedThreadMap,
            latestOtp = incomingOtp ?: _state.value.latestOtp,
            lastSmsSyncMs = now,
            lastStatusNote = if (incomingOtp != null) {
                "OTP ${incomingOtp.code} forwarded from ${incomingOtp.sender}"
            } else if (sent) {
                "Synced ${page.size} SMS threads to peer(s)"
            } else {
                "Loaded ${mergedThreads.size} local SMS threads"
            }
        )
        persistCurrentPeerSnapshot()
        return mergedThreads
    }

    fun onIncomingSmsCaptured(
        sender: String,
        body: String,
        timestampMs: Long = System.currentTimeMillis()
    ): OtpMessagePayload? {
        if (!smsSyncEnabled) return null
        val otpCode = extractOtpCode(body)
        val otpPayload = if (otpCode != null) {
            OtpMessagePayload(
                code = otpCode,
                sender = sender,
                rawMessage = body,
                receivedAtMs = timestampMs,
                sourcePackage = "android.provider.Telephony.SMS_RECEIVED"
            )
        } else {
            null
        }

        val currentThreads = querySmsConversations().toMutableList()
        val syntheticEntry = SmsMessageEntry(
            messageId = timestampMs,
            sender = sender,
            body = body,
            timestampMs = timestampMs,
            isOutgoing = false,
            isRead = false
        )
        val existingIdx = currentThreads.indexOfFirst {
            normalizePhone(it.address).endsWith(normalizePhone(sender).takeLast(10)) &&
                normalizePhone(sender).isNotEmpty()
        }
        if (existingIdx >= 0) {
            val existing = currentThreads[existingIdx]
            currentThreads[existingIdx] = existing.copy(
                snippet = body,
                lastTimestampMs = timestampMs,
                unreadCount = existing.unreadCount + 1,
                recentMessages = (existing.recentMessages + syntheticEntry).takeLast(MAX_MESSAGES_PER_THREAD)
            )
        } else {
            currentThreads.add(
                0,
                SmsThreadSummary(
                    threadId = timestampMs,
                    address = sender,
                    contactName = lookupContactNameByNumber(sender),
                    snippet = body,
                    lastTimestampMs = timestampMs,
                    unreadCount = 1,
                    recentMessages = listOf(syntheticEntry)
                )
            )
        }

        val isBtOnly = isBluetoothOnlyProvider()
        val wireThreads = currentThreads.take(if (isBtOnly) 15 else 30).map { t ->
            if (isBtOnly) t.copy(recentMessages = t.recentMessages.takeLast(4)) else t
        }
        val packet = ControlPacket.SmsSyncPacket(
            threads = wireThreads,
            incomingOtp = otpPayload,
            sourceDeviceId = localDeviceIdProvider()
        )
        onSendPacket(packet)

        val updatedRecentOtps = if (otpPayload != null) {
            (listOf(otpPayload) + _state.value.recentOtps).distinctBy { "${it.code}_${it.receivedAtMs}" }.take(10)
        } else {
            _state.value.recentOtps
        }

        _state.value = _state.value.copy(
            smsThreads = currentThreads,
            latestOtp = otpPayload ?: _state.value.latestOtp,
            recentOtps = updatedRecentOtps,
            lastSmsSyncMs = timestampMs,
            lastStatusNote = if (otpPayload != null) {
                "Live OTP ${otpPayload.code} from $sender pushed to Secondary device"
            } else {
                "Incoming SMS from $sender synced"
            }
        )
        val resolvedSenderName = lookupContactNameByNumber(sender) ?: sender
        onIncomingSmsForVoiceAnnouncement(resolvedSenderName, body, timestampMs)
        return otpPayload
    }

    fun onRemoteSmsSyncReceived(packet: ControlPacket.SmsSyncPacket, fallbackPeerId: String = "") {
        if (!smsSyncEnabled) return
        val sourceId = packet.sourceDeviceId.ifBlank { fallbackPeerId }.trim()
        val otp = packet.incomingOtp
        val updatedOtps = if (otp != null) {
            (listOf(otp) + _state.value.recentOtps).distinctBy { "${it.code}_${it.receivedAtMs}" }.take(10)
        } else {
            _state.value.recentOtps
        }

        val baseThreads = if (sourceId.isNotEmpty() && _state.value.activePeerId.isNotEmpty() && sourceId != _state.value.activePeerId) {
            perPeerSnapshots[sourceId]?.smsThreads.orEmpty()
        } else {
            _state.value.smsThreads
        }
        val incomingThreads = when {
            packet.pageOffset > 0 ->
                (baseThreads + packet.threads).distinctBy { it.threadId }
            packet.threads.isNotEmpty() ->
                (packet.threads + baseThreads)
                    .distinctBy { it.threadId }
                    .sortedByDescending { it.lastTimestampMs }
            else -> baseThreads
        }
        val updatedThreadMap = _state.value.threadMessagesByThreadId.toMutableMap()
        incomingThreads.forEach { summary ->
            if (summary.recentMessages.isNotEmpty()) {
                val existing = updatedThreadMap[summary.threadId]
                if (existing == null || summary.recentMessages.size >= existing.size) {
                    updatedThreadMap[summary.threadId] = summary.recentMessages
                }
            }
        }
        val packetThreadId = packet.threadId
        if (packetThreadId != null && packet.threadMessages.isNotEmpty()) {
            updatedThreadMap[packetThreadId] = packet.threadMessages
        }

        val resolvedActiveThreadId = packet.threadId
            ?: _state.value.activeThreadId
            ?: incomingThreads.firstOrNull()?.threadId
        val resolvedActiveMessages = when {
            packet.threadId != null && packet.threadMessages.isNotEmpty() -> packet.threadMessages
            resolvedActiveThreadId != null -> updatedThreadMap[resolvedActiveThreadId]
                ?: incomingThreads.firstOrNull { it.threadId == resolvedActiveThreadId }?.recentMessages
                ?: emptyList()
            else -> emptyList()
        }

        val now = System.currentTimeMillis()
        val canonicalPeerId = sourceId.ifBlank { _state.value.activePeerId }.trim()
        if (canonicalPeerId.isNotEmpty()) {
            val prev = perPeerSnapshots[canonicalPeerId] ?: PeerPersonalDataSnapshot()
            perPeerSnapshots[canonicalPeerId] = prev.copy(smsThreads = incomingThreads, lastSmsSyncMs = now)
        }

        _state.value = _state.value.copy(
            activePeerId = canonicalPeerId,
            smsThreads = incomingThreads,
            hasMoreSmsThreads = packet.hasMore,
            activeThreadId = resolvedActiveThreadId,
            activeThreadMessages = resolvedActiveMessages,
            threadMessagesByThreadId = updatedThreadMap,
            latestOtp = otp ?: _state.value.latestOtp,
            recentOtps = updatedOtps,
            lastSmsSyncMs = now,
            lastStatusNote = when {
                otp != null -> "OTP ${otp.code} received from ${otp.sender}"
                packet.threadId != null && packet.threadMessages.isNotEmpty() ->
                    "Loaded ${packet.threadMessages.size} messages for thread #${packet.threadId}"
                else -> "Received ${packet.threads.size} SMS conversations from SIM Host"
            }
        )
        persistCurrentPeerSnapshot()

        if (otp != null) {
            if (autoCopyOtpProvider()) {
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("OTP", otp.code))
                }
            }
            postHighPriorityOtpNotification(otp)
        }

        // Trigger SMS heads-up notification + optional voice announcement if a brand-new incoming message arrived
        if (packet.pageOffset == 0 && packet.threadId == null) {
            val newestThread = packet.threads.maxByOrNull { it.lastTimestampMs }
            val newestIncoming = newestThread?.recentMessages?.lastOrNull { !it.isOutgoing }
            if (newestThread != null && newestIncoming != null && (now - newestIncoming.timestampMs) <= 45_000L) {
                val senderLabel = newestThread.contactName?.takeIf { it.isNotBlank() } ?: newestThread.address
                val smsDedupeKey = "${newestThread.address}_${newestIncoming.timestampMs}_${newestIncoming.body.hashCode()}"
                if (otp == null && smsDedupeKey != lastNotifiedRemoteSmsKey) {
                    lastNotifiedRemoteSmsKey = smsDedupeKey
                    postIncomingRemoteSmsNotification(
                        senderDisplayName = senderLabel,
                        senderNumber = newestThread.address,
                        body = newestIncoming.body,
                        timestampMs = newestIncoming.timestampMs
                    )
                }
                onIncomingSmsForVoiceAnnouncement(senderLabel, newestIncoming.body, newestIncoming.timestampMs)
            }
        }
    }

    fun sendReplyFromSecondary(
        recipient: String,
        body: String,
        threadId: Long? = null,
        simSlotIndex: Int = -1
    ): Boolean {
        val cleanRecipient = recipient.trim()
        val cleanBody = body.trim()
        if (cleanRecipient.isEmpty() || cleanBody.isEmpty()) return false

        val now = System.currentTimeMillis()
        val resolvedThreadId = threadId?.takeIf { it > 0L }
            ?: _state.value.smsThreads.firstOrNull {
                normalizePhone(it.address).takeLast(10) == normalizePhone(cleanRecipient).takeLast(10)
            }?.threadId
            ?: 0L

        val cmd = ControlPacket.SendSmsCommand(
            recipient = cleanRecipient,
            body = cleanBody,
            threadId = resolvedThreadId,
            requestId = "sms-$now",
            simSlotIndex = simSlotIndex
        )
        val sent = onSendPacket(cmd)

        val optimisticMsg = SmsMessageEntry(
            messageId = now,
            sender = cleanRecipient,
            body = cleanBody,
            timestampMs = now,
            isOutgoing = true,
            isRead = true,
            simSlotIndex = simSlotIndex,
            deliveryState = if (sent) "SENDING" else "FAILED",
            sentTimestampMs = now,
            deliveredTimestampMs = 0L,
            simSlotLabel = if (simSlotIndex >= 0) "SIM ${simSlotIndex + 1}" else ""
        )
        val updatedActiveMessages = _state.value.activeThreadMessages + optimisticMsg
        val updatedMap = _state.value.threadMessagesByThreadId +
            (resolvedThreadId to ((_state.value.threadMessagesByThreadId[resolvedThreadId].orEmpty()) + optimisticMsg))

        val existingThreads = _state.value.smsThreads.toMutableList()
        val existingIdx = existingThreads.indexOfFirst {
            it.threadId == resolvedThreadId ||
                (normalizePhone(it.address).takeLast(10) == normalizePhone(cleanRecipient).takeLast(10) && normalizePhone(cleanRecipient).isNotEmpty())
        }
        if (existingIdx >= 0) {
            val prev = existingThreads[existingIdx]
            existingThreads[existingIdx] = prev.copy(
                snippet = cleanBody,
                lastTimestampMs = now,
                recentMessages = (prev.recentMessages + optimisticMsg).takeLast(MAX_MESSAGES_PER_THREAD)
            )
        } else {
            existingThreads.add(
                0,
                SmsThreadSummary(
                    threadId = resolvedThreadId,
                    address = cleanRecipient,
                    contactName = lookupContactNameByNumber(cleanRecipient),
                    snippet = cleanBody,
                    lastTimestampMs = now,
                    unreadCount = 0,
                    recentMessages = listOf(optimisticMsg)
                )
            )
        }

        val simNote = if (simSlotIndex >= 0) " (SIM ${simSlotIndex + 1})" else ""
        _state.value = _state.value.copy(
            smsThreads = existingThreads,
            activeThreadId = resolvedThreadId,
            activeThreadMessages = updatedActiveMessages,
            threadMessagesByThreadId = updatedMap,
            lastStatusNote = if (sent) {
                "Sent SMS reply to $cleanRecipient$simNote via SIM Host"
            } else {
                "Queued SMS reply to $cleanRecipient$simNote"
            }
        )
        return sent
    }

    fun sendOrDispatchSms(
        recipient: String,
        body: String,
        threadId: Long? = null,
        simSlotIndex: Int = -1,
        isHubRole: Boolean = false
    ): Boolean {
        val cleanRecipient = recipient.trim()
        val cleanBody = body.trim()
        if (cleanRecipient.isEmpty() || cleanBody.isEmpty()) return false
        return if (isHubRole && hasPermission(Manifest.permission.SEND_SMS)) {
            val now = System.currentTimeMillis()
            val resolvedThreadId = threadId?.takeIf { it > 0L }
                ?: _state.value.smsThreads.firstOrNull {
                    normalizePhone(it.address).takeLast(10) == normalizePhone(cleanRecipient).takeLast(10)
                }?.threadId
                ?: now
            val dispatched = handleIncomingSendSmsCommand(
                ControlPacket.SendSmsCommand(
                    recipient = cleanRecipient,
                    body = cleanBody,
                    threadId = resolvedThreadId,
                    requestId = "sms-$now",
                    simSlotIndex = simSlotIndex
                )
            )
            val optimisticMsg = SmsMessageEntry(
                messageId = now,
                sender = cleanRecipient,
                body = cleanBody,
                timestampMs = now,
                isOutgoing = true,
                isRead = true,
                simSlotIndex = simSlotIndex,
                deliveryState = "SENDING",
                sentTimestampMs = now,
                deliveredTimestampMs = 0L,
                simSlotLabel = if (simSlotIndex >= 0) "SIM ${simSlotIndex + 1}" else ""
            )
            val updatedActiveMessages = _state.value.activeThreadMessages + optimisticMsg
            val updatedMap = _state.value.threadMessagesByThreadId +
                (resolvedThreadId to ((_state.value.threadMessagesByThreadId[resolvedThreadId].orEmpty()) + optimisticMsg))
            _state.value = _state.value.copy(
                activeThreadId = resolvedThreadId,
                activeThreadMessages = updatedActiveMessages,
                threadMessagesByThreadId = updatedMap
            )
            dispatched
        } else {
            sendReplyFromSecondary(cleanRecipient, cleanBody, threadId, simSlotIndex)
        }
    }

    @SuppressLint("MissingPermission")
    fun handleIncomingSendSmsCommand(command: ControlPacket.SendSmsCommand): Boolean {
        val recipient = command.recipient.trim()
        val body = command.body.trim()
        if (recipient.isEmpty() || body.isEmpty()) return false

        val reqId = command.requestId.ifBlank { "sms-${System.currentTimeMillis()}" }
        val sendStartMs = System.currentTimeMillis()
        val simSlotLabel = if (command.simSlotIndex >= 0) "SIM ${command.simSlotIndex + 1}" else ""

        if (!hasPermission(Manifest.permission.SEND_SMS)) {
            _state.value = _state.value.copy(
                lastStatusNote = "Cannot send SMS to $recipient: SEND_SMS permission missing"
            )
            val failedPacket = ControlPacket.SmsDeliveryUpdatePacket(
                requestId = reqId,
                threadId = command.threadId,
                recipient = recipient,
                deliveryState = "FAILED",
                sentTimestampMs = sendStartMs,
                deliveredTimestampMs = 0L,
                simSlotIndex = command.simSlotIndex,
                simSlotLabel = simSlotLabel,
                sourceDeviceId = localDeviceIdProvider()
            )
            onSendPacket(failedPacket)
            onRemoteSmsDeliveryUpdateReceived(failedPacket, localDeviceIdProvider())
            return false
        }

        return runCatching {
            val resolvedSubId = resolveSubscriptionIdForSimSlot(command.simSlotIndex)
            val smsManager: SmsManager = omniSmsMmsEngine.resolveSmsManager(resolvedSubId)
            val parts = smsManager.divideMessage(body) ?: arrayListOf(body)
            val partCount = parts.size.coerceAtLeast(1)

            recordSentSmsInCache(
                recipient = recipient,
                body = body,
                threadId = command.threadId,
                requestId = reqId,
                timestampMs = sendStartMs,
                simSlotIndex = command.simSlotIndex,
                deliveryState = "SENDING",
                sentTimestampMs = sendStartMs
            )

            val simLabel = if (command.simSlotIndex >= 0) " via SIM ${command.simSlotIndex + 1}" else ""
            _state.value = _state.value.copy(
                lastStatusNote = "Dispatching SMS to $recipient$simLabel ($partCount part(s))..."
            )
            scope.launch {
                val sentOk = omniSmsMmsEngine.sendMultipartSmsAwait(
                    address = recipient,
                    body = body,
                    subId = resolvedSubId,
                    onDelivered = { deliveredAtMs ->
                        updateSentSmsCacheDelivery(
                            requestId = reqId,
                            deliveryState = "DELIVERED",
                            sentTimestampMs = sendStartMs,
                            deliveredTimestampMs = deliveredAtMs
                        )
                        val deliveryPacket = ControlPacket.SmsDeliveryUpdatePacket(
                            requestId = reqId,
                            threadId = command.threadId,
                            recipient = recipient,
                            deliveryState = "DELIVERED",
                            sentTimestampMs = sendStartMs,
                            deliveredTimestampMs = deliveredAtMs,
                            simSlotIndex = command.simSlotIndex,
                            simSlotLabel = simSlotLabel,
                            sourceDeviceId = localDeviceIdProvider()
                        )
                        onSendPacket(deliveryPacket)
                        onRemoteSmsDeliveryUpdateReceived(deliveryPacket, localDeviceIdProvider())
                    }
                )
                val sentAtMs = System.currentTimeMillis()
                val newState = if (sentOk) "SENT" else "FAILED"
                updateSentSmsCacheDelivery(
                    requestId = reqId,
                    deliveryState = newState,
                    sentTimestampMs = sentAtMs,
                    deliveredTimestampMs = 0L
                )
                val sentPacket = ControlPacket.SmsDeliveryUpdatePacket(
                    requestId = reqId,
                    threadId = command.threadId,
                    recipient = recipient,
                    deliveryState = newState,
                    sentTimestampMs = sentAtMs,
                    deliveredTimestampMs = 0L,
                    simSlotIndex = command.simSlotIndex,
                    simSlotLabel = simSlotLabel,
                    sourceDeviceId = localDeviceIdProvider()
                )
                onSendPacket(sentPacket)
                onRemoteSmsDeliveryUpdateReceived(sentPacket, localDeviceIdProvider())

                _state.value = _state.value.copy(
                    lastStatusNote = if (sentOk) {
                        "Sent SMS to $recipient$simLabel ($partCount part(s))"
                    } else {
                        "SMS send failed for $recipient$simLabel"
                    }
                )
                syncSmsThreadsToPeers()
            }
            true
        }.getOrElse { e ->
            _state.value = _state.value.copy(
                lastStatusNote = "SMS send failed: ${e.message}"
            )
            val failedPacket = ControlPacket.SmsDeliveryUpdatePacket(
                requestId = reqId,
                threadId = command.threadId,
                recipient = recipient,
                deliveryState = "FAILED",
                sentTimestampMs = sendStartMs,
                deliveredTimestampMs = 0L,
                simSlotIndex = command.simSlotIndex,
                simSlotLabel = simSlotLabel,
                sourceDeviceId = localDeviceIdProvider()
            )
            onSendPacket(failedPacket)
            onRemoteSmsDeliveryUpdateReceived(failedPacket, localDeviceIdProvider())
            false
        }
    }

    fun onRemoteSmsDeliveryUpdateReceived(
        packet: ControlPacket.SmsDeliveryUpdatePacket,
        fallbackPeerId: String = ""
    ) {
        val normRecipient = normalizePhone(packet.recipient).takeLast(10)
        fun updateList(messages: List<SmsMessageEntry>): List<SmsMessageEntry> {
            val targetIdx = messages.indexOfLast { msg ->
                msg.isOutgoing && (
                    packet.requestId.endsWith(msg.messageId.toString()) ||
                        abs(msg.timestampMs - packet.sentTimestampMs) <= 120_000L ||
                        (normRecipient.isNotEmpty() && normalizePhone(msg.sender).takeLast(10) == normRecipient)
                    )
            }
            if (targetIdx < 0) return messages
            val updated = messages.toMutableList()
            val prev = updated[targetIdx]
            updated[targetIdx] = prev.copy(
                deliveryState = packet.deliveryState,
                sentTimestampMs = if (packet.sentTimestampMs > 0L) packet.sentTimestampMs else prev.sentTimestampMs,
                deliveredTimestampMs = if (packet.deliveredTimestampMs > 0L) packet.deliveredTimestampMs else prev.deliveredTimestampMs,
                simSlotIndex = if (packet.simSlotIndex >= 0) packet.simSlotIndex else prev.simSlotIndex,
                simSlotLabel = packet.simSlotLabel.ifBlank { prev.simSlotLabel }
            )
            return updated
        }

        val updatedActive = updateList(_state.value.activeThreadMessages)
        val updatedMap = _state.value.threadMessagesByThreadId.mapValues { (_, list) -> updateList(list) }
        val updatedThreads = _state.value.smsThreads.map { thread ->
            thread.copy(recentMessages = updateList(thread.recentMessages))
        }
        _state.value = _state.value.copy(
            smsThreads = updatedThreads,
            activeThreadMessages = updatedActive,
            threadMessagesByThreadId = updatedMap,
            lastStatusNote = "SMS to ${packet.recipient}: ${packet.deliveryState}"
        )
    }

    @SuppressLint("MissingPermission")
    private fun resolveSubscriptionIdForSimSlot(simSlotIndex: Int): Int {
        if (simSlotIndex >= 0 && hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            val subId = runCatching {
                val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                sm?.getActiveSubscriptionInfoForSimSlotIndex(simSlotIndex)?.subscriptionId
                    ?: sm?.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == simSlotIndex }?.subscriptionId
                    ?: sm?.activeSubscriptionInfoList?.getOrNull(simSlotIndex)?.subscriptionId
            }.getOrNull()
            if (subId != null && subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                return subId
            }
        }
        return -1
    }

    fun requestAllDataFromHost(scopeFilter: DataSyncScope = DataSyncScope.ALL): Boolean {
        return requestDataSyncFromHost(
            requestContacts = scopeFilter == DataSyncScope.ALL || scopeFilter == DataSyncScope.CONTACTS,
            requestCallLogs = scopeFilter == DataSyncScope.ALL || scopeFilter == DataSyncScope.CALL_HISTORY,
            requestSms = scopeFilter == DataSyncScope.ALL ||
                scopeFilter == DataSyncScope.SMS_THREADS ||
                scopeFilter == DataSyncScope.GET_THREAD_MESSAGES
        )
    }

    fun handleDataSyncRequest(request: ControlPacket.DataSyncRequest) {
        scope.launch {
            if (request.scope == DataSyncScope.GET_THREAD_MESSAGES || request.threadId != null) {
                val targetTid = request.threadId ?: querySmsConversations(maxThreads = 5, maxMessagesPerThread = 2).firstOrNull()?.threadId
                if (targetTid != null) {
                    loadOrRequestThreadMessages(
                        threadId = targetTid,
                        address = request.address,
                        isHubRole = true,
                        requestRemoteIfNeeded = false
                    )
                } else {
                    syncSmsThreadsToPeers()
                }
                return@launch
            }

            val wantsContacts = request.requestContacts ||
                request.scope == DataSyncScope.ALL ||
                request.scope == DataSyncScope.CONTACTS
            val wantsCallLogs = request.requestCallLogs ||
                request.scope == DataSyncScope.ALL ||
                request.scope == DataSyncScope.CALL_HISTORY
            val wantsSms = request.requestSms ||
                request.scope == DataSyncScope.ALL ||
                request.scope == DataSyncScope.SMS_THREADS

            if (wantsContacts) syncContactsToPeers()
            if (wantsCallLogs) syncCallHistoryToPeers()
            if (wantsSms) syncSmsThreadsToPeers()
        }
    }

    fun handleDeltaSyncRequest(request: ControlPacket.DeltaSyncRequestPacket) {
        scope.launch {
            val pageSize = request.pageSize.coerceIn(1, 100)
            val pageOffset = request.pageOffset.coerceAtLeast(0)
            when (request.scope) {
                DataSyncScope.CONTACTS ->
                    syncContactsToPeers(pageOffset = pageOffset, pageSize = pageSize)
                DataSyncScope.CALL_HISTORY ->
                    syncCallHistoryToPeers(
                        sinceTimestampMs = request.sinceTimestampMs,
                        pageOffset = pageOffset,
                        pageSize = pageSize
                    )
                DataSyncScope.SMS_THREADS ->
                    syncSmsThreadsToPeers(
                        sinceTimestampMs = request.sinceTimestampMs,
                        pageOffset = pageOffset,
                        pageSize = pageSize
                    )
                DataSyncScope.GET_THREAD_MESSAGES -> {
                    val targetTid = request.threadId
                        ?: _state.value.activeThreadId
                        ?: querySmsConversations(maxThreads = 5, maxMessagesPerThread = 2).firstOrNull()?.threadId
                    if (targetTid != null) {
                        loadOrRequestThreadMessages(
                            threadId = targetTid,
                            isHubRole = true,
                            requestRemoteIfNeeded = false
                        )
                    }
                }
                DataSyncScope.ALL -> {
                    syncContactsToPeers(pageOffset = pageOffset, pageSize = pageSize)
                    syncCallHistoryToPeers(
                        sinceTimestampMs = request.sinceTimestampMs,
                        pageOffset = pageOffset,
                        pageSize = pageSize
                    )
                    syncSmsThreadsToPeers(
                        sinceTimestampMs = request.sinceTimestampMs,
                        pageOffset = pageOffset,
                        pageSize = pageSize
                    )
                }
            }
        }
    }

    fun recordSentSmsInCache(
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
        val normalized = normalizePhone(cleanRecipient).takeLast(10)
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
            if (sentViaBridgeCache.size > MAX_SENT_CACHE_SIZE) {
                sentViaBridgeCache.removeAt(sentViaBridgeCache.lastIndex)
            }
            persistSentSmsCacheToDiskLocked()
        }
    }

    private fun updateSentSmsCacheDelivery(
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

    fun mergeSentSmsCacheIntoThreadMessages(
        threadId: Long,
        providerMessages: List<SmsMessageEntry>,
        threadAddress: String? = null
    ): List<SmsMessageEntry> {
        val cachedSnapshot = synchronized(sentViaBridgeCache) { sentViaBridgeCache.toList() }
        if (cachedSnapshot.isEmpty()) return providerMessages

        val resolvedPhone = threadAddress?.let { normalizePhone(it).takeLast(10) }
            ?: providerMessages.firstOrNull()?.sender?.let { normalizePhone(it).takeLast(10) }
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

    fun mergeSentSmsCacheIntoThreads(providerThreads: List<SmsThreadSummary>): List<SmsThreadSummary> {
        val cachedSnapshot = synchronized(sentViaBridgeCache) { sentViaBridgeCache.toList() }
        if (cachedSnapshot.isEmpty()) return providerThreads

        val result = providerThreads.toMutableList()
        cachedSnapshot.forEach { cached ->
            val targetIdx = result.indexOfFirst { summary ->
                (cached.threadId != null && summary.threadId == cached.threadId) ||
                    (cached.normalizedRecipient.isNotEmpty() &&
                        normalizePhone(summary.address).takeLast(10) == cached.normalizedRecipient)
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
                        .takeLast(MAX_MESSAGES_PER_THREAD)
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
                        contactName = lookupContactNameByNumber(cached.recipient),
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

    private fun resolveSinceTimestamp(scope: DataSyncScope): Long = when (scope) {
        DataSyncScope.CONTACTS -> _state.value.lastContactsSyncMs
        DataSyncScope.CALL_HISTORY -> _state.value.lastCallHistorySyncMs
        DataSyncScope.SMS_THREADS, DataSyncScope.GET_THREAD_MESSAGES -> _state.value.lastSmsSyncMs
        DataSyncScope.ALL -> minOf(
            _state.value.lastContactsSyncMs,
            _state.value.lastCallHistorySyncMs,
            _state.value.lastSmsSyncMs
        )
    }

    private fun persistCurrentPeerSnapshot() {
        val cur = _state.value
        val pid = cur.activePeerId.trim()
        if (pid.isEmpty()) return
        perPeerSnapshots[pid] = PeerPersonalDataSnapshot(
            contacts = cur.contacts.take(150),
            callHistory = cur.callHistory.take(100),
            smsThreads = cur.smsThreads.take(60),
            hasMoreContacts = cur.hasMoreContacts,
            hasMoreCallHistory = cur.hasMoreCallHistory,
            hasMoreSmsThreads = cur.hasMoreSmsThreads,
            activeThreadId = cur.activeThreadId,
            lastContactsSyncMs = cur.lastContactsSyncMs,
            lastCallHistorySyncMs = cur.lastCallHistorySyncMs,
            lastSmsSyncMs = cur.lastSmsSyncMs
        )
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

    fun clearPeerCache(peerId: String) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        val keysToRemove = perPeerSnapshots.keys.filter { it.equals(cleanId, ignoreCase = true) }
        keysToRemove.forEach { perPeerSnapshots.remove(it) }
        val encoded = runCatching {
            PacketCodec.json.encodeToString(perPeerSnapshots.toMap())
        }.getOrDefault("{}")
        cachePrefs.edit().putString(KEY_PER_PEER_SNAPSHOTS, encoded).apply()
        if (_state.value.activePeerId.equals(cleanId, ignoreCase = true)) {
            _state.value = PersonalDataUiState(
                isSmsSyncEnabled = _state.value.isSmsSyncEnabled,
                selectedSimSlotIndex = _state.value.selectedSimSlotIndex
            )
        }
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
            sentViaBridgeCache.addAll(parsed.take(MAX_SENT_CACHE_SIZE))
        }
    }

    // =========================================================================
    // High-Priority OTP Notification with One-Tap "Copy OTP" Action
    // =========================================================================

    @SuppressLint("MissingPermission")
    fun postHighPriorityOtpNotification(otp: OtpMessagePayload) {
        ensureOtpNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            return
        }

        val notifId = OTP_NOTIFICATION_ID + (otp.code.hashCode() and 0xFF)
        val copyIntent = Intent(context, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_COPY_OTP
            putExtra(OtpActionReceiver.EXTRA_OTP_CODE, otp.code)
            putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val copyPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId,
            copyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notifId + 1000,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val localOnlyExtras = android.os.Bundle().apply {
            putBoolean("bridge_mirrored_local_only", true)
        }
        val replyRemoteInput = androidx.core.app.RemoteInput.Builder(OtpActionReceiver.KEY_SMS_REPLY_TEXT)
            .setLabel("Reply SMS to ${otp.sender}")
            .build()
        val replyIntent = Intent(context, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_REPLY_SMS
            putExtra(OtpActionReceiver.EXTRA_SMS_SENDER, otp.sender)
            putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val replyPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 500,
            replyIntent,
            replyFlags
        )
        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notification_bridge,
            "Reply",
            replyPendingIntent
        )
            .addRemoteInput(replyRemoteInput)
            .setAllowGeneratedReplies(true)
            .build()

        val dismissIntent = Intent(context, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_DISMISS_NOTIFICATION
            putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val dismissPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 700,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val smsPeerName = HybridTransportService.activeRouter?.peers?.value
            ?.firstOrNull { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
            ?.let { (it.customAliasName ?: it.deviceName).takeIf(String::isNotBlank) }
        val smsSubText = if (!smsPeerName.isNullOrBlank()) "SMS • $smsPeerName" else "SMS"

        val accentColor = NotificationThemeResolver.resolveAccentArgb(context)
        val publicRedactedNotification = NotificationCompat.Builder(context, OTP_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(accentColor)
            .setContentTitle("Verification code received")
            .setContentText("Unlock device to view code")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setLocalOnly(true)
            .build()

        val notification = NotificationCompat.Builder(context, OTP_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(accentColor)
            .setContentTitle("Code ${otp.code} · ${otp.sender}")
            .setContentText(otp.rawMessage)
            .setSubText(smsSubText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(otp.rawMessage))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicRedactedNotification)
            .setLocalOnly(true)
            .addExtras(localOnlyExtras)
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent)
            .addAction(
                R.drawable.ic_notification_bridge,
                "Copy OTP · ${otp.code}",
                copyPendingIntent
            )
            .addAction(replyAction)
            .addAction(R.drawable.ic_notification_bridge, "Dismiss", dismissPendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }
    }

    @SuppressLint("MissingPermission")
    fun postIncomingRemoteSmsNotification(
        senderDisplayName: String,
        senderNumber: String,
        body: String,
        timestampMs: Long
    ) {
        if (body.isBlank()) return
        ensureOtpNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            return
        }

        val notifId = REMOTE_SMS_NOTIFICATION_BASE_ID + (abs(senderNumber.hashCode()) % 500)
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            context,
            notifId,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val replyRemoteInput = androidx.core.app.RemoteInput.Builder(OtpActionReceiver.KEY_SMS_REPLY_TEXT)
            .setLabel("Reply to $senderDisplayName")
            .build()
        val replyIntent = Intent(context, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_REPLY_SMS
            putExtra(OtpActionReceiver.EXTRA_SMS_SENDER, senderNumber)
            putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val replyPi = PendingIntent.getBroadcast(context, notifId + 1000, replyIntent, replyFlags)
        val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_notification_bridge, "Reply", replyPi)
            .addRemoteInput(replyRemoteInput)
            .setAllowGeneratedReplies(true)
            .build()

        val callIntent = Intent(context, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_CALL_SMS_SENDER
            putExtra(OtpActionReceiver.EXTRA_SMS_SENDER, senderNumber)
            putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val callPi = PendingIntent.getBroadcast(
            context,
            notifId + 2000,
            callIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissIntent = Intent(context, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_DISMISS_NOTIFICATION
            putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val dismissPi = PendingIntent.getBroadcast(
            context,
            notifId + 3000,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val senderPerson = androidx.core.app.Person.Builder()
            .setName(senderDisplayName.ifBlank { senderNumber })
            .build()
        val style = NotificationCompat.MessagingStyle(
            androidx.core.app.Person.Builder().setName("You").build()
        ).addMessage(body, timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(), senderPerson)

        val localOnlyExtras = android.os.Bundle().apply {
            putBoolean("bridge_mirrored_local_only", true)
        }

        val smsPeerName = HybridTransportService.activeRouter?.peers?.value
            ?.firstOrNull { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
            ?.let { (it.customAliasName ?: it.deviceName).takeIf(String::isNotBlank) }
        val smsSubText = if (!smsPeerName.isNullOrBlank()) "SMS • $smsPeerName" else "SMS"

        val notification = NotificationCompat.Builder(context, OTP_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(NotificationThemeResolver.resolveAccentArgb(context))
            .setContentTitle(senderDisplayName.ifBlank { senderNumber })
            .setContentText(body)
            .setSubText(smsSubText)
            .setStyle(style)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setLocalOnly(true)
            .addExtras(localOnlyExtras)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .addAction(replyAction)
            .addAction(R.drawable.ic_notification_bridge, "Call", callPi)
            .addAction(R.drawable.ic_notification_bridge, "Dismiss", dismissPi)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }
    }

    private fun ensureOtpNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                OTP_CHANNEL_ID,
                "Live OTP & SMS Bridge",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High-priority one-time passcode alerts synced from SIM Host"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun registerSmsReceiver() {
        if (smsReceiverRegistered) return
        val filter = IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION).apply {
            priority = IntentFilter.SYSTEM_HIGH_PRIORITY
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(smsReceivedReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(smsReceivedReceiver, filter)
            }
            smsReceiverRegistered = true
        }
    }

    private fun unregisterSmsReceiver() {
        if (!smsReceiverRegistered) return
        runCatching { context.unregisterReceiver(smsReceivedReceiver) }
        smsReceiverRegistered = false
    }

    private fun lookupContactNameByNumber(phoneNumber: String): String? {
        if (phoneNumber.isBlank() || !hasPermission(Manifest.permission.READ_CONTACTS)) return null
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(phoneNumber)
        )
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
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

    private class MutableThreadAccumulator(
        val threadId: Long,
        val address: String,
        val snippet: String,
        val lastTimestampMs: Long,
        var unreadCount: Int = 0,
        val messages: MutableList<SmsMessageEntry> = ArrayList()
    )

    companion object {
        const val OTP_CHANNEL_ID = "bridge_otp_high_channel"
        const val OTP_NOTIFICATION_ID = 7100
        const val REMOTE_SMS_NOTIFICATION_BASE_ID = 7500
        private const val PREFS_PERSONAL_DATA_CACHE = "bridge_personal_data_cache"
        private const val KEY_SENT_SMS_CACHE = "sent_via_bridge_cache"
        private const val KEY_PER_PEER_SNAPSHOTS = "per_peer_snapshots"

        const val DEFAULT_PAGE_SIZE = 30
        const val BT_COMPACT_PAGE_SIZE = 20
        const val MAX_SENT_CACHE_SIZE = 60
        const val MAX_THUMBNAIL_CONTACTS = 30
        const val MAX_MESSAGES_PER_THREAD = 30
        const val MAX_MESSAGES_PER_THREAD_DRILLDOWN = 200
        const val MAX_SMS_ROWS_SCAN = 600

        val OTP_CODE_REGEX = Regex("""(?:\b\d{4,8}\b)""")

        private val OTP_CONTEXT_KEYWORDS = listOf(
            "otp", "code", "verification", "verify", "passcode", "pin",
            "login", "bank", "auth", "one-time", "one time", "security", "transaction"
        )

        private val DATE_CUE_REGEX = Regex(
            """\b(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?|date|dated|year|yr|exp(?:iry|ires)?|valid|until|till|dd|mm|yyyy)\b"""
        )
        private val CURRENCY_PREFIX_REGEX = Regex("""(?:₹|\$|€|£|rs\.?|inr)\s*$""", RegexOption.IGNORE_CASE)
        private val CURRENCY_SUFFIX_REGEX = Regex("""^\s*(?:₹|\$|€|£|rs\.?|inr)\b""", RegexOption.IGNORE_CASE)

        fun extractOtpCode(smsBody: String): String? {
            if (smsBody.isBlank()) return null
            val matches = OTP_CODE_REGEX.findAll(smsBody).toList()
            if (matches.isEmpty()) return null

            val lower = smsBody.lowercase()
            val keywordSpans = buildList {
                for (kw in OTP_CONTEXT_KEYWORDS) {
                    var idx = lower.indexOf(kw)
                    while (idx >= 0) {
                        add(idx..(idx + kw.length - 1))
                        idx = lower.indexOf(kw, idx + kw.length)
                    }
                }
            }
            if (keywordSpans.isEmpty()) return null

            val scoredCandidates = matches.mapNotNull { match ->
                val token = match.value
                val start = match.range.first
                val end = match.range.last

                val prefixWindow = smsBody.substring((start - 12).coerceAtLeast(0), start)
                val suffixWindow = smsBody.substring((end + 1).coerceAtMost(smsBody.length), (end + 10).coerceAtMost(smsBody.length))
                if (CURRENCY_PREFIX_REGEX.containsMatchIn(prefixWindow) ||
                    CURRENCY_SUFFIX_REGEX.containsMatchIn(suffixWindow)
                ) {
                    return@mapNotNull null
                }

                val asInt = token.toIntOrNull()
                if (token.length == 4 && asInt != null && asInt in 2020..2039) {
                    val prevChar = smsBody.getOrNull(start - 1)
                    val nextChar = smsBody.getOrNull(end + 1)
                    val adjacentDateSeparator = prevChar == '/' || prevChar == '-' || nextChar == '/' || nextChar == '-'
                    val dateContextWindow = lower.substring(
                        (start - 24).coerceAtLeast(0),
                        (end + 25).coerceAtMost(lower.length)
                    )
                    if (adjacentDateSeparator || DATE_CUE_REGEX.containsMatchIn(dateContextWindow)) {
                        return@mapNotNull null
                    }
                }

                val minDistance = keywordSpans.minOf { span ->
                    when {
                        end < span.first -> span.first - end
                        start > span.last -> start - span.last
                        else -> 0
                    }
                }
                match to minDistance
            }

            return scoredCandidates
                .minByOrNull { (_, distance) -> distance }
                ?.first
                ?.value
        }

        fun normalizePhone(raw: String): String =
            raw.filter { it.isDigit() || it == '+' }
    }
}
