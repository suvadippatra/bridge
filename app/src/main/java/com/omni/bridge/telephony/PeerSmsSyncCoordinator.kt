package com.omni.bridge.telephony

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import com.omni.bridge.ControlPacket
import com.omni.bridge.OtpMessagePayload
import com.omni.bridge.PeerPersonalDataSnapshot
import com.omni.bridge.PersonalDataSyncManager
import com.omni.bridge.PersonalDataUiState
import com.omni.bridge.SmsMessageEntry
import com.omni.bridge.SmsThreadSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Coordinates two-way SMS thread synchronization, drill-down thread history loading,
 * live incoming SMS/OTP capture, Dual-SIM outgoing SMS dispatch, and delivery receipt tracking.
 *
 * Delegates all underlying SMS/MMS provider queries unchanged to [OmniSmsMmsEngine].
 */
class PeerSmsSyncCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<PersonalDataUiState>,
    private val cacheStore: PeerSentSmsCacheStore,
    private val omniSmsMmsEngine: OmniSmsMmsEngine,
    private val notificationMirrorCoordinator: PeerNotificationMirrorCoordinator,
    private val localDeviceIdProvider: () -> String,
    private val autoCopyOtpProvider: () -> Boolean,
    private val isBluetoothOnlyProvider: () -> Boolean,
    private val smsSyncEnabledProvider: () -> Boolean,
    private val adaptivePageSizeProvider: () -> Int,
    private val lookupContactName: (String) -> String?,
    private val requestDataSyncFromHost: (
        requestContacts: Boolean,
        requestCallLogs: Boolean,
        requestSms: Boolean,
        threadId: Long?,
        address: String?
    ) -> Boolean,
    private val onIncomingSmsForVoiceAnnouncement: (senderDisplayName: String, body: String, timestampMs: Long) -> Unit,
    private val onSendPacket: (ControlPacket) -> Boolean
) {
    @Volatile
    private var lastNotifiedRemoteSmsKey: String = ""

    fun loadOrRequestThreadMessages(
        threadId: Long,
        address: String? = null,
        isHubRole: Boolean = true,
        requestRemoteIfNeeded: Boolean = true
    ): List<SmsMessageEntry> {
        val cached = stateFlow.value.threadMessagesByThreadId[threadId]
            ?: stateFlow.value.smsThreads.firstOrNull { it.threadId == threadId }?.recentMessages
            ?: emptyList()

        val isBtOnly = isBluetoothOnlyProvider()
        val messageLimit = if (isBtOnly) 35 else PersonalDataSyncManager.MAX_MESSAGES_PER_THREAD_DRILLDOWN
        var effectiveThreadId = threadId
        var localMessages = if (isHubRole && hasPermission(Manifest.permission.READ_SMS)) {
            querySmsThreadMessages(threadId = threadId, limit = messageLimit)
        } else {
            emptyList()
        }

        if (localMessages.isEmpty() && isHubRole && !address.isNullOrBlank() && hasPermission(Manifest.permission.READ_SMS)) {
            val normAddr = PersonalDataSyncManager.normalizePhone(address).takeLast(10)
            if (normAddr.isNotEmpty()) {
                val matchedThread = querySmsConversations(maxThreads = 100, maxMessagesPerThread = 5)
                    .firstOrNull { PersonalDataSyncManager.normalizePhone(it.address).takeLast(10) == normAddr }
                if (matchedThread != null) {
                    effectiveThreadId = matchedThread.threadId
                    localMessages = querySmsThreadMessages(threadId = matchedThread.threadId, limit = messageLimit)
                }
            }
        }

        val resolvedMessages = if (localMessages.isNotEmpty()) localMessages else cached
        val updatedMap = if (resolvedMessages.isNotEmpty()) {
            stateFlow.value.threadMessagesByThreadId + (threadId to resolvedMessages)
        } else {
            stateFlow.value.threadMessagesByThreadId
        }
        stateFlow.value = stateFlow.value.copy(
            activeThreadId = threadId,
            activeThreadMessages = resolvedMessages,
            threadMessagesByThreadId = updatedMap
        )

        if (requestRemoteIfNeeded) {
            requestDataSyncFromHost(false, false, true, threadId, address)
        }

        if (localMessages.isNotEmpty()) {
            val singleThreadSummary = stateFlow.value.smsThreads
                .firstOrNull { it.threadId == effectiveThreadId || it.threadId == threadId }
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

    fun querySmsThreadMessages(
        threadId: Long,
        limit: Int = PersonalDataSyncManager.MAX_MESSAGES_PER_THREAD_DRILLDOWN
    ): List<SmsMessageEntry> {
        if (!hasPermission(Manifest.permission.READ_SMS)) return emptyList()
        val unified = omniSmsMmsEngine.loadThreadMessages(
            threadId = threadId,
            limit = limit
        )
        return cacheStore.mergeIntoThreadMessages(
            threadId = threadId,
            providerMessages = unified
        )
    }

    fun querySmsConversations(
        maxThreads: Int = Int.MAX_VALUE,
        maxMessagesPerThread: Int = PersonalDataSyncManager.MAX_MESSAGES_PER_THREAD
    ): List<SmsThreadSummary> {
        if (!hasPermission(Manifest.permission.READ_SMS)) {
            return cacheStore.mergeIntoThreads(emptyList())
        }
        val (threads, _) = omniSmsMmsEngine.loadThreadsAndMessages(
            maxMessages = PersonalDataSyncManager.MAX_SMS_ROWS_SCAN,
            maxMessagesPerThread = maxMessagesPerThread,
            resolveContactName = { addr -> lookupContactName(addr) }
        )
        return cacheStore.mergeIntoThreads(threads.take(maxThreads))
    }

    fun syncSmsThreadsToPeers(
        incomingOtp: OtpMessagePayload? = null,
        sinceTimestampMs: Long = 0L,
        pageOffset: Int = 0,
        pageSize: Int = adaptivePageSizeProvider()
    ): List<SmsThreadSummary> {
        val isBtOnly = isBluetoothOnlyProvider()
        val effectivePageSize = if (isBtOnly) pageSize.coerceIn(1, 20) else pageSize.coerceAtLeast(1)
        val inlineMessagesCap = if (isBtOnly) 4 else PersonalDataSyncManager.MAX_MESSAGES_PER_THREAD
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
        val activeTid = stateFlow.value.activeThreadId ?: page.firstOrNull()?.threadId
        val activeLimit = if (isBtOnly) 25 else PersonalDataSyncManager.MAX_MESSAGES_PER_THREAD_DRILLDOWN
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
            safeOffset > 0 -> (stateFlow.value.smsThreads + page).distinctBy { it.threadId }
            sinceTimestampMs > 0L -> (page + stateFlow.value.smsThreads)
                .distinctBy { it.threadId }
                .sortedByDescending { it.lastTimestampMs }
            else -> page
        }
        val updatedThreadMap = if (activeTid != null && activeMessages.isNotEmpty()) {
            stateFlow.value.threadMessagesByThreadId + (activeTid to activeMessages)
        } else {
            stateFlow.value.threadMessagesByThreadId
        }
        stateFlow.value = stateFlow.value.copy(
            smsThreads = mergedThreads,
            hasMoreSmsThreads = hasMore,
            activeThreadId = activeTid,
            activeThreadMessages = activeMessages,
            threadMessagesByThreadId = updatedThreadMap,
            latestOtp = incomingOtp ?: stateFlow.value.latestOtp,
            lastSmsSyncMs = now,
            lastStatusNote = if (incomingOtp != null) {
                "OTP ${incomingOtp.code} forwarded from ${incomingOtp.sender}"
            } else if (sent) {
                "Synced ${page.size} SMS threads to peer(s)"
            } else {
                "Loaded ${mergedThreads.size} local SMS threads"
            }
        )
        cacheStore.persistPeerSnapshot(stateFlow.value)
        return mergedThreads
    }

    fun onIncomingSmsCaptured(
        sender: String,
        body: String,
        timestampMs: Long = System.currentTimeMillis()
    ): OtpMessagePayload? {
        if (!smsSyncEnabledProvider()) return null
        val otpCode = PersonalDataSyncManager.extractOtpCode(body)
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
        val normSender = PersonalDataSyncManager.normalizePhone(sender)
        val existingIdx = currentThreads.indexOfFirst {
            normSender.isNotEmpty() &&
                PersonalDataSyncManager.normalizePhone(it.address).endsWith(normSender.takeLast(10))
        }
        if (existingIdx >= 0) {
            val existing = currentThreads[existingIdx]
            currentThreads[existingIdx] = existing.copy(
                snippet = body,
                lastTimestampMs = timestampMs,
                unreadCount = existing.unreadCount + 1,
                recentMessages = (existing.recentMessages + syntheticEntry)
                    .takeLast(PersonalDataSyncManager.MAX_MESSAGES_PER_THREAD)
            )
        } else {
            currentThreads.add(
                0,
                SmsThreadSummary(
                    threadId = timestampMs,
                    address = sender,
                    contactName = lookupContactName(sender),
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
        onSendPacket(
            ControlPacket.SmsSyncPacket(
                threads = wireThreads,
                incomingOtp = otpPayload,
                sourceDeviceId = localDeviceIdProvider()
            )
        )

        val updatedRecentOtps = if (otpPayload != null) {
            (listOf(otpPayload) + stateFlow.value.recentOtps)
                .distinctBy { "${it.code}_${it.receivedAtMs}" }
                .take(10)
        } else {
            stateFlow.value.recentOtps
        }

        stateFlow.value = stateFlow.value.copy(
            smsThreads = currentThreads,
            latestOtp = otpPayload ?: stateFlow.value.latestOtp,
            recentOtps = updatedRecentOtps,
            lastSmsSyncMs = timestampMs,
            lastStatusNote = if (otpPayload != null) {
                "Live OTP ${otpPayload.code} from $sender pushed to Secondary device"
            } else {
                "Incoming SMS from $sender synced"
            }
        )
        val resolvedSenderName = lookupContactName(sender) ?: sender
        onIncomingSmsForVoiceAnnouncement(resolvedSenderName, body, timestampMs)
        return otpPayload
    }

    fun onRemoteSmsSyncReceived(packet: ControlPacket.SmsSyncPacket, fallbackPeerId: String = "") {
        if (!smsSyncEnabledProvider()) return
        val sourceId = packet.sourceDeviceId.ifBlank { fallbackPeerId }.trim()
        val otp = packet.incomingOtp
        val updatedOtps = if (otp != null) {
            (listOf(otp) + stateFlow.value.recentOtps)
                .distinctBy { "${it.code}_${it.receivedAtMs}" }
                .take(10)
        } else {
            stateFlow.value.recentOtps
        }

        val baseThreads = if (
            sourceId.isNotEmpty() &&
            stateFlow.value.activePeerId.isNotEmpty() &&
            sourceId != stateFlow.value.activePeerId
        ) {
            cacheStore.perPeerSnapshots[sourceId]?.smsThreads.orEmpty()
        } else {
            stateFlow.value.smsThreads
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
        val updatedThreadMap = stateFlow.value.threadMessagesByThreadId.toMutableMap()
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
            ?: stateFlow.value.activeThreadId
            ?: incomingThreads.firstOrNull()?.threadId
        val resolvedActiveMessages = when {
            packet.threadId != null && packet.threadMessages.isNotEmpty() -> packet.threadMessages
            resolvedActiveThreadId != null -> updatedThreadMap[resolvedActiveThreadId]
                ?: incomingThreads.firstOrNull { it.threadId == resolvedActiveThreadId }?.recentMessages
                ?: emptyList()
            else -> emptyList()
        }

        val now = System.currentTimeMillis()
        val canonicalPeerId = sourceId.ifBlank { stateFlow.value.activePeerId }.trim()
        if (canonicalPeerId.isNotEmpty()) {
            val prev = cacheStore.perPeerSnapshots[canonicalPeerId] ?: PeerPersonalDataSnapshot()
            cacheStore.perPeerSnapshots[canonicalPeerId] = prev.copy(smsThreads = incomingThreads, lastSmsSyncMs = now)
        }

        stateFlow.value = stateFlow.value.copy(
            activePeerId = canonicalPeerId,
            smsThreads = incomingThreads,
            hasMoreSmsThreads = packet.hasMore,
            activeThreadId = resolvedActiveThreadId,
            activeThreadMessages = resolvedActiveMessages,
            threadMessagesByThreadId = updatedThreadMap,
            latestOtp = otp ?: stateFlow.value.latestOtp,
            recentOtps = updatedOtps,
            lastSmsSyncMs = now,
            lastStatusNote = when {
                otp != null -> "OTP ${otp.code} received from ${otp.sender}"
                packet.threadId != null && packet.threadMessages.isNotEmpty() ->
                    "Loaded ${packet.threadMessages.size} messages for thread #${packet.threadId}"
                else -> "Received ${packet.threads.size} SMS conversations from SIM Host"
            }
        )
        cacheStore.persistPeerSnapshot(stateFlow.value)

        if (otp != null) {
            if (autoCopyOtpProvider()) {
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("OTP", otp.code))
                }
            }
            notificationMirrorCoordinator.postHighPriorityOtpNotification(otp)
        }

        if (packet.pageOffset == 0 && packet.threadId == null) {
            val newestThread = packet.threads.maxByOrNull { it.lastTimestampMs }
            val newestIncoming = newestThread?.recentMessages?.lastOrNull { !it.isOutgoing }
            if (newestThread != null && newestIncoming != null && (now - newestIncoming.timestampMs) <= 45_000L) {
                val senderLabel = newestThread.contactName?.takeIf { it.isNotBlank() } ?: newestThread.address
                val smsDedupeKey = "${newestThread.address}_${newestIncoming.timestampMs}_${newestIncoming.body.hashCode()}"
                if (otp == null && smsDedupeKey != lastNotifiedRemoteSmsKey) {
                    lastNotifiedRemoteSmsKey = smsDedupeKey
                    notificationMirrorCoordinator.postIncomingRemoteSmsNotification(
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
        val normClean = PersonalDataSyncManager.normalizePhone(cleanRecipient)
        val resolvedThreadId = threadId?.takeIf { it > 0L }
            ?: stateFlow.value.smsThreads.firstOrNull {
                PersonalDataSyncManager.normalizePhone(it.address).takeLast(10) == normClean.takeLast(10)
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
        val updatedActiveMessages = stateFlow.value.activeThreadMessages + optimisticMsg
        val updatedMap = stateFlow.value.threadMessagesByThreadId +
            (resolvedThreadId to ((stateFlow.value.threadMessagesByThreadId[resolvedThreadId].orEmpty()) + optimisticMsg))

        val existingThreads = stateFlow.value.smsThreads.toMutableList()
        val existingIdx = existingThreads.indexOfFirst {
            it.threadId == resolvedThreadId ||
                (PersonalDataSyncManager.normalizePhone(it.address).takeLast(10) == normClean.takeLast(10) && normClean.isNotEmpty())
        }
        if (existingIdx >= 0) {
            val prev = existingThreads[existingIdx]
            existingThreads[existingIdx] = prev.copy(
                snippet = cleanBody,
                lastTimestampMs = now,
                recentMessages = (prev.recentMessages + optimisticMsg)
                    .takeLast(PersonalDataSyncManager.MAX_MESSAGES_PER_THREAD)
            )
        } else {
            existingThreads.add(
                0,
                SmsThreadSummary(
                    threadId = resolvedThreadId,
                    address = cleanRecipient,
                    contactName = lookupContactName(cleanRecipient),
                    snippet = cleanBody,
                    lastTimestampMs = now,
                    unreadCount = 0,
                    recentMessages = listOf(optimisticMsg)
                )
            )
        }

        val simNote = if (simSlotIndex >= 0) " (SIM ${simSlotIndex + 1})" else ""
        stateFlow.value = stateFlow.value.copy(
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
            val normClean = PersonalDataSyncManager.normalizePhone(cleanRecipient)
            val resolvedThreadId = threadId?.takeIf { it > 0L }
                ?: stateFlow.value.smsThreads.firstOrNull {
                    PersonalDataSyncManager.normalizePhone(it.address).takeLast(10) == normClean.takeLast(10)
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
            val updatedActiveMessages = stateFlow.value.activeThreadMessages + optimisticMsg
            val updatedMap = stateFlow.value.threadMessagesByThreadId +
                (resolvedThreadId to ((stateFlow.value.threadMessagesByThreadId[resolvedThreadId].orEmpty()) + optimisticMsg))
            stateFlow.value = stateFlow.value.copy(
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
            stateFlow.value = stateFlow.value.copy(
                lastStatusNote = "Cannot send SMS to $recipient: SEND_SMS permission missing"
            )
            emitDeliveryUpdate(reqId, command.threadId ?: 0L, recipient, "FAILED", sendStartMs, 0L, command.simSlotIndex, simSlotLabel)
            return false
        }

        return runCatching {
            val resolvedSubId = resolveSubscriptionIdForSimSlot(command.simSlotIndex)
            val smsManager: SmsManager = omniSmsMmsEngine.resolveSmsManager(resolvedSubId)
            val parts = smsManager.divideMessage(body) ?: arrayListOf(body)
            val partCount = parts.size.coerceAtLeast(1)

            cacheStore.recordSentSms(
                recipient = recipient,
                body = body,
                threadId = command.threadId,
                requestId = reqId,
                timestampMs = sendStartMs,
                simSlotIndex = command.simSlotIndex,
                deliveryState = "SENDING",
                sentTimestampMs = sendStartMs,
                deliveredTimestampMs = 0L
            )

            val simLabel = if (command.simSlotIndex >= 0) " via SIM ${command.simSlotIndex + 1}" else ""
            stateFlow.value = stateFlow.value.copy(
                lastStatusNote = "Dispatching SMS to $recipient$simLabel ($partCount part(s))..."
            )
            scope.launch {
                val sentOk = omniSmsMmsEngine.sendMultipartSmsAwait(
                    address = recipient,
                    body = body,
                    subId = resolvedSubId,
                    onDelivered = { deliveredAtMs ->
                        cacheStore.updateSentSmsDelivery(
                            requestId = reqId,
                            deliveryState = "DELIVERED",
                            sentTimestampMs = sendStartMs,
                            deliveredTimestampMs = deliveredAtMs
                        )
                        emitDeliveryUpdate(
                            reqId, command.threadId ?: 0L, recipient, "DELIVERED",
                            sendStartMs, deliveredAtMs, command.simSlotIndex, simSlotLabel
                        )
                    }
                )
                val sentAtMs = System.currentTimeMillis()
                val newState = if (sentOk) "SENT" else "FAILED"
                cacheStore.updateSentSmsDelivery(
                    requestId = reqId,
                    deliveryState = newState,
                    sentTimestampMs = sentAtMs,
                    deliveredTimestampMs = 0L
                )
                emitDeliveryUpdate(
                    reqId, command.threadId ?: 0L, recipient, newState,
                    sentAtMs, 0L, command.simSlotIndex, simSlotLabel
                )
                stateFlow.value = stateFlow.value.copy(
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
            stateFlow.value = stateFlow.value.copy(lastStatusNote = "SMS send failed: ${e.message}")
            emitDeliveryUpdate(reqId, command.threadId ?: 0L, recipient, "FAILED", sendStartMs, 0L, command.simSlotIndex, simSlotLabel)
            false
        }
    }

    fun onRemoteSmsDeliveryUpdateReceived(
        packet: ControlPacket.SmsDeliveryUpdatePacket,
        fallbackPeerId: String = ""
    ) {
        val normRecipient = PersonalDataSyncManager.normalizePhone(packet.recipient).takeLast(10)
        fun updateList(messages: List<SmsMessageEntry>): List<SmsMessageEntry> {
            val targetIdx = messages.indexOfLast { msg ->
                msg.isOutgoing && (
                    packet.requestId.endsWith(msg.messageId.toString()) ||
                        abs(msg.timestampMs - packet.sentTimestampMs) <= 120_000L ||
                        (normRecipient.isNotEmpty() &&
                            PersonalDataSyncManager.normalizePhone(msg.sender).takeLast(10) == normRecipient)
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

        val updatedActive = updateList(stateFlow.value.activeThreadMessages)
        val updatedMap = stateFlow.value.threadMessagesByThreadId.mapValues { (_, list) -> updateList(list) }
        val updatedThreads = stateFlow.value.smsThreads.map { thread ->
            thread.copy(recentMessages = updateList(thread.recentMessages))
        }
        stateFlow.value = stateFlow.value.copy(
            smsThreads = updatedThreads,
            activeThreadMessages = updatedActive,
            threadMessagesByThreadId = updatedMap,
            lastStatusNote = "SMS to ${packet.recipient}: ${packet.deliveryState}"
        )
    }

    private fun emitDeliveryUpdate(
        requestId: String,
        threadId: Long,
        recipient: String,
        deliveryState: String,
        sentTimestampMs: Long,
        deliveredTimestampMs: Long,
        simSlotIndex: Int,
        simSlotLabel: String
    ) {
        val packet = ControlPacket.SmsDeliveryUpdatePacket(
            requestId = requestId,
            threadId = threadId,
            recipient = recipient,
            deliveryState = deliveryState,
            sentTimestampMs = sentTimestampMs,
            deliveredTimestampMs = deliveredTimestampMs,
            simSlotIndex = simSlotIndex,
            simSlotLabel = simSlotLabel,
            sourceDeviceId = localDeviceIdProvider()
        )
        onSendPacket(packet)
        onRemoteSmsDeliveryUpdateReceived(packet, localDeviceIdProvider())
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

    private fun hasPermission(permission: String): Boolean {
        return runCatching {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }
}
