package com.omni.bridge.telephony

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.omni.bridge.MmsPartAttachment
import com.omni.bridge.SmsMessageEntry
import com.omni.bridge.SmsThreadSummary
import com.omni.bridge.security.ResourceKind
import com.omni.bridge.security.ResourceTokenSealer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID

/**
 * Unified SMS + MMS conversation reader and multipart SMS sender
 * adapted for both Android 9+ (SDK 28..35) and Android 8 (SDK 26..27).
 * Seals all MMS media part URIs using XChaCha20-Poly1305 ResourceTokenSealer.
 */
class OmniSmsMmsEngine(
    private val context: Context
) {
    companion object {
        private const val TAG = "OmniSmsMmsEngine"
        private const val ACTION_MULTIPART_SMS_SENT = "com.omni.bridge.ACTION_MULTIPART_SMS_SENT"
        private const val ACTION_MULTIPART_SMS_DELIVERED = "com.omni.bridge.ACTION_MULTIPART_SMS_DELIVERED"
    }

    private data class ThreadedMessage(
        val threadId: Long,
        val entry: SmsMessageEntry
    )

    fun hasReadSmsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasSendSmsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Reads unified SMS + MMS messages for a specific threadId (chronological oldest-to-newest).
     */
    fun loadThreadMessages(
        threadId: Long,
        limit: Int = 200,
        sessionSecret: String = ResourceTokenSealer.runtimeFallbackSecretToken
    ): List<SmsMessageEntry> {
        if (!hasReadSmsPermission()) return emptyList()
        val sms = querySmsMessages(
            maxMessages = limit,
            selection = "${Telephony.Sms.THREAD_ID} = ?",
            selectionArgs = arrayOf(threadId.toString())
        ).map { it.entry }

        val mms = queryMmsMessages(
            maxMessages = (limit / 3).coerceAtLeast(25),
            sessionSecret = sessionSecret,
            selection = "${Telephony.Mms.THREAD_ID} = ?",
            selectionArgs = arrayOf(threadId.toString())
        ).map { it.entry }

        return (sms + mms)
            .sortedBy { it.timestampMs }
            .takeLast(limit)
    }

    /**
     * Reads unified SMS + MMS threads and recent messages, resolving contacts and MMS attachments.
     * Supports both Android 9+ and Android 8.0/8.1 (SDK 26..35).
     */
    fun loadThreadsAndMessages(
        maxMessages: Int = 360,
        maxMessagesPerThread: Int = 30,
        sessionSecret: String = ResourceTokenSealer.runtimeFallbackSecretToken,
        resolveContactName: (String) -> String?
    ): Pair<List<SmsThreadSummary>, Map<Long, List<SmsMessageEntry>>> {
        if (!hasReadSmsPermission()) return emptyList<SmsThreadSummary>() to emptyMap()

        val smsMessages = querySmsMessages(maxMessages = maxMessages)
        val mmsMessages = queryMmsMessages(
            maxMessages = (maxMessages / 4).coerceAtLeast(35),
            sessionSecret = sessionSecret
        )

        val combined = (smsMessages + mmsMessages)
            .sortedByDescending { it.entry.timestampMs }
            .take(maxMessages)

        val threadMap = LinkedHashMap<Long, MutableList<SmsMessageEntry>>()
        for (item in combined) {
            threadMap.getOrPut(item.threadId) { mutableListOf() }.add(item.entry)
        }

        val messagesByThread = LinkedHashMap<Long, List<SmsMessageEntry>>()
        val summaries = threadMap.map { (threadId, newestFirstList) ->
            val latest = newestFirstList.first()
            val chronological = newestFirstList.take(maxMessagesPerThread).asReversed()
            messagesByThread[threadId] = chronological
            val unreadCount = newestFirstList.count { !it.isOutgoing && !it.isRead }
            val hasMms = newestFirstList.any { it.isMms }
            val previewSnippet = when {
                latest.body.isNotBlank() -> latest.body
                latest.mmsAttachments.isNotEmpty() -> "[MMS: ${latest.mmsAttachments.first().contentType}]"
                latest.isMms -> "[MMS Multimedia Message]"
                else -> ""
            }
            SmsThreadSummary(
                threadId = threadId,
                address = latest.sender,
                contactName = resolveContactName(latest.sender),
                snippet = previewSnippet,
                lastTimestampMs = latest.timestampMs,
                unreadCount = unreadCount,
                recentMessages = chronological,
                hasMms = hasMms
            )
        }.sortedByDescending { it.lastTimestampMs }

        return summaries to messagesByThread
    }

    private fun querySmsMessages(
        maxMessages: Int,
        selection: String? = null,
        selectionArgs: Array<String>? = null
    ): List<ThreadedMessage> {
        val list = mutableListOf<ThreadedMessage>()
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.DATE_SENT,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.STATUS
        )
        runCatching {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Telephony.Sms._ID)
                val threadIdx = cursor.getColumnIndex(Telephony.Sms.THREAD_ID)
                val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
                val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
                val dateSentIdx = cursor.getColumnIndex(Telephony.Sms.DATE_SENT)
                val typeIdx = cursor.getColumnIndex(Telephony.Sms.TYPE)
                val readIdx = cursor.getColumnIndex(Telephony.Sms.READ)
                val statusIdx = cursor.getColumnIndex(Telephony.Sms.STATUS)

                var count = 0
                while (cursor.moveToNext() && count < maxMessages) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else count.toLong()
                    val threadId = if (threadIdx >= 0) cursor.getLong(threadIdx) else 0L
                    val address = (if (addrIdx >= 0) cursor.getString(addrIdx) else null)?.ifBlank { "Unknown" } ?: "Unknown"
                    val body = (if (bodyIdx >= 0) cursor.getString(bodyIdx) else null) ?: ""
                    val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    val rawDateSent = if (dateSentIdx >= 0) cursor.getLong(dateSentIdx) else 0L
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else Telephony.Sms.MESSAGE_TYPE_INBOX
                    val isRead = if (readIdx >= 0) cursor.getInt(readIdx) != 0 else true
                    val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else Telephony.Sms.STATUS_NONE
                    val isOutgoing = (type == Telephony.Sms.MESSAGE_TYPE_SENT || type == Telephony.Sms.MESSAGE_TYPE_OUTBOX)
                    val sentTs = when {
                        rawDateSent > 0L -> rawDateSent
                        isOutgoing -> date
                        else -> date
                    }
                    val deliveredTs = when {
                        isOutgoing && status == Telephony.Sms.STATUS_COMPLETE -> date
                        !isOutgoing -> date
                        else -> 0L
                    }
                    val resolvedDeliveryState = when {
                        type == Telephony.Sms.MESSAGE_TYPE_FAILED -> "FAILED"
                        type == Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "SENDING"
                        isOutgoing && status == Telephony.Sms.STATUS_COMPLETE -> "DELIVERED"
                        isOutgoing -> "SENT"
                        else -> "RECEIVED"
                    }

                    list.add(
                        ThreadedMessage(
                            threadId = threadId,
                            entry = SmsMessageEntry(
                                messageId = id,
                                sender = address,
                                body = body,
                                timestampMs = date,
                                isOutgoing = isOutgoing,
                                isRead = isRead,
                                isMms = false,
                                deliveryState = resolvedDeliveryState,
                                sentTimestampMs = sentTs,
                                deliveredTimestampMs = deliveredTs
                            )
                        )
                    )
                    count++
                }
            }
        }.onFailure {
            Log.w(TAG, "querySmsMessages error: ${it.message}")
        }
        return list
    }

    /**
     * Reads MMS messages from content://mms, resolves sender/recipient address from content://mms/{id}/addr,
     * and reads text + media attachments from content://mms/part with sealed resource tokens.
     */
    private fun queryMmsMessages(
        maxMessages: Int,
        sessionSecret: String,
        selection: String? = null,
        selectionArgs: Array<String>? = null
    ): List<ThreadedMessage> {
        val list = mutableListOf<ThreadedMessage>()
        val projection = arrayOf(
            Telephony.Mms._ID,
            Telephony.Mms.THREAD_ID,
            Telephony.Mms.DATE,
            Telephony.Mms.MESSAGE_BOX,
            Telephony.Mms.READ,
            Telephony.Mms.SUBJECT
        )
        runCatching {
            context.contentResolver.query(
                Telephony.Mms.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${Telephony.Mms.DATE} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Telephony.Mms._ID)
                val threadIdx = cursor.getColumnIndex(Telephony.Mms.THREAD_ID)
                val dateIdx = cursor.getColumnIndex(Telephony.Mms.DATE)
                val boxIdx = cursor.getColumnIndex(Telephony.Mms.MESSAGE_BOX)
                val readIdx = cursor.getColumnIndex(Telephony.Mms.READ)
                val subjIdx = cursor.getColumnIndex(Telephony.Mms.SUBJECT)

                var count = 0
                while (cursor.moveToNext() && count < maxMessages) {
                    val mmsId = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val threadId = if (threadIdx >= 0) cursor.getLong(threadIdx) else 0L
                    // MMS date is stored in seconds on Android; convert to epoch millis if < 10^11
                    val rawDate = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    val timestampMs = if (rawDate in 1..99_999_999_999L) rawDate * 1000L else rawDate
                    val msgBox = if (boxIdx >= 0) cursor.getInt(boxIdx) else Telephony.Mms.MESSAGE_BOX_INBOX
                    val isRead = if (readIdx >= 0) cursor.getInt(readIdx) == 1 else true
                    val subject = if (subjIdx >= 0) cursor.getString(subjIdx) else null

                    val isOutgoing = (msgBox == Telephony.Mms.MESSAGE_BOX_SENT || msgBox == Telephony.Mms.MESSAGE_BOX_OUTBOX)
                    val address = queryMmsAddress(mmsId, isOutgoing)
                    val (textBody, attachments) = queryMmsParts(mmsId, sessionSecret)
                    val combinedBody = buildString {
                        if (!subject.isNullOrBlank()) append(subject).append("\n")
                        if (textBody.isNotBlank()) append(textBody)
                    }.trim()

                    list.add(
                        ThreadedMessage(
                            threadId = threadId,
                            entry = SmsMessageEntry(
                                messageId = (mmsId or (1L shl 52)),
                                sender = address,
                                body = combinedBody,
                                timestampMs = timestampMs,
                                isOutgoing = isOutgoing,
                                isRead = isRead,
                                isMms = true,
                                mmsSubject = subject,
                                mmsAttachments = attachments
                            )
                        )
                    )
                    count++
                }
            }
        }.onFailure {
            Log.w(TAG, "queryMmsMessages error: ${it.message}")
        }
        return list
    }

    private fun queryMmsAddress(mmsId: Long, isOutgoing: Boolean): String {
        val addrUri = Uri.parse("content://mms/$mmsId/addr")
        var fallbackAddr = "Unknown"
        // PDU Address types: 137 = FROM, 151 = TO
        val preferredType = if (isOutgoing) 151 else 137
        runCatching {
            context.contentResolver.query(
                addrUri,
                arrayOf("address", "type"),
                null,
                null,
                null
            )?.use { cursor ->
                val addrIdx = cursor.getColumnIndex("address")
                val typeIdx = cursor.getColumnIndex("type")
                while (cursor.moveToNext()) {
                    val addr = (if (addrIdx >= 0) cursor.getString(addrIdx) else null)?.trim() ?: continue
                    if (addr.isBlank() || addr.equals("insert-address-token", ignoreCase = true)) continue
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else 0
                    if (type == preferredType) return addr
                    fallbackAddr = addr
                }
            }
        }
        return fallbackAddr
    }

    private fun queryMmsParts(
        mmsId: Long,
        sessionSecret: String
    ): Pair<String, List<MmsPartAttachment>> {
        val partUri = Uri.parse("content://mms/part")
        val textBuilder = StringBuilder()
        val attachments = mutableListOf<MmsPartAttachment>()
        runCatching {
            context.contentResolver.query(
                partUri,
                arrayOf("_id", "ct", "name", "fn", "_data", "text"),
                "mid = ?",
                arrayOf(mmsId.toString()),
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex("_id")
                val ctIdx = cursor.getColumnIndex("ct")
                val nameIdx = cursor.getColumnIndex("name")
                val fnIdx = cursor.getColumnIndex("fn")
                val dataIdx = cursor.getColumnIndex("_data")
                val textIdx = cursor.getColumnIndex("text")

                while (cursor.moveToNext()) {
                    val partId = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val contentType = (if (ctIdx >= 0) cursor.getString(ctIdx) else null) ?: continue
                    if (contentType.equals("application/smil", ignoreCase = true)) continue

                    if (contentType.equals("text/plain", ignoreCase = true)) {
                        val dataPath = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                        val inlineText = if (!dataPath.isNullOrEmpty()) {
                            readMmsTextPart(partId)
                        } else {
                            if (textIdx >= 0) cursor.getString(textIdx) ?: "" else ""
                        }
                        if (inlineText.isNotBlank()) {
                            if (textBuilder.isNotEmpty()) textBuilder.append("\n")
                            textBuilder.append(inlineText)
                        }
                    } else if (
                        contentType.startsWith("image/") ||
                        contentType.startsWith("video/") ||
                        contentType.startsWith("audio/") ||
                        contentType.startsWith("application/")
                    ) {
                        val fileName = (if (fnIdx >= 0) cursor.getString(fnIdx) else null)
                            ?: (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                            ?: "mms_part_$partId"
                        val contentUriString = "content://mms/part/$partId"
                        val sealedToken = ResourceTokenSealer.sealResource(
                            sessionSecret = sessionSecret,
                            kind = ResourceKind.MMS_PART,
                            targetPathOrUri = contentUriString,
                            mimeType = contentType
                        )
                        attachments.add(
                            MmsPartAttachment(
                                partId = partId,
                                contentType = contentType,
                                fileName = fileName,
                                sealedResourceToken = sealedToken
                            )
                        )
                    }
                }
            }
        }
        return textBuilder.toString() to attachments
    }

    private fun readMmsTextPart(partId: Long): String {
        val partUri = Uri.parse("content://mms/part/$partId")
        return runCatching {
            context.contentResolver.openInputStream(partUri)?.use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
            } ?: ""
        }.getOrDefault("")
    }

    /**
     * Resolves SDK-appropriate SmsManager for Android 8.0..15 (SDK 26..35) with dual-SIM subId support.
     */
    @Suppress("DEPRECATION")
    fun resolveSmsManager(subId: Int): SmsManager {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java) ?: SmsManager.getDefault()
            if (subId >= 0) base.createForSubscriptionId(subId) else base
        } else {
            if (subId >= 0) {
                runCatching { SmsManager.getSmsManagerForSubscriptionId(subId) }
                    .getOrDefault(SmsManager.getDefault())
            } else {
                SmsManager.getDefault()
            }
        }
    }

    /**
     * Multipart SMS sender with per-part PendingIntent tracking and optional delivery wait.
     * Works seamlessly across Android 8.0 (SDK 26) through Android 15 (SDK 35).
     */
    suspend fun sendMultipartSmsAwait(
        address: String,
        body: String,
        subId: Int = -1,
        timeoutMs: Long = 10_000L,
        onDelivered: ((Long) -> Unit)? = null
    ): Boolean {
        if (!hasSendSmsPermission() || address.isBlank() || body.isBlank()) return false

        return runCatching {
            val smsManager = resolveSmsManager(subId)
            val parts = smsManager.divideMessage(body) ?: arrayListOf(body)
            val totalParts = parts.size.coerceAtLeast(1)
            val batchId = UUID.randomUUID().toString()
            val completion = CompletableDeferred<Boolean>()
            var remainingParts = totalParts
            var allSucceeded = true
            var remainingDeliveredParts = totalParts

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.getStringExtra("batch_id") != batchId) return
                    when (intent.action) {
                        ACTION_MULTIPART_SMS_SENT -> {
                            synchronized(this) {
                                if (resultCode != Activity.RESULT_OK) {
                                    allSucceeded = false
                                }
                                remainingParts--
                                if (remainingParts <= 0 && !completion.isCompleted) {
                                    completion.complete(allSucceeded)
                                }
                            }
                        }
                        ACTION_MULTIPART_SMS_DELIVERED -> {
                            synchronized(this) {
                                if (resultCode == Activity.RESULT_OK) {
                                    remainingDeliveredParts--
                                    if (remainingDeliveredParts <= 0) {
                                        onDelivered?.invoke(System.currentTimeMillis())
                                        runCatching { context.unregisterReceiver(this) }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val filter = IntentFilter().apply {
                addAction(ACTION_MULTIPART_SMS_SENT)
                if (onDelivered != null) {
                    addAction(ACTION_MULTIPART_SMS_DELIVERED)
                }
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )

            try {
                val sentIntents = ArrayList<PendingIntent>(totalParts)
                val deliveryIntents = ArrayList<PendingIntent>(totalParts)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                for (index in 0 until totalParts) {
                    val sentIntent = Intent(ACTION_MULTIPART_SMS_SENT).apply {
                        setPackage(context.packageName)
                        putExtra("batch_id", batchId)
                        putExtra("part_index", index)
                    }
                    sentIntents.add(
                        PendingIntent.getBroadcast(
                            context,
                            (batchId.hashCode() + index) and 0x7FFFFFFF,
                            sentIntent,
                            flags
                        )
                    )
                    if (onDelivered != null) {
                        val deliveredIntent = Intent(ACTION_MULTIPART_SMS_DELIVERED).apply {
                            setPackage(context.packageName)
                            putExtra("batch_id", batchId)
                            putExtra("part_index", index)
                        }
                        deliveryIntents.add(
                            PendingIntent.getBroadcast(
                                context,
                                (batchId.hashCode() + 1000 + index) and 0x7FFFFFFF,
                                deliveredIntent,
                                flags
                            )
                        )
                    }
                }

                if (totalParts > 1) {
                    smsManager.sendMultipartTextMessage(
                        address,
                        null,
                        parts,
                        sentIntents,
                        if (onDelivered != null) deliveryIntents else null
                    )
                } else {
                    smsManager.sendTextMessage(
                        address,
                        null,
                        body,
                        sentIntents.firstOrNull(),
                        if (onDelivered != null) deliveryIntents.firstOrNull() else null
                    )
                }

                withTimeoutOrNull(timeoutMs) { completion.await() } ?: false
            } finally {
                runCatching { context.unregisterReceiver(receiver) }
            }
        }.onFailure {
            Log.e(TAG, "sendMultipartSmsAwait error: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * Non-suspending fire-and-track multipart SMS send for immediate caller paths.
     */
    fun sendMultipartSmsImmediate(address: String, body: String, subId: Int = -1): Boolean {
        if (!hasSendSmsPermission() || address.isBlank() || body.isBlank()) return false
        return runCatching {
            val smsManager = resolveSmsManager(subId)
            val parts = smsManager.divideMessage(body)
            if (parts != null && parts.size > 1) {
                smsManager.sendMultipartTextMessage(address, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(address, null, body, null, null)
            }
            true
        }.onFailure {
            Log.e(TAG, "sendMultipartSmsImmediate failed: ${it.message}")
        }.getOrDefault(false)
    }
}
