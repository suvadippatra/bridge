package com.omni.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/**
 * Receives native system-notification Inline Reply, Quick Action, and Dismiss callbacks
 * from [MirroredNotificationPoster] and dispatches [ControlPacket.NotificationActionCommand]
 * back to the originating connected peer over [HybridTransportService.activeRouter].
 */
class MirroredNotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val notifKey = intent.getStringExtra(EXTRA_NOTIF_KEY)?.takeIf { it.isNotBlank() } ?: return
        val sourceDeviceId = intent.getStringExtra(EXTRA_SOURCE_DEVICE_ID)?.takeIf { it.isNotBlank() }
        val router = HybridTransportService.activeRouter

        when (action) {
            ACTION_REPLY -> {
                val replyText = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_TEXT_REPLY)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                if (replyText.isNotEmpty()) {
                    router?.sendNotificationAction(
                        notifKey = notifKey,
                        dismiss = false,
                        replyText = replyText,
                        targetDeviceId = sourceDeviceId
                    )
                    val deviceLabel = intent.getStringExtra(EXTRA_SENDER_DEVICE_NAME)
                        ?.takeIf { it.isNotBlank() }
                        ?: "Connected Device"
                    val notifTitle = intent.getStringExtra(EXTRA_TITLE)
                        ?.takeIf { it.isNotBlank() }
                        ?: "Reply Sent"
                    MirroredNotificationPoster.showInlineReplySentConfirmation(
                        context = context,
                        notifKey = notifKey,
                        title = notifTitle,
                        replyText = replyText,
                        viaDeviceName = deviceLabel
                    )
                }
            }

            ACTION_DISMISS -> {
                router?.sendNotificationAction(
                    notifKey = notifKey,
                    dismiss = true,
                    targetDeviceId = sourceDeviceId
                )
                router?.notificationFilterManager?.removeLocalNotification(notifKey)
                MirroredNotificationPoster.cancelMirroredNotification(context, notifKey)
            }

            ACTION_QUICK_ACTION -> {
                val label = intent.getStringExtra(EXTRA_ACTION_LABEL)?.takeIf { it.isNotBlank() } ?: return
                router?.sendNotificationAction(
                    notifKey = notifKey,
                    dismiss = false,
                    actionLabel = label,
                    targetDeviceId = sourceDeviceId
                )
                MirroredNotificationPoster.cancelMirroredNotification(context, notifKey)
            }
        }
    }

    companion object {
        const val ACTION_REPLY = "com.omni.bridge.action.MIRRORED_NOTIF_REPLY"
        const val ACTION_DISMISS = "com.omni.bridge.action.MIRRORED_NOTIF_DISMISS"
        const val ACTION_QUICK_ACTION = "com.omni.bridge.action.MIRRORED_NOTIF_QUICK_ACTION"

        const val KEY_TEXT_REPLY = "key_mirrored_notif_text_reply"
        const val EXTRA_NOTIF_KEY = "extra_notif_key"
        const val EXTRA_SOURCE_DEVICE_ID = "extra_source_device_id"
        const val EXTRA_ACTION_LABEL = "extra_action_label"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
        const val EXTRA_SENDER_DEVICE_NAME = "extra_sender_device_name"
        const val EXTRA_TITLE = "extra_title"
    }
}
