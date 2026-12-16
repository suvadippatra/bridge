package com.omni.bridge

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.omni.bridge.telephony.OmniContactsAndCallsEngine
import com.omni.bridge.telephony.OmniSmsMmsEngine
import com.omni.bridge.telephony.PeerContactsAndCallsSyncHelper
import com.omni.bridge.telephony.PeerNotificationMirrorCoordinator
import com.omni.bridge.telephony.PeerSentSmsCacheStore
import com.omni.bridge.telephony.PeerSmsSyncCoordinator
import com.omni.bridge.telephony.SmsProviderObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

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
 * Manages two-way Personal Data Synchronization between the SIM Host and Secondary Companion
 * devices over Wi-Fi TCP or Bluetooth RFCOMM.
 *
 * Delegates contacts/call logs to [PeerContactsAndCallsSyncHelper], SMS/OTP flows to
 * [PeerSmsSyncCoordinator], cache persistence to [PeerSentSmsCacheStore], and notification
 * mirroring to [PeerNotificationMirrorCoordinator].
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

    val omniSmsMmsEngine = OmniSmsMmsEngine(context.applicationContext)
    val omniContactsAndCallsEngine = OmniContactsAndCallsEngine(context.applicationContext)

    private val cacheStore = PeerSentSmsCacheStore(
        cachePrefs = cachePrefs,
        contactNameLookup = { lookupContactNameByNumber(it) }
    )
    private val perPeerSnapshots: MutableMap<String, PeerPersonalDataSnapshot>
        get() = cacheStore.perPeerSnapshots

    private val notificationMirrorCoordinator = PeerNotificationMirrorCoordinator(
        context = context,
        smsThreadsProvider = { _state.value.smsThreads }
    )

    private val contactsAndCallsHelper = PeerContactsAndCallsSyncHelper(
        context = context,
        scope = scope,
        stateFlow = _state,
        cacheStore = cacheStore,
        omniContactsAndCallsEngine = omniContactsAndCallsEngine,
        localDeviceIdProvider = localDeviceIdProvider,
        isBluetoothOnlyProvider = isBluetoothOnlyProvider,
        adaptivePageSizeProvider = { adaptivePageSize() },
        onSendPacket = onSendPacket
    )

    private val smsCoordinator = PeerSmsSyncCoordinator(
        context = context,
        scope = scope,
        stateFlow = _state,
        cacheStore = cacheStore,
        omniSmsMmsEngine = omniSmsMmsEngine,
        notificationMirrorCoordinator = notificationMirrorCoordinator,
        localDeviceIdProvider = localDeviceIdProvider,
        autoCopyOtpProvider = autoCopyOtpProvider,
        isBluetoothOnlyProvider = isBluetoothOnlyProvider,
        smsSyncEnabledProvider = { smsSyncEnabled },
        adaptivePageSizeProvider = { adaptivePageSize() },
        lookupContactName = { lookupContactNameByNumber(it) },
        requestDataSyncFromHost = { reqContacts, reqCalls, reqSms, threadId, address ->
            requestDataSyncFromHost(reqContacts, reqCalls, reqSms, threadId, address)
        },
        onIncomingSmsForVoiceAnnouncement = onIncomingSmsForVoiceAnnouncement,
        onSendPacket = onSendPacket
    )

    private val smsProviderObserver = SmsProviderObserver(
        context = context.applicationContext,
        debounceMillis = 500L
    ) { changedUris ->
        if (changedUris.isEmpty()) return@SmsProviderObserver
        val uriStrings = changedUris.map { it.toString().lowercase() }
        val hasSmsOrMms = uriStrings.any { it.contains("sms") || it.contains("mms") }
        val hasCallLog = uriStrings.any { it.contains("call_log") }
        val hasContacts = uriStrings.any { it.contains("contacts") }

        if (smsSyncEnabled && hasSmsOrMms) syncSmsThreadsToPeers()
        if (hasCallLog) syncCallHistoryToPeers()
        if (hasContacts) syncContactsToPeers()
    }

    private var smsReceiverRegistered = false

    @Volatile
    private var smsSyncEnabled: Boolean = false

    init {
        cacheStore.loadFromDisk()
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
                onIncomingSmsCaptured(sender = sender, body = combinedBody, timestampMs = timestamp)
            }
        }
    }

    fun start() {
        notificationMirrorCoordinator.ensureOtpNotificationChannel()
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
        cacheStore.persistPeerSnapshot(_state.value)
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
        cacheStore.clearAll()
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

    // Contacts & Call History delegation
    fun queryLocalContacts(
        maxContacts: Int = Int.MAX_VALUE,
        includeThumbnails: Boolean = !isBluetoothOnlyProvider()
    ): List<SyncedContactEntry> = contactsAndCallsHelper.queryLocalContacts(maxContacts, includeThumbnails)

    fun sendOrExecuteContactMutation(
        command: ControlPacket.RemoteContactMutationCommand,
        isHubRole: Boolean
    ): Boolean = contactsAndCallsHelper.sendOrExecuteContactMutation(command, isHubRole)

    fun handleRemoteContactMutationCommand(command: ControlPacket.RemoteContactMutationCommand): Boolean =
        contactsAndCallsHelper.handleRemoteContactMutationCommand(command)

    fun syncContactsToPeers(
        pageOffset: Int = 0,
        pageSize: Int = adaptivePageSize(),
        autoStreamRemainingPages: Boolean = (pageOffset == 0)
    ): List<SyncedContactEntry> =
        contactsAndCallsHelper.syncContactsToPeers(pageOffset, pageSize, autoStreamRemainingPages)

    fun onRemoteContactsReceived(packet: ControlPacket.ContactsSyncPacket, fallbackPeerId: String = "") =
        contactsAndCallsHelper.onRemoteContactsReceived(packet, fallbackPeerId)

    fun queryCallHistory(limit: Int = Int.MAX_VALUE, offset: Int = 0): List<CallLogRecord> =
        contactsAndCallsHelper.queryCallHistory(limit, offset)

    fun sendOrExecuteCallLogDelete(callIds: List<Long>, isHubRole: Boolean): Boolean =
        contactsAndCallsHelper.sendOrExecuteCallLogDelete(callIds, isHubRole)

    fun handleRemoteCallLogDeleteCommand(command: ControlPacket.RemoteCallLogDeleteCommand): Boolean =
        contactsAndCallsHelper.handleRemoteCallLogDeleteCommand(command)

    fun syncCallHistoryToPeers(
        sinceTimestampMs: Long = 0L,
        pageOffset: Int = 0,
        pageSize: Int = adaptivePageSize()
    ): List<CallLogRecord> =
        contactsAndCallsHelper.syncCallHistoryToPeers(sinceTimestampMs, pageOffset, pageSize)

    fun onCallEnded() {
        scope.launch {
            delay(700L)
            syncCallHistoryToPeers()
        }
    }

    fun onRemoteCallHistoryReceived(packet: ControlPacket.CallHistorySyncPacket, fallbackPeerId: String = "") =
        contactsAndCallsHelper.onRemoteCallHistoryReceived(packet, fallbackPeerId)

    // SMS & OTP delegation
    fun loadOrRequestThreadMessages(
        threadId: Long,
        address: String? = null,
        isHubRole: Boolean = true,
        requestRemoteIfNeeded: Boolean = true
    ): List<SmsMessageEntry> =
        smsCoordinator.loadOrRequestThreadMessages(threadId, address, isHubRole, requestRemoteIfNeeded)

    fun querySmsThreadMessages(
        threadId: Long,
        limit: Int = MAX_MESSAGES_PER_THREAD_DRILLDOWN
    ): List<SmsMessageEntry> = smsCoordinator.querySmsThreadMessages(threadId, limit)

    fun querySmsConversations(
        maxThreads: Int = Int.MAX_VALUE,
        maxMessagesPerThread: Int = MAX_MESSAGES_PER_THREAD
    ): List<SmsThreadSummary> = smsCoordinator.querySmsConversations(maxThreads, maxMessagesPerThread)

    fun syncSmsThreadsToPeers(
        incomingOtp: OtpMessagePayload? = null,
        sinceTimestampMs: Long = 0L,
        pageOffset: Int = 0,
        pageSize: Int = adaptivePageSize()
    ): List<SmsThreadSummary> = smsCoordinator.syncSmsThreadsToPeers(incomingOtp, sinceTimestampMs, pageOffset, pageSize)

    fun onIncomingSmsCaptured(
        sender: String,
        body: String,
        timestampMs: Long = System.currentTimeMillis()
    ): OtpMessagePayload? = smsCoordinator.onIncomingSmsCaptured(sender, body, timestampMs)

    fun onRemoteSmsSyncReceived(packet: ControlPacket.SmsSyncPacket, fallbackPeerId: String = "") =
        smsCoordinator.onRemoteSmsSyncReceived(packet, fallbackPeerId)

    fun sendReplyFromSecondary(
        recipient: String,
        body: String,
        threadId: Long? = null,
        simSlotIndex: Int = -1
    ): Boolean = smsCoordinator.sendReplyFromSecondary(recipient, body, threadId, simSlotIndex)

    fun sendOrDispatchSms(
        recipient: String,
        body: String,
        threadId: Long? = null,
        simSlotIndex: Int = -1,
        isHubRole: Boolean = false
    ): Boolean = smsCoordinator.sendOrDispatchSms(recipient, body, threadId, simSlotIndex, isHubRole)

    fun handleIncomingSendSmsCommand(command: ControlPacket.SendSmsCommand): Boolean =
        smsCoordinator.handleIncomingSendSmsCommand(command)

    fun onRemoteSmsDeliveryUpdateReceived(
        packet: ControlPacket.SmsDeliveryUpdatePacket,
        fallbackPeerId: String = ""
    ) = smsCoordinator.onRemoteSmsDeliveryUpdateReceived(packet, fallbackPeerId)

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
                    syncCallHistoryToPeers(request.sinceTimestampMs, pageOffset, pageSize)
                DataSyncScope.SMS_THREADS ->
                    syncSmsThreadsToPeers(sinceTimestampMs = request.sinceTimestampMs, pageOffset = pageOffset, pageSize = pageSize)
                DataSyncScope.GET_THREAD_MESSAGES -> {
                    val targetTid = request.threadId
                        ?: _state.value.activeThreadId
                        ?: querySmsConversations(maxThreads = 5, maxMessagesPerThread = 2).firstOrNull()?.threadId
                    if (targetTid != null) {
                        loadOrRequestThreadMessages(targetTid, isHubRole = true, requestRemoteIfNeeded = false)
                    }
                }
                DataSyncScope.ALL -> {
                    syncContactsToPeers(pageOffset = pageOffset, pageSize = pageSize)
                    syncCallHistoryToPeers(request.sinceTimestampMs, pageOffset, pageSize)
                    syncSmsThreadsToPeers(sinceTimestampMs = request.sinceTimestampMs, pageOffset = pageOffset, pageSize = pageSize)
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
    ) = cacheStore.recordSentSms(
        recipient, body, threadId, requestId, timestampMs,
        simSlotIndex, deliveryState, sentTimestampMs, deliveredTimestampMs
    )

    fun mergeSentSmsCacheIntoThreadMessages(
        threadId: Long,
        providerMessages: List<SmsMessageEntry>,
        threadAddress: String? = null
    ): List<SmsMessageEntry> =
        cacheStore.mergeIntoThreadMessages(threadId, providerMessages, threadAddress)

    fun mergeSentSmsCacheIntoThreads(providerThreads: List<SmsThreadSummary>): List<SmsThreadSummary> =
        cacheStore.mergeIntoThreads(providerThreads)

    fun clearPeerCache(peerId: String) {
        val cleanId = peerId.trim()
        if (!cacheStore.clearPeerCache(cleanId)) return
        if (_state.value.activePeerId.equals(cleanId, ignoreCase = true)) {
            _state.value = PersonalDataUiState(
                isSmsSyncEnabled = _state.value.isSmsSyncEnabled,
                selectedSimSlotIndex = _state.value.selectedSimSlotIndex
            )
        }
    }

    fun postHighPriorityOtpNotification(otp: OtpMessagePayload) =
        notificationMirrorCoordinator.postHighPriorityOtpNotification(otp)

    fun postIncomingRemoteSmsNotification(
        senderDisplayName: String,
        senderNumber: String,
        body: String,
        timestampMs: Long
    ) = notificationMirrorCoordinator.postIncomingRemoteSmsNotification(
        senderDisplayName, senderNumber, body, timestampMs
    )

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

    private fun hasPermission(permission: String): Boolean {
        return runCatching {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    companion object {
        const val OTP_CHANNEL_ID = "bridge_otp_high_channel"
        const val OTP_NOTIFICATION_ID = 7100
        const val REMOTE_SMS_NOTIFICATION_BASE_ID = 7500
        private const val PREFS_PERSONAL_DATA_CACHE = "bridge_personal_data_cache"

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
