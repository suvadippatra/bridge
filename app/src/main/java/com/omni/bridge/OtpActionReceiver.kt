package com.omni.bridge

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import com.omni.bridge.files.OfflineFileTransferQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Handles one-tap notification actions for OTPs, remote SMS replies/calls,
 * and Direct Chat & Media Hub clipboard/file actions.
 */
class OtpActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)

        when (action) {
            ACTION_COPY_OTP -> {
                val otpCode = intent.getStringExtra(EXTRA_OTP_CODE)?.takeIf { it.isNotBlank() } ?: return
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText("Bridge OTP", otpCode))
                if (notificationId != -1) {
                    context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
                }
                _lastCopiedOtp.value = otpCode
            }

            ACTION_COPY_TEXT -> {
                val text = intent.getStringExtra(EXTRA_COPY_TEXT)?.takeIf { it.isNotBlank() } ?: return
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText("Bridge Chat", text))
                if (notificationId != -1) {
                    context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
                }
            }

            ACTION_REPLY_SMS -> {
                val sender = intent.getStringExtra(EXTRA_SMS_SENDER)?.takeIf { it.isNotBlank() } ?: return
                val simSlotIndex = intent.getIntExtra(EXTRA_SMS_SIM_SLOT, -1)
                val replyText = androidx.core.app.RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_SMS_REPLY_TEXT)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                if (replyText.isNotEmpty()) {
                    HybridTransportService.activeRouter?.personalDataSyncManager?.sendReplyFromSecondary(
                        recipient = sender,
                        body = replyText,
                        simSlotIndex = simSlotIndex
                    )
                    if (notificationId != -1) {
                        context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
                    }
                }
            }

            ACTION_CALL_SMS_SENDER -> {
                val sender = intent.getStringExtra(EXTRA_SMS_SENDER)?.takeIf { it.isNotBlank() } ?: return
                HybridTransportService.activeRouter?.telecomBridge?.dialFromCompanion(rawNumber = sender)
                if (notificationId != -1) {
                    context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
                }
            }

            ACTION_SAVE_CHAT_TO_DOWNLOADS -> {
                val sourcePath = intent.getStringExtra(EXTRA_FILE_PATH)?.takeIf { it.isNotBlank() } ?: return
                val fileName = intent.getStringExtra(EXTRA_FILE_NAME)?.takeIf { it.isNotBlank() }
                    ?: File(sourcePath).name
                runCatching {
                    val src = File(sourcePath)
                    if (src.exists()) {
                        val dlDir = RemoteFileAndStreamServer.defaultDownloadsDirectory(context)
                        if (!dlDir.exists()) dlDir.mkdirs()
                        val dst = File(dlDir, OfflineFileTransferQueue.sanitizeFileName(fileName))
                        if (src.absolutePath != dst.absolutePath) {
                            src.copyTo(dst, overwrite = true)
                        }
                        MediaScannerConnection.scanFile(context, arrayOf(dst.absolutePath), null, null)
                    }
                }
                if (notificationId != -1) {
                    context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
                }
            }

            ACTION_OPEN_CHAT_FILE -> {
                val sourcePath = intent.getStringExtra(EXTRA_FILE_PATH)?.takeIf { it.isNotBlank() } ?: return
                runCatching {
                    val file = File(sourcePath)
                    if (file.exists()) {
                        val contentUri = androidx.core.content.FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.fileprovider",
                            file
                        )
                        val ext = file.extension.lowercase()
                        val mime = android.webkit.MimeTypeMap.getSingleton()
                            .getMimeTypeFromExtension(ext) ?: "*/*"
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(contentUri, mime)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(viewIntent)
                    }
                }.onFailure {
                    runCatching {
                        val fallback = Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        }
                        context.startActivity(fallback)
                    }
                }
                if (notificationId != -1) {
                    context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
                }
            }

            ACTION_FORWARD_CHAT_FILE -> {
                val sourcePath = intent.getStringExtra(EXTRA_FILE_PATH)?.takeIf { it.isNotBlank() }
                val fileName = intent.getStringExtra(EXTRA_FILE_NAME)?.takeIf { it.isNotBlank() }
                val openIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    if (sourcePath != null) {
                        putExtra(MainActivity.EXTRA_FORWARD_FILE_PATH, sourcePath)
                        if (fileName != null) {
                            putExtra(MainActivity.EXTRA_FORWARD_FILE_NAME, fileName)
                        }
                    } else {
                        putExtra(MainActivity.EXTRA_OPEN_QUICK_SHARE, true)
                    }
                }
                runCatching { context.startActivity(openIntent) }
                if (notificationId != -1) {
                    context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
                }
            }

            ACTION_REPLY_CHAT_TEXT -> {
                val peerId = intent.getStringExtra(EXTRA_CHAT_PEER_ID)?.takeIf { it.isNotBlank() } ?: return
                val replyText = androidx.core.app.RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_CHAT_REPLY_TEXT)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                if (replyText.isNotEmpty()) {
                    val store = com.omni.bridge.data.DeviceChatAndMediaHubStore.activeInstance
                    if (store != null) {
                        store.sendTextMessage(peerId = peerId, text = replyText)
                    } else {
                        HybridTransportService.activeRouter?.let { router ->
                            router.sendPacket(
                                ControlPacket.DirectChatMessagePacket(
                                    messageId = "chat-${System.currentTimeMillis()}-${(1000..9999).random()}",
                                    senderDeviceId = router.localDeviceId,
                                    senderName = router.localDeviceName,
                                    targetDeviceId = peerId,
                                    timestampMs = System.currentTimeMillis(),
                                    kind = "TEXT",
                                    textBody = replyText
                                ),
                                targetDeviceId = peerId,
                                preferLowPowerBt = true
                            )
                        }
                    }
                    if (notificationId != -1) {
                        context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
                    }
                }
            }

            ACTION_DISMISS_NOTIFICATION -> {
                if (notificationId != -1) {
                    context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
                }
            }
        }
    }

    companion object {
        const val ACTION_COPY_OTP = "com.omni.bridge.action.COPY_OTP"
        const val ACTION_COPY_TEXT = "com.omni.bridge.action.COPY_CHAT_TEXT"
        const val ACTION_REPLY_SMS = "com.omni.bridge.action.REPLY_OTP_SMS"
        const val ACTION_CALL_SMS_SENDER = "com.omni.bridge.action.CALL_SMS_SENDER"
        const val ACTION_SAVE_CHAT_TO_DOWNLOADS = "com.omni.bridge.action.SAVE_CHAT_TO_DOWNLOADS"
        const val ACTION_OPEN_CHAT_FILE = "com.omni.bridge.action.OPEN_CHAT_FILE"
        const val ACTION_FORWARD_CHAT_FILE = "com.omni.bridge.action.FORWARD_CHAT_FILE"
        const val ACTION_REPLY_CHAT_TEXT = "com.omni.bridge.action.REPLY_CHAT_TEXT"
        const val ACTION_DISMISS_NOTIFICATION = "com.omni.bridge.action.DISMISS_SMS_OR_CHAT_NOTIF"

        const val EXTRA_OTP_CODE = "extra_otp_code"
        const val EXTRA_COPY_TEXT = "extra_copy_text"
        const val EXTRA_SMS_SENDER = "extra_sms_sender"
        const val EXTRA_SMS_SIM_SLOT = "extra_sms_sim_slot"
        const val EXTRA_CHAT_PEER_ID = "extra_chat_peer_id"
        const val EXTRA_FILE_PATH = "extra_chat_file_path"
        const val EXTRA_FILE_NAME = "extra_chat_file_name"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
        const val KEY_SMS_REPLY_TEXT = "key_otp_sms_reply_text"
        const val KEY_CHAT_REPLY_TEXT = "key_chat_inline_reply_text"

        private val _lastCopiedOtp = MutableStateFlow<String?>(null)
        val lastCopiedOtp: StateFlow<String?> = _lastCopiedOtp.asStateFlow()
    }
}
