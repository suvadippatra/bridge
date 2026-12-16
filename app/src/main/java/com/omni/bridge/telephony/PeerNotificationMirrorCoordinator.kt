package com.omni.bridge.telephony

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.HybridTransportService
import com.omni.bridge.MainActivity
import com.omni.bridge.OtpActionReceiver
import com.omni.bridge.OtpMessagePayload
import com.omni.bridge.PersonalDataSyncManager
import com.omni.bridge.R
import com.omni.bridge.SmsThreadSummary
import com.omni.bridge.ui.theme.NotificationThemeResolver
import kotlin.math.abs

/**
 * Handles high-priority local-only notification mirroring for synced OTPs and incoming remote SMS
 * with direct inline Reply (preserving the SIM slot index), Copy OTP, Call, and Dismiss actions.
 */
class PeerNotificationMirrorCoordinator(
    private val context: Context,
    private val smsThreadsProvider: () -> List<SmsThreadSummary>
) {

    @SuppressLint("MissingPermission")
    fun postHighPriorityOtpNotification(otp: OtpMessagePayload) {
        ensureOtpNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            return
        }

        val notifId = PersonalDataSyncManager.OTP_NOTIFICATION_ID + (otp.code.hashCode() and 0xFF)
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
        val matchedSimSlot = resolveMatchedSimSlot(otp.sender)
        val replyIntent = Intent(context, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_REPLY_SMS
            putExtra(OtpActionReceiver.EXTRA_SMS_SENDER, otp.sender)
            putExtra(OtpActionReceiver.EXTRA_SMS_SIM_SLOT, matchedSimSlot)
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

        val smsSubText = resolveSmsSubText()
        val accentColor = NotificationThemeResolver.resolveAccentArgb(context)
        val publicRedactedNotification = NotificationCompat.Builder(context, PersonalDataSyncManager.OTP_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(accentColor)
            .setContentTitle("Verification code received")
            .setContentText("Unlock device to view code")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setLocalOnly(true)
            .build()

        val notification = NotificationCompat.Builder(context, PersonalDataSyncManager.OTP_CHANNEL_ID)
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

        val notifId = PersonalDataSyncManager.REMOTE_SMS_NOTIFICATION_BASE_ID + (abs(senderNumber.hashCode()) % 500)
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
        val matchedSimSlot = resolveMatchedSimSlot(senderNumber)
        val replyIntent = Intent(context, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_REPLY_SMS
            putExtra(OtpActionReceiver.EXTRA_SMS_SENDER, senderNumber)
            putExtra(OtpActionReceiver.EXTRA_SMS_SIM_SLOT, matchedSimSlot)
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

        val smsSubText = resolveSmsSubText()
        val notification = NotificationCompat.Builder(context, PersonalDataSyncManager.OTP_CHANNEL_ID)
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

    fun ensureOtpNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                PersonalDataSyncManager.OTP_CHANNEL_ID,
                "Live OTP & SMS Bridge",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High-priority one-time passcode alerts synced from SIM Host"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun resolveMatchedSimSlot(address: String): Int {
        val target = normalizePhoneTail(address)
        if (target.isEmpty()) return -1
        return smsThreadsProvider()
            .firstOrNull { normalizePhoneTail(it.address) == target }
            ?.recentMessages
            ?.lastOrNull { it.simSlotIndex >= 0 }
            ?.simSlotIndex ?: -1
    }

    private fun normalizePhoneTail(raw: String): String =
        PersonalDataSyncManager.normalizePhone(raw).takeLast(10)

    private fun resolveSmsSubText(): String {
        val smsPeerName = HybridTransportService.activeRouter?.peers?.value
            ?.firstOrNull { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
            ?.let { (it.customAliasName ?: it.deviceName).takeIf(String::isNotBlank) }
        return if (!smsPeerName.isNullOrBlank()) "SMS • $smsPeerName" else "SMS"
    }

    private fun hasPermission(permission: String): Boolean {
        return runCatching {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }
}
