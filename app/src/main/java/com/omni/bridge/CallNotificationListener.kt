package com.omni.bridge

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.security.BankingAppPauseGuard
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

data class TruecallerHarvestEvent(
    val phoneNumber: String?,
    val callerName: String,
    val isSpam: Boolean,
    val source: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val detectedCallState: CallSyncState = CallSyncState.RINGING,
    val isHostDefaultDialer: Boolean = false
)

data class CachedReplyTarget(
    val notifKey: String,
    val pendingIntent: PendingIntent,
    val remoteInputs: Array<RemoteInput>,
    val cachedAtMs: Long = System.currentTimeMillis()
)

data class CachedActionIntent(
    val pendingIntent: PendingIntent,
    val cachedAtMs: Long = System.currentTimeMillis()
)

/**
 * Source 3A of the 3-Source Caller Name Harvester + Opt-in Host Notification Mirroring Listener.
 * - Watches incoming notifications from `com.truecaller` and system dialers to harvest caller ID/spam
 *   and ongoing dialer state (for non-default dialer hosts).
 * - Caches incoming call Answer & Decline/Hang-Up action [PendingIntent]s so Android 8.0–15 devices
 *   can answer or end calls reliably without requiring Root or the Default Dialer role!
 * - Forwards user-approved app notifications as [ControlPacket.MirroredNotificationPacket] and executes
 *   remote inline [RemoteInput] replies or two-way dismissals via [executeNotificationAction].
 */
class CallNotificationListener : NotificationListenerService() {

    private lateinit var settingsStore: BridgeSettingsStore

    override fun onCreate() {
        super.onCreate()
        settingsStore = BridgeSettingsStore(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = this
        _isConnected.value = true
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
            category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
            feature = "CallNotificationListener",
            summary = "NotificationListener bound by OS"
        )
        HybridTransportService.activeRouter?.replayActiveNotificationsToPeer("")
    }

    override fun onListenerDisconnected() {
        if (activeInstance === this) {
            activeInstance = null
        }
        _isConnected.value = false
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
            category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
            feature = "CallNotificationListener",
            summary = "NotificationListener unbound by OS"
        )
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val statusBarNotif = sbn ?: return
        val notification = statusBarNotif.notification ?: return
        val pkg = statusBarNotif.packageName.orEmpty()
        val extras = notification.extras ?: Bundle.EMPTY

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

        if (isTruecallerPackage(pkg)) {
            cacheDialerCallActionIntents(notification.actions)
            val parsed = parseTruecallerNotification(
                title = title,
                text = text,
                bigText = bigText,
                subText = subText
            ) ?: return
            emitHarvestEvent(parsed)
            return
        }

        if (isDialerPackage(pkg)) {
            cacheDialerCallActionIntents(notification.actions)
            val parsedDialer = parseDialerNotification(
                title = title,
                text = text,
                bigText = bigText,
                subText = subText,
                actions = notification.actions,
                context = applicationContext
            )
            if (parsedDialer != null) {
                emitHarvestEvent(parsedDialer)
            }
            return
        }

        if (pkg == applicationContext.packageName || pkg.isBlank()) return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((notification.flags and Notification.FLAG_LOCAL_ONLY) != 0 &&
            extras.getBoolean("bridge_mirrored_local_only", false)
        ) return

        if (!::settingsStore.isInitialized) {
            settingsStore = BridgeSettingsStore(applicationContext)
        }
        val activeStore = HybridTransportService.activeRouter?.settingsStore ?: settingsStore
        if (!activeStore.isNotificationAllowed(pkg)) return

        val appName = runCatching {
            val appInfo = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(appInfo).toString().trim()
        }.getOrDefault(pkg).ifBlank { pkg }

        val replyAction = notification.actions?.firstOrNull { action ->
            action.actionIntent != null && !action.remoteInputs.isNullOrEmpty()
        }
        val canReply = replyAction != null
        pruneCachesIfNeeded()
        if (replyAction != null && replyAction.remoteInputs != null) {
            val cachedTarget = CachedReplyTarget(
                notifKey = statusBarNotif.key,
                pendingIntent = replyAction.actionIntent,
                remoteInputs = replyAction.remoteInputs
            )
            replyTargetCache[statusBarNotif.key] = cachedTarget
            if (isWhatsAppPackage(pkg) && title.isNotBlank()) {
                whatsappReplyTargetsByTitle[title.lowercase()] = cachedTarget
            }
        } else {
            replyTargetCache.remove(statusBarNotif.key)
        }

        actionIntentCache.keys.removeIf { it.startsWith("${statusBarNotif.key}|") }
        val quickActionLabels = mutableListOf<String>()
        notification.actions?.forEach { action ->
            val pi = action.actionIntent ?: return@forEach
            if (!action.remoteInputs.isNullOrEmpty()) return@forEach
            val label = action.title?.toString()?.trim().orEmpty()
            if (label.isNotBlank() && quickActionLabels.size < 3 && label !in quickActionLabels) {
                quickActionLabels.add(label)
                actionIntentCache["${statusBarNotif.key}|$label"] = CachedActionIntent(pi)
            }
        }

        val resolvedTitle = title.ifBlank { appName }
        val resolvedText = bigText.ifBlank { text }.ifBlank { subText }
        if (resolvedTitle.isBlank() && resolvedText.isBlank()) return

        emitMirroredNotification(
            ControlPacket.MirroredNotificationPacket(
                notifKey = statusBarNotif.key,
                packageName = pkg,
                appName = appName,
                title = resolvedTitle,
                text = resolvedText,
                timestamp = statusBarNotif.postTime.takeIf { it > 0L } ?: System.currentTimeMillis(),
                canReply = canReply,
                isRemoved = false,
                actionLabels = quickActionLabels,
                category = notification.category.orEmpty()
            )
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val statusBarNotif = sbn ?: return
        val key = statusBarNotif.key
        replyTargetCache.remove(key)
        actionIntentCache.keys.removeIf { it.startsWith("$key|") }
        pruneCachesIfNeeded()
        val pkg = statusBarNotif.packageName.orEmpty()
        if (isDialerPackage(pkg)) {
            latestDialerAnswerIntent = null
            latestDialerHangupIntent = null
            latestDialerMuteIntent = null
            latestDialerHoldIntent = null
            latestDialerMergeIntent = null
            val tm = applicationContext.getSystemService(android.telephony.TelephonyManager::class.java)
            @Suppress("DEPRECATION")
            val callState = runCatching { tm?.callState }.getOrDefault(android.telephony.TelephonyManager.CALL_STATE_IDLE)
            if (callState == android.telephony.TelephonyManager.CALL_STATE_IDLE) {
                onCallEndedCallback?.invoke()
            } else {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    @Suppress("DEPRECATION")
                    val delayedState = runCatching { tm?.callState }.getOrDefault(android.telephony.TelephonyManager.CALL_STATE_IDLE)
                    if (delayedState == android.telephony.TelephonyManager.CALL_STATE_IDLE) {
                        onCallEndedCallback?.invoke()
                    }
                }, 650L)
            }
            return
        }
        if (pkg == applicationContext.packageName || isTruecallerPackage(pkg)) {
            return
        }
        if (!::settingsStore.isInitialized) {
            settingsStore = BridgeSettingsStore(applicationContext)
        }
        val activeStore = HybridTransportService.activeRouter?.settingsStore ?: settingsStore
        if (!activeStore.twoWayNotificationDismissSync.value) {
            return
        }
        val remoteDismissAt = remotelyDismissedKeys.remove(key)
        if (remoteDismissAt != null && (System.currentTimeMillis() - remoteDismissAt) < 2_500L) {
            return
        }
        emitMirroredNotification(
            ControlPacket.MirroredNotificationPacket(
                notifKey = key,
                packageName = pkg,
                appName = pkg,
                title = "",
                text = "",
                timestamp = System.currentTimeMillis(),
                canReply = false,
                isRemoved = true
            )
        )
    }

    companion object {
        @Volatile
        var activeInstance: CallNotificationListener? = null
            private set

        @Volatile
        var latestDialerAnswerIntent: PendingIntent? = null
            private set

        @Volatile
        var latestDialerHangupIntent: PendingIntent? = null
            private set

        @Volatile
        var latestDialerMuteIntent: PendingIntent? = null
            private set

        @Volatile
        var latestDialerHoldIntent: PendingIntent? = null
            private set

        @Volatile
        var latestDialerMergeIntent: PendingIntent? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _harvestEvents = MutableSharedFlow<TruecallerHarvestEvent>(
            replay = 1,
            extraBufferCapacity = 16
        )
        val harvestEvents: SharedFlow<TruecallerHarvestEvent> = _harvestEvents.asSharedFlow()

        private val _mirroredNotificationEvents =
            MutableSharedFlow<ControlPacket.MirroredNotificationPacket>(
                replay = 0,
                extraBufferCapacity = 32
            )
        val mirroredNotificationEvents: SharedFlow<ControlPacket.MirroredNotificationPacket> =
            _mirroredNotificationEvents.asSharedFlow()

        @Volatile
        var onEventCallback: ((TruecallerHarvestEvent) -> Unit)? = null

        @Volatile
        var onNotificationCallback: ((ControlPacket.MirroredNotificationPacket) -> Unit)? = null

        val replyTargetCache = ConcurrentHashMap<String, CachedReplyTarget>()
        val whatsappReplyTargetsByTitle = ConcurrentHashMap<String, CachedReplyTarget>()
        val actionIntentCache = ConcurrentHashMap<String, CachedActionIntent>()
        private val remotelyDismissedKeys = ConcurrentHashMap<String, Long>()
        private const val MAX_CACHED_NOTIFICATION_TARGETS = 250
        private const val PENDING_INTENT_CACHE_TTL_MS = 30L * 60L * 1000L

        fun pruneCachesIfNeeded() {
            val now = System.currentTimeMillis()
            replyTargetCache.entries.removeIf { now - it.value.cachedAtMs > PENDING_INTENT_CACHE_TTL_MS }
            actionIntentCache.entries.removeIf { now - it.value.cachedAtMs > PENDING_INTENT_CACHE_TTL_MS }
            if (replyTargetCache.size > MAX_CACHED_NOTIFICATION_TARGETS) {
                val keysToDrop = replyTargetCache.entries
                    .sortedBy { it.value.cachedAtMs }
                    .take(replyTargetCache.size - MAX_CACHED_NOTIFICATION_TARGETS)
                    .map { it.key }
                keysToDrop.forEach { replyTargetCache.remove(it) }
            }
            if (actionIntentCache.size > MAX_CACHED_NOTIFICATION_TARGETS * 2) {
                val keysToDrop = actionIntentCache.entries
                    .sortedBy { it.value.cachedAtMs }
                    .take(actionIntentCache.size - MAX_CACHED_NOTIFICATION_TARGETS * 2)
                    .map { it.key }
                keysToDrop.forEach { actionIntentCache.remove(it) }
            }
        }

        private val PHONE_REGEX = Regex("""\+?[0-9][0-9\s\-()]{6,16}[0-9]""")

        private val DIALER_PACKAGES = setOf(
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.oneplus.dialer",
            "com.miui.incallui",
            "com.oppo.dialer",
            "com.vivo.dialer"
        )

        private val SPAM_KEYWORDS = listOf(
            "spam",
            "scam",
            "fraud",
            "telemarketer",
            "robocall",
            "harassment",
            "likely spam",
            "high risk"
        )

        val IGNORED_GENERIC_LABELS = setOf(
            "answer",
            "reject",
            "decline",
            "accept",
            "mute",
            "unmute",
            "speaker",
            "earpiece",
            "bluetooth",
            "keypad",
            "hold",
            "record",
            "hang up",
            "end call",
            "message",
            "send message",
            "block",
            "report",
            "truecaller",
            "truecaller lite",
            "truecaller caller id",
            "caller id",
            "caller id active",
            "incoming call",
            "ongoing call",
            "missed call",
            "calling",
            "calling...",
            "ringing",
            "ringing...",
            "dialing",
            "dialing...",
            "identifying",
            "identifying caller",
            "identifying caller...",
            "searching...",
            "verified business",
            "view profile",
            "call back",
            "remind me",
            "whatsapp",
            "open",
            "dismiss",
            "close"
        )

        /**
         * Caches the Answer/Accept and Decline/Hangup [PendingIntent]s from the active system
         * dialer notification so Android 8.0–15 devices can answer or end calls without root
         * even when Bridge is not the Default Dialer app.
         */
        fun cacheDialerCallActionIntents(actions: Array<Notification.Action>?) {
            if (actions.isNullOrEmpty()) return
            actions.forEach { action ->
                val pi = action.actionIntent ?: return@forEach
                val label = action.title?.toString()?.lowercase()?.trim().orEmpty()
                when {
                    label.contains("answer") || label.contains("accept") -> {
                        latestDialerAnswerIntent = pi
                    }
                    label.contains("decline") || label.contains("reject") ||
                        label.contains("hang up") || label.contains("hangup") ||
                        label.contains("end") || label.contains("disconnect") -> {
                        latestDialerHangupIntent = pi
                    }
                    label.contains("mute") || label.contains("unmute") -> {
                        latestDialerMuteIntent = pi
                    }
                    label.contains("hold") || label.contains("resume") || label.contains("unhold") -> {
                        latestDialerHoldIntent = pi
                    }
                    label.contains("merge") || label.contains("conference") || label.contains("join") -> {
                        latestDialerMergeIntent = pi
                    }
                }
            }
        }

        fun triggerCachedDialerAnswer(): Boolean {
            val pi = latestDialerAnswerIntent
            if (pi != null) {
                val sent = runCatching {
                    pi.send()
                    true
                }.getOrDefault(false)
                if (sent) return true
            }
            return AutoBypassAccessibilityService.clickButtonByLabel(listOf("Answer", "Accept"))
        }

        fun triggerCachedDialerHangup(): Boolean {
            val pi = latestDialerHangupIntent
            if (pi != null) {
                val sent = runCatching {
                    pi.send()
                    true
                }.getOrDefault(false)
                if (sent) return true
            }
            return AutoBypassAccessibilityService.clickButtonByLabel(listOf("Decline", "Reject", "End call", "Hang up"))
        }

        fun muteLocalRingerStream(context: Context): Boolean {
            return runCatching {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return false
                am.adjustStreamVolume(
                    android.media.AudioManager.STREAM_RING,
                    android.media.AudioManager.ADJUST_MUTE,
                    0
                )
                true
            }.getOrDefault(false)
        }

        fun triggerCachedDialerMute(): Boolean {
            val pi = latestDialerMuteIntent ?: return false
            return runCatching {
                pi.send()
                true
            }.getOrDefault(false)
        }

        fun triggerCachedDialerHold(): Boolean {
            val pi = latestDialerHoldIntent
            if (pi != null) {
                val sent = runCatching {
                    pi.send()
                    true
                }.getOrDefault(false)
                if (sent) return true
            }
            return AutoBypassAccessibilityService.clickButtonByLabel(listOf("Hold", "Resume", "Unhold"))
        }

        fun triggerCachedDialerMerge(): Boolean {
            val pi = latestDialerMergeIntent
            if (pi != null) {
                val sent = runCatching {
                    pi.send()
                    true
                }.getOrDefault(false)
                if (sent) return true
            }
            return AutoBypassAccessibilityService.clickButtonByLabel(
                listOf("Merge", "Merge calls", "Conference", "Join")
            )
        }

        const val WHATSAPP_PACKAGE = "com.whatsapp"
        const val WHATSAPP_BUSINESS_PACKAGE = "com.whatsapp.w4b"

        fun isWhatsAppPackage(packageName: String): Boolean {
            val lower = packageName.lowercase().trim()
            return lower == WHATSAPP_PACKAGE || lower == WHATSAPP_BUSINESS_PACKAGE
        }

        fun isTruecallerPackage(packageName: String): Boolean {
            val lower = packageName.lowercase()
            return lower == "com.truecaller" || lower.startsWith("com.truecaller.")
        }

        fun isDialerPackage(packageName: String): Boolean {
            val lower = packageName.lowercase()
            return lower in DIALER_PACKAGES ||
                lower.endsWith(".dialer") ||
                lower.endsWith(".incallui")
        }

        fun isGenericNoiseLabel(raw: String): Boolean {
            val cleaned = raw.trim()
            if (cleaned.length < 2) return true
            val normalized = cleaned.lowercase()
                .trim('.', '!', ':', '-', '•', ' ')
            if (normalized in IGNORED_GENERIC_LABELS) return true
            if (normalized.startsWith("incoming call") ||
                normalized.startsWith("ongoing call") ||
                normalized.startsWith("identifying") ||
                normalized.startsWith("truecaller")
            ) {
                return true
            }
            val isPhoneOnly = cleaned.all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' }
            if (isPhoneOnly && cleaned.filter { it.isDigit() }.length >= 5) {
                return false
            }
            if (cleaned.none { it.isLetter() }) return true
            return false
        }

        fun emitHarvestEvent(event: TruecallerHarvestEvent) {
            _harvestEvents.tryEmit(event)
            onEventCallback?.invoke(event)
        }

        fun emitMirroredNotification(packet: ControlPacket.MirroredNotificationPacket) {
            _mirroredNotificationEvents.tryEmit(packet)
            onNotificationCallback?.invoke(packet)
        }

        fun parseTruecallerNotification(
            title: String,
            text: String,
            bigText: String = "",
            subText: String = ""
        ): TruecallerHarvestEvent? = parseCallerNotification(
            title = title,
            text = text,
            bigText = bigText,
            subText = subText,
            source = "CallNotificationListener"
        )

        @Volatile
        var onCallEndedCallback: (() -> Unit)? = null

        fun parseDialerNotification(
            title: String,
            text: String,
            bigText: String = "",
            subText: String = "",
            actions: Array<Notification.Action>? = null,
            context: Context? = null
        ): TruecallerHarvestEvent? {
            cacheDialerCallActionIntents(actions)
            val base = parseCallerNotification(
                title = title,
                text = text,
                bigText = bigText,
                subText = subText,
                source = "DialerNotificationListener"
            ) ?: return null

            val allText = "$title $text $bigText $subText".lowercase()
            val hasAnswerAction = actions?.any { action ->
                val at = action.title?.toString()?.lowercase().orEmpty()
                at.contains("answer") || at.contains("accept")
            } == true
            val isOutgoing = allText.contains("dialing") || allText.contains("calling") || allText.contains("outgoing")
            val isOngoing = allText.contains("ongoing") || allText.contains("active call") || allText.contains("in call") || (allText.contains("call") && !hasAnswerAction && !allText.contains("incoming"))

            val tm = context?.getSystemService(android.telephony.TelephonyManager::class.java)
            @Suppress("DEPRECATION")
            val tmState = runCatching { tm?.callState }.getOrNull()

            val callState = when {
                isOutgoing -> CallSyncState.DIALING
                isOngoing || tmState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK -> CallSyncState.ACTIVE
                hasAnswerAction || tmState == android.telephony.TelephonyManager.CALL_STATE_RINGING || allText.contains("incoming") -> CallSyncState.RINGING
                else -> CallSyncState.ACTIVE
            }

            return base.copy(
                detectedCallState = callState,
                isHostDefaultDialer = false
            )
        }

        private fun parseCallerNotification(
            title: String,
            text: String,
            bigText: String,
            subText: String,
            source: String
        ): TruecallerHarvestEvent? {
            val primaryLines = listOf(title, text)
                .flatMap { it.lines() }
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val fallbackLines = listOf(bigText, subText)
                .flatMap { it.lines() }
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val allLines = (primaryLines + fallbackLines).distinct()
            if (allLines.isEmpty()) return null

            val combinedLower = allLines.joinToString(" | ").lowercase()
            val isSpam = SPAM_KEYWORDS.any { combinedLower.contains(it) }

            val extractedPhone = allLines.firstNotNullOfOrNull { line ->
                PHONE_REGEX.find(line)?.value?.filter { ch -> ch.isDigit() || ch == '+' }
            }

            val candidateFromPrimary = primaryLines.firstNotNullOfOrNull { line ->
                extractCleanCallerNameFromLine(line)
            }

            val candidateName = candidateFromPrimary ?: fallbackLines.firstNotNullOfOrNull { line ->
                extractCleanCallerNameFromLine(line)
            } ?: if (extractedPhone != null && source == "DialerNotificationListener") {
                extractedPhone
            } else {
                return null
            }

            return TruecallerHarvestEvent(
                phoneNumber = extractedPhone,
                callerName = candidateName,
                isSpam = isSpam,
                source = source
            )
        }

        private fun findLiveReplyTarget(notifKey: String): CachedReplyTarget? {
            val sbn = runCatching {
                activeInstance?.activeNotifications?.firstOrNull { it.key == notifKey }
            }.getOrNull() ?: return null
            val action = sbn.notification?.actions?.firstOrNull {
                it.actionIntent != null && !it.remoteInputs.isNullOrEmpty()
            } ?: return null
            val inputs = action.remoteInputs ?: return null
            return CachedReplyTarget(
                notifKey = notifKey,
                pendingIntent = action.actionIntent,
                remoteInputs = inputs
            ).also { replyTargetCache[notifKey] = it }
        }

        private fun findLiveQuickActionIntent(notifKey: String, actionLabel: String): PendingIntent? {
            val sbn = runCatching {
                activeInstance?.activeNotifications?.firstOrNull { it.key == notifKey }
            }.getOrNull() ?: return null
            val match = sbn.notification?.actions?.firstOrNull { action ->
                action.actionIntent != null &&
                    action.remoteInputs.isNullOrEmpty() &&
                    action.title?.toString()?.trim().equals(actionLabel, ignoreCase = true)
            } ?: return null
            actionIntentCache["$notifKey|$actionLabel"] = CachedActionIntent(match.actionIntent)
            return match.actionIntent
        }

        fun executeNotificationAction(
            context: Context,
            command: ControlPacket.NotificationActionCommand
        ): Boolean {
            pruneCachesIfNeeded()
            val now = System.currentTimeMillis()
            if (command.dismiss) {
                MirroredNotificationPoster.cancelMirroredNotification(context, command.notifKey)
                val listener = activeInstance ?: return false
                return runCatching {
                    remotelyDismissedKeys[command.notifKey] = now
                    listener.cancelNotification(command.notifKey)
                    replyTargetCache.remove(command.notifKey)
                    actionIntentCache.keys.removeIf { it.startsWith("${command.notifKey}|") }
                    true
                }.getOrDefault(false)
            }

            val actionLabel = command.actionLabel?.trim().orEmpty()
            if (actionLabel.isNotEmpty()) {
                val cacheKey = "${command.notifKey}|$actionLabel"
                val cachedAction = actionIntentCache[cacheKey]?.let { entry ->
                    if (now - entry.cachedAtMs <= PENDING_INTENT_CACHE_TTL_MS) {
                        entry.pendingIntent
                    } else {
                        actionIntentCache.remove(cacheKey)
                        null
                    }
                }
                val pi = cachedAction
                    ?: findLiveQuickActionIntent(command.notifKey, actionLabel)
                    ?: return false
                return runCatching {
                    pi.send()
                    true
                }.getOrDefault(false)
            }

            val replyText = command.replyText?.trim().orEmpty()
            if (replyText.isNotEmpty()) {
                val cachedTarget = replyTargetCache[command.notifKey]?.let { entry ->
                    if (now - entry.cachedAtMs <= PENDING_INTENT_CACHE_TTL_MS) {
                        entry
                    } else {
                        replyTargetCache.remove(command.notifKey)
                        null
                    }
                }
                val target = cachedTarget
                    ?: findLiveReplyTarget(command.notifKey)
                    ?: return false
                return runCatching {
                    val results = Bundle().apply {
                        target.remoteInputs.forEach { input ->
                            putCharSequence(input.resultKey, replyText)
                        }
                    }
                    val fillInIntent = Intent()
                    RemoteInput.addResultsToIntent(target.remoteInputs, fillInIntent, results)
                    target.pendingIntent.send(context.applicationContext, 0, fillInIntent)
                    true
                }.getOrDefault(false)
            }

            return false
        }

        /**
         * Replies to an active or cached WhatsApp notification via Android [RemoteInput]
         * without opening the WhatsApp UI.
         */
        fun replyToWhatsAppNotification(
            context: Context,
            replyText: String,
            notifKey: String? = null,
            contactTitleQuery: String? = null
        ): Boolean {
            val cleanReply = replyText.trim()
            if (cleanReply.isEmpty()) return false
            pruneCachesIfNeeded()

            if (!notifKey.isNullOrBlank()) {
                val direct = executeNotificationAction(
                    context = context,
                    command = ControlPacket.NotificationActionCommand(
                        notifKey = notifKey,
                        replyText = cleanReply
                    )
                )
                if (direct) return true
            }

            val query = contactTitleQuery?.trim()?.lowercase().orEmpty()
            val liveMatch = runCatching {
                activeInstance?.activeNotifications
                    ?.asSequence()
                    ?.filter { isWhatsAppPackage(it.packageName.orEmpty()) }
                    ?.sortedByDescending { it.postTime }
                    ?.firstOrNull { sbn ->
                        val action = sbn.notification?.actions?.firstOrNull {
                            it.actionIntent != null && !it.remoteInputs.isNullOrEmpty()
                        } ?: return@firstOrNull false
                        if (query.isEmpty()) return@firstOrNull true
                        val title = sbn.notification?.extras
                            ?.getCharSequence(Notification.EXTRA_TITLE)
                            ?.toString()?.trim()?.lowercase().orEmpty()
                        title.contains(query) || query.contains(title)
                    }
            }.getOrNull()

            if (liveMatch != null) {
                val action = liveMatch.notification?.actions?.firstOrNull {
                    it.actionIntent != null && !it.remoteInputs.isNullOrEmpty()
                }
                val inputs = action?.remoteInputs
                val pi = action?.actionIntent
                if (inputs != null && pi != null) {
                    return sendRemoteInputReply(context, pi, inputs, cleanReply)
                }
            }

            val now = System.currentTimeMillis()
            val cachedByTitle = if (query.isNotEmpty()) {
                whatsappReplyTargetsByTitle.entries
                    .firstOrNull { (k, v) ->
                        (now - v.cachedAtMs <= PENDING_INTENT_CACHE_TTL_MS) &&
                            (k.contains(query) || query.contains(k))
                    }?.value
            } else {
                whatsappReplyTargetsByTitle.values
                    .filter { now - it.cachedAtMs <= PENDING_INTENT_CACHE_TTL_MS }
                    .maxByOrNull { it.cachedAtMs }
            } ?: return false

            return sendRemoteInputReply(
                context = context,
                pendingIntent = cachedByTitle.pendingIntent,
                remoteInputs = cachedByTitle.remoteInputs,
                replyText = cleanReply
            )
        }

        private fun sendRemoteInputReply(
            context: Context,
            pendingIntent: PendingIntent,
            remoteInputs: Array<RemoteInput>,
            replyText: String
        ): Boolean = runCatching {
            val results = Bundle().apply {
                remoteInputs.forEach { input ->
                    putCharSequence(input.resultKey, replyText)
                }
            }
            val fillInIntent = Intent()
            RemoteInput.addResultsToIntent(remoteInputs, fillInIntent, results)
            pendingIntent.send(context.applicationContext, 0, fillInIntent)
            true
        }.getOrDefault(false)

        /**
         * Safely launches a `https://wa.me/<digits>` chat Intent (without auto-sending unless
         * the user has explicitly opted into the Pro non-Play-Store Accessibility send-click
         * helper and [BankingAppPauseGuard.isPaused] is false).
         */
        fun launchSafeWaMeChat(
            context: Context,
            phoneNumber: String,
            prefilledMessage: String = "",
            armAutoSendIfOptedIn: Boolean = false
        ): Boolean {
            val digits = phoneNumber.filter { it.isDigit() }
            if (digits.length < 7) return false
            val appCtx = context.applicationContext
            val url = buildString {
                append("https://wa.me/").append(digits)
                if (prefilledMessage.isNotBlank()) {
                    append("?text=").append(Uri.encode(prefilledMessage.trim()))
                }
            }
            val uri = Uri.parse(url)
            val pm = appCtx.packageManager
            val installedWaPkg = listOf(WHATSAPP_PACKAGE, WHATSAPP_BUSINESS_PACKAGE).firstOrNull { pkg ->
                runCatching {
                    pm.getPackageInfo(pkg, 0)
                    true
                }.getOrDefault(false)
            }

            if (armAutoSendIfOptedIn &&
                prefilledMessage.isNotBlank() &&
                !BankingAppPauseGuard.isPaused.value
            ) {
                AutoBypassAccessibilityService.armWhatsAppSendOnce()
            }

            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (installedWaPkg != null) {
                    setPackage(installedWaPkg)
                }
            }
            return runCatching {
                appCtx.startActivity(intent)
                true
            }.getOrElse {
                // Fallback without explicit package in case handler resolution differs
                val fallbackIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching {
                    appCtx.startActivity(fallbackIntent)
                    true
                }.getOrDefault(false)
            }
        }

        /**
         * Snapshots currently active status-bar notifications matching user filter rules so newly
         * connected or waking Companion devices immediately receive notifications posted while asleep.
         */
        fun collectActiveMirroredNotifications(
            context: Context,
            settingsStore: BridgeSettingsStore,
            maxCount: Int = 40
        ): List<ControlPacket.MirroredNotificationPacket> {
            val listener = activeInstance ?: return emptyList()
            val activeList = runCatching { listener.activeNotifications }.getOrNull() ?: return emptyList()
            val pm = context.applicationContext.packageManager
            val ownPkg = context.applicationContext.packageName
            return activeList.asSequence()
                .sortedByDescending { it.postTime }
                .mapNotNull { sbn ->
                    val pkg = sbn.packageName.orEmpty()
                    val notif = sbn.notification ?: return@mapNotNull null
                    if (pkg.isBlank() || pkg == ownPkg) return@mapNotNull null
                    if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return@mapNotNull null
                    if (isTruecallerPackage(pkg) || isDialerPackage(pkg)) return@mapNotNull null
                    if (!settingsStore.isNotificationAllowed(pkg)) return@mapNotNull null

                    val extras = notif.extras ?: Bundle.EMPTY
                    if (extras.getBoolean(MirroredNotificationPoster.EXTRA_MIRRORED_LOCAL_ONLY, false)) return@mapNotNull null
                    val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                    val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                    val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
                    val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

                    val appName = runCatching {
                        val appInfo = pm.getApplicationInfo(pkg, 0)
                        pm.getApplicationLabel(appInfo).toString().trim()
                    }.getOrDefault(pkg).ifBlank { pkg }

                    val resolvedTitle = title.ifBlank { appName }
                    val resolvedText = bigText.ifBlank { text }.ifBlank { subText }
                    if (resolvedTitle.isBlank() && resolvedText.isBlank()) return@mapNotNull null

                    val replyAction = notif.actions?.firstOrNull { action ->
                        action.actionIntent != null && !action.remoteInputs.isNullOrEmpty()
                    }
                    if (replyAction != null && replyAction.remoteInputs != null) {
                        replyTargetCache[sbn.key] = CachedReplyTarget(
                            notifKey = sbn.key,
                            pendingIntent = replyAction.actionIntent,
                            remoteInputs = replyAction.remoteInputs
                        )
                    }

                    val quickActionLabels = mutableListOf<String>()
                    notif.actions?.forEach { action ->
                        val pi = action.actionIntent ?: return@forEach
                        if (!action.remoteInputs.isNullOrEmpty()) return@forEach
                        val label = action.title?.toString()?.trim().orEmpty()
                        if (label.isNotBlank() && quickActionLabels.size < 3 && label !in quickActionLabels) {
                            quickActionLabels.add(label)
                            actionIntentCache["${sbn.key}|$label"] = CachedActionIntent(pi)
                        }
                    }

                    ControlPacket.MirroredNotificationPacket(
                        notifKey = sbn.key,
                        packageName = pkg,
                        appName = appName,
                        title = resolvedTitle,
                        text = resolvedText,
                        timestamp = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        canReply = replyAction != null,
                        isRemoved = false,
                        actionLabels = quickActionLabels,
                        category = notif.category.orEmpty()
                    )
                }
                .take(maxCount)
                .toList()
        }

        private fun extractCleanCallerNameFromLine(line: String): String? {
            val withoutPhone = PHONE_REGEX.replace(line, "").trim(' ', '-', '•', '|', ':', ',')
            val candidate = withoutPhone.ifBlank { line.trim() }
            if (isGenericNoiseLabel(candidate)) return null
            return candidate
        }
    }
}
