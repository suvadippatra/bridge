package com.omni.bridge

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.omni.bridge.data.BridgeSettingsStore
import kotlin.math.abs

/**
 * Posts interactive system notifications for incoming [ControlPacket.MirroredNotificationPacket]s
 * on any connected peer (Host <-> Receiver two-way) with native Inline Reply, Quick Action,
 * and two-way Dismiss controls, while tagging them local-only to prevent echo loops.
 */
object MirroredNotificationPoster {

    const val CHANNEL_ID = "bridge_mirrored_notifications"
    const val CHANNEL_NAME = "Mirrored Notifications"
    const val EXTRA_MIRRORED_LOCAL_ONLY = "bridge_mirrored_local_only"
    private const val BASE_NOTIFICATION_ID = 42_000
    private const val NOTIFICATION_ID_SPAN = 40_000
    private const val SUMMARY_BASE_ID = 85_000
    private const val SUMMARY_ID_SPAN = 5_000

    private data class ActiveMirroredEntry(
        val notifKey: String,
        val packageName: String,
        val appLabel: String,
        val title: String,
        val text: String,
        val deviceBadge: String?
    )

    private val activeLock = Any()
    private val activeEntriesByKey = LinkedHashMap<String, ActiveMirroredEntry>()

    fun notificationIdForKey(notifKey: String): Int {
        val hash = notifKey.hashCode()
        val positive = if (hash == Int.MIN_VALUE) 0 else abs(hash)
        return BASE_NOTIFICATION_ID + (positive % NOTIFICATION_ID_SPAN)
    }

    private fun summaryIdForPackage(packageName: String): Int {
        val hash = packageName.hashCode()
        val positive = if (hash == Int.MIN_VALUE) 0 else abs(hash)
        return SUMMARY_BASE_ID + (positive % SUMMARY_ID_SPAN)
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Two-way mirrored notifications with inline reply and dismiss controls"
            enableVibration(true)
            setShowBadge(true)
        }
        nm.createNotificationChannel(channel)
    }

    fun postOrCancel(
        context: Context,
        packet: ControlPacket.MirroredNotificationPacket,
        senderDeviceName: String? = null
    ) {
        val appContext = context.applicationContext
        if (packet.isRemoved) {
            cancelMirroredNotification(appContext, packet.notifKey)
            return
        }
        if (packet.title.isBlank() && packet.text.isBlank()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        ensureChannel(appContext)

        val notifId = notificationIdForKey(packet.notifKey)
        val appLabel = packet.appName.ifBlank { packet.packageName.substringAfterLast('.') }
        val deviceBadge = senderDeviceName?.takeIf { it.isNotBlank() }
        val subText = if (deviceBadge != null) "$appLabel · $deviceBadge" else appLabel
        val groupKey = "bridge_mirrored_${packet.packageName}"

        val openAppIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            appContext,
            notifId,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val deleteIntent = Intent(appContext, MirroredNotificationActionReceiver::class.java).apply {
            action = MirroredNotificationActionReceiver.ACTION_DISMISS
            putExtra(MirroredNotificationActionReceiver.EXTRA_NOTIF_KEY, packet.notifKey)
            putExtra(MirroredNotificationActionReceiver.EXTRA_SOURCE_DEVICE_ID, packet.sourceDeviceId)
            putExtra(MirroredNotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val deletePendingIntent = PendingIntent.getBroadcast(
            appContext,
            notifId + 1,
            deleteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val extras = Bundle().apply {
            putBoolean(EXTRA_MIRRORED_LOCAL_ONLY, true)
            putString("bridge_origin_notif_key", packet.notifKey)
            putString("bridge_origin_device_id", packet.sourceDeviceId)
        }

        val style = if (packet.canReply) {
            val senderPerson = androidx.core.app.Person.Builder()
                .setName(packet.title.ifBlank { appLabel })
                .build()
            NotificationCompat.MessagingStyle(
                androidx.core.app.Person.Builder().setName("You").build()
            )
                .setConversationTitle(subText)
                .addMessage(
                    packet.text.ifBlank { packet.title },
                    packet.timestamp.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    senderPerson
                )
        } else {
            NotificationCompat.BigTextStyle()
                .setBigContentTitle(packet.title.ifBlank { appLabel })
                .bigText(packet.text.ifBlank { packet.title })
                .setSummaryText(subText)
        }

        val lockScreenPrivacyPrivate = runCatching {
            (HybridTransportService.activeRouter?.settingsStore ?: BridgeSettingsStore(appContext))
                .notificationCustomizationConfig
                .value
                .lockScreenPrivacyPrivate
        }.getOrDefault(true)
        val eventTimestamp = packet.timestamp.takeIf { it > 0L } ?: System.currentTimeMillis()

        val accentColor = com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(appContext)
        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(accentColor)
            .setContentTitle(packet.title.ifBlank { appLabel })
            .setContentText(packet.text)
            .setSubText(subText)
            .setStyle(style)
            .setGroup(groupKey)
            .setWhen(eventTimestamp)
            .setShowWhen(true)
            .setAutoCancel(false)
            .setLocalOnly(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(
                if (lockScreenPrivacyPrivate) {
                    NotificationCompat.VISIBILITY_PRIVATE
                } else {
                    NotificationCompat.VISIBILITY_PUBLIC
                }
            )
            .setContentIntent(contentPendingIntent)
            .setDeleteIntent(deletePendingIntent)
            .addExtras(extras)

        if (lockScreenPrivacyPrivate) {
            val publicVersion = NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_bridge)
                .setColor(accentColor)
                .setContentTitle(appLabel)
                .setContentText("New mirrored notification")
                .setSubText(deviceBadge)
                .setWhen(eventTimestamp)
                .setShowWhen(true)
                .setLocalOnly(true)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()
            builder.setPublicVersion(publicVersion)
        }

        var actionCount = 0

        if (packet.canReply) {
            val remoteInput = RemoteInput.Builder(MirroredNotificationActionReceiver.KEY_TEXT_REPLY)
                .setLabel("Reply")
                .build()
            val replyIntent = Intent(appContext, MirroredNotificationActionReceiver::class.java).apply {
                action = MirroredNotificationActionReceiver.ACTION_REPLY
                putExtra(MirroredNotificationActionReceiver.EXTRA_NOTIF_KEY, packet.notifKey)
                putExtra(MirroredNotificationActionReceiver.EXTRA_SOURCE_DEVICE_ID, packet.sourceDeviceId)
                putExtra(MirroredNotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
                putExtra(MirroredNotificationActionReceiver.EXTRA_SENDER_DEVICE_NAME, deviceBadge ?: appLabel)
                putExtra(MirroredNotificationActionReceiver.EXTRA_TITLE, packet.title.ifBlank { appLabel })
            }
            val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val replyPendingIntent = PendingIntent.getBroadcast(
                appContext,
                notifId + 2,
                replyIntent,
                replyFlags
            )
            val replyAction = NotificationCompat.Action.Builder(
                R.drawable.ic_notification_bridge,
                "Reply",
                replyPendingIntent
            )
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(true)
                .build()
            builder.addAction(replyAction)
            actionCount++
        }

        val quickActions = packet.actionLabels
            .map { it.trim() }
            .filter {
                it.isNotEmpty() &&
                    !it.equals("Reply", ignoreCase = true) &&
                    !it.equals("Dismiss", ignoreCase = true)
            }
            .distinct()
            .take((2 - actionCount).coerceAtLeast(0))

        quickActions.forEachIndexed { idx, label ->
            val quickIntent = Intent(appContext, MirroredNotificationActionReceiver::class.java).apply {
                action = MirroredNotificationActionReceiver.ACTION_QUICK_ACTION
                putExtra(MirroredNotificationActionReceiver.EXTRA_NOTIF_KEY, packet.notifKey)
                putExtra(MirroredNotificationActionReceiver.EXTRA_SOURCE_DEVICE_ID, packet.sourceDeviceId)
                putExtra(MirroredNotificationActionReceiver.EXTRA_ACTION_LABEL, label)
                putExtra(MirroredNotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
            }
            val quickPendingIntent = PendingIntent.getBroadcast(
                appContext,
                notifId + 3 + idx,
                quickIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_notification_bridge,
                    label,
                    quickPendingIntent
                ).build()
            )
            actionCount++
        }

        if (actionCount < 3) {
            builder.addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_notification_bridge,
                    "Dismiss",
                    deletePendingIntent
                ).build()
            )
        }

        synchronized(activeLock) {
            activeEntriesByKey[packet.notifKey] = ActiveMirroredEntry(
                notifKey = packet.notifKey,
                packageName = packet.packageName,
                appLabel = appLabel,
                title = packet.title.ifBlank { appLabel },
                text = packet.text,
                deviceBadge = deviceBadge
            )
        }

        runCatching {
            NotificationManagerCompat.from(appContext).notify(notifId, builder.build())
        }
        updateGroupSummaryForPackage(appContext, packet.packageName)
    }

    fun showInlineReplySentConfirmation(
        context: Context,
        notifKey: String,
        title: String,
        replyText: String,
        viaDeviceName: String
    ) {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        ensureChannel(appContext)
        val notifId = notificationIdForKey(notifKey)
        val extras = Bundle().apply {
            putBoolean(EXTRA_MIRRORED_LOCAL_ONLY, true)
        }
        val confirmed = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(com.omni.bridge.ui.theme.NotificationThemeResolver.resolveSuccessAccentArgb(appContext))
            .setContentTitle(title.ifBlank { "Reply Sent" })
            .setContentText("✓ Sent via $viaDeviceName: $replyText")
            .setSubText("Bridge")
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setSilent(true)
            .setTimeoutAfter(4_000L)
            .addExtras(extras)
            .build()
        runCatching {
            NotificationManagerCompat.from(appContext).notify(notifId, confirmed)
        }
        val removedPkg = synchronized(activeLock) { activeEntriesByKey.remove(notifKey)?.packageName }
        if (removedPkg != null) {
            updateGroupSummaryForPackage(appContext, removedPkg)
        }
    }

    fun cancelMirroredNotification(context: Context, notifKey: String) {
        if (notifKey.isBlank()) return
        val appContext = context.applicationContext
        val notifId = notificationIdForKey(notifKey)
        runCatching {
            NotificationManagerCompat.from(appContext).cancel(notifId)
        }
        val removedPkg = synchronized(activeLock) { activeEntriesByKey.remove(notifKey)?.packageName }
        if (removedPkg != null) {
            updateGroupSummaryForPackage(appContext, removedPkg)
        }
    }

    private fun updateGroupSummaryForPackage(appContext: Context, packageName: String) {
        if (packageName.isBlank()) return
        val samePkgEntries = synchronized(activeLock) {
            activeEntriesByKey.values.filter { it.packageName == packageName }
        }
        val summaryId = summaryIdForPackage(packageName)
        if (samePkgEntries.size < 2) {
            runCatching { NotificationManagerCompat.from(appContext).cancel(summaryId) }
            return
        }
        val appLabel = samePkgEntries.last().appLabel
        val deviceBadge = samePkgEntries.last().deviceBadge
        val subText = if (deviceBadge != null) "$appLabel · $deviceBadge" else appLabel
        val inbox = NotificationCompat.InboxStyle()
            .setBigContentTitle("${samePkgEntries.size} messages from $appLabel")
            .setSummaryText(subText)
        samePkgEntries.takeLast(5).forEach { entry ->
            inbox.addLine("${entry.title}: ${entry.text}")
        }
        val extras = Bundle().apply {
            putBoolean(EXTRA_MIRRORED_LOCAL_ONLY, true)
        }
        val summary = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(appContext))
            .setContentTitle("${samePkgEntries.size} alerts from $appLabel")
            .setContentText(samePkgEntries.last().text)
            .setSubText(subText)
            .setStyle(inbox)
            .setGroup("bridge_mirrored_$packageName")
            .setGroupSummary(true)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setSilent(true)
            .addExtras(extras)
            .build()
        runCatching {
            NotificationManagerCompat.from(appContext).notify(summaryId, summary)
        }
    }

    private fun remoteActionNotificationId(requestId: String): Int {
        val hash = requestId.hashCode()
        val positive = if (hash == Int.MIN_VALUE) 0 else abs(hash)
        return 92_000 + (positive % 5_000)
    }

    fun postRemoteActionRequestNotification(
        context: Context,
        request: com.omni.bridge.transport.IncomingRemoteActionRequest
    ) {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        ensureChannel(appContext)
        val notifId = remoteActionNotificationId(request.requestId)
        val title = com.omni.bridge.transport.RemoteActionCoordinator.actionLabel(request.actionType)
        val body = "${request.senderDeviceName}: ${request.reason.ifBlank { "Allow $title?" }}"
        val accentColor = com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(appContext)

        val openAppIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPi = PendingIntent.getActivity(
            appContext,
            notifId,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val grantIntent = Intent(appContext, HybridTransportService::class.java).apply {
            action = HybridTransportService.ACTION_REMOTE_ACTION_GRANT
            putExtra(HybridTransportService.EXTRA_REMOTE_ACTION_REQUEST_ID, request.requestId)
        }
        val grantPi = PendingIntent.getService(
            appContext,
            notifId + 1,
            grantIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val denyIntent = Intent(appContext, HybridTransportService::class.java).apply {
            action = HybridTransportService.ACTION_REMOTE_ACTION_DENY
            putExtra(HybridTransportService.EXTRA_REMOTE_ACTION_REQUEST_ID, request.requestId)
        }
        val denyPi = PendingIntent.getService(
            appContext,
            notifId + 2,
            denyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(accentColor)
            .setContentTitle(title)
            .setContentText(body)
            .setSubText(request.senderDeviceName)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .addAction(R.drawable.ic_notification_bridge, "Allow", grantPi)
            .addAction(R.drawable.ic_notification_bridge, "Deny", denyPi)
            .build()

        runCatching {
            NotificationManagerCompat.from(appContext).notify(notifId, notification)
        }
    }

    fun cancelRemoteActionRequestNotification(context: Context, requestId: String) {
        if (requestId.isBlank()) return
        runCatching {
            NotificationManagerCompat.from(context.applicationContext)
                .cancel(remoteActionNotificationId(requestId))
        }
    }
}
