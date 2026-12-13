package com.omni.bridge

import android.content.Context
import android.content.SharedPreferences

/**
 * Persistence abstraction for tracking when each [FrictionHintType] was last shown or dismissed
 * so hints respect a 24-hour cooldown window.
 */
interface HelpCooldownStore {
    fun getLastShownMs(hintId: String): Long
    fun markShown(hintId: String, timestampMs: Long)
    fun clear(hintId: String)
    fun clearAll()
}

class InMemoryHelpCooldownStore : HelpCooldownStore {
    private val timestamps = mutableMapOf<String, Long>()

    override fun getLastShownMs(hintId: String): Long = timestamps[hintId] ?: 0L

    override fun markShown(hintId: String, timestampMs: Long) {
        timestamps[hintId] = timestampMs
    }

    override fun clear(hintId: String) {
        timestamps.remove(hintId)
    }

    override fun clearAll() {
        timestamps.clear()
    }
}

class SharedPreferencesHelpCooldownStore(
    private val prefs: SharedPreferences
) : HelpCooldownStore {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    override fun getLastShownMs(hintId: String): Long =
        prefs.getLong(KEY_PREFIX + hintId, 0L)

    override fun markShown(hintId: String, timestampMs: Long) {
        prefs.edit().putLong(KEY_PREFIX + hintId, timestampMs).apply()
    }

    override fun clear(hintId: String) {
        prefs.edit().remove(KEY_PREFIX + hintId).apply()
    }

    override fun clearAll() {
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith(KEY_PREFIX) }
            .forEach { editor.remove(it) }
        editor.apply()
    }

    companion object {
        private const val PREFS_NAME = "bridge_smart_help_cooldowns"
        private const val KEY_PREFIX = "hint_last_shown_"
    }
}

/**
 * Friction hints surfaced calmly when the user hits a known real-world bottleneck.
 */
enum class FrictionHintType(
    val id: String,
    val priority: Int
) {
    MISSING_PERMISSION("missing_permission", priority = 100),
    STALLED_BT_TRANSFER("stalled_bt_transfer", priority = 80),
    SINGLE_RADIO_HOTSPOT_WIFI_PAUSE("hotspot_wifi_pause", priority = 70),
    UNREACHABLE_PEER("unreachable_peer", priority = 60)
}

data class SmartHelpHint(
    val type: FrictionHintType,
    val title: String,
    val message: String,
    val actionLabel: String,
    val targetRoute: String? = null,
    val isDismissible: Boolean = true
)

data class FrictionContext(
    val hasMissingRequiredPermissions: Boolean = false,
    val missingPermissionLabel: String? = null,
    val activeTransport: TransportType = TransportType.NONE,
    val activeTransferBytesPerSec: Long = 0L,
    val transferStalledDurationMs: Long = 0L,
    val isHotspotApActive: Boolean = false,
    val isSingleRadioWifiPaused: Boolean = false,
    val peerReachable: Boolean = true,
    val peerUnreachableDurationMs: Long = 0L,
    val peerName: String? = null
)

data class FeatureSearchEntry(
    val id: String,
    val title: String,
    val subtitle: String,
    val category: String,
    val keywords: List<String>,
    val destinationRoute: String
)

/**
 * Evaluates live connection/permission friction with a 24-hour per-hint cooldown and provides
 * a plain-English "Find a Feature" search index.
 */
class SmartHelpEngine(
    private val cooldownStore: HelpCooldownStore = InMemoryHelpCooldownStore(),
    private val strings: BridgeStringProvider = DefaultBridgeStringProvider,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val featureIndex: List<FeatureSearchEntry> = defaultFeatureIndex()
) {
    fun isOnCooldown(type: FrictionHintType): Boolean {
        val lastShown = cooldownStore.getLastShownMs(type.id)
        if (lastShown <= 0L) return false
        val elapsed = clockMs() - lastShown
        return elapsed in 0 until cooldownMs
    }

    /**
     * Evaluates [context] and returns the highest-priority eligible [SmartHelpHint]
     * that is not currently in its 24-hour cooldown window.
     */
    fun evaluateFrictionHint(context: FrictionContext): SmartHelpHint? {
        val candidates = mutableListOf<FrictionHintType>()

        if (context.hasMissingRequiredPermissions) {
            candidates += FrictionHintType.MISSING_PERMISSION
        }
        val isBluetooth = context.activeTransport == TransportType.BLUETOOTH_RFCOMM ||
            context.activeTransport == TransportType.BLE_GATT
        if (isBluetooth &&
            context.transferStalledDurationMs >= BT_STALL_DURATION_THRESHOLD_MS &&
            context.activeTransferBytesPerSec < BT_STALL_BYTES_PER_SEC_THRESHOLD
        ) {
            candidates += FrictionHintType.STALLED_BT_TRANSFER
        }
        if (context.isHotspotApActive && context.isSingleRadioWifiPaused) {
            candidates += FrictionHintType.SINGLE_RADIO_HOTSPOT_WIFI_PAUSE
        }
        if (!context.peerReachable &&
            context.peerUnreachableDurationMs >= UNREACHABLE_PEER_THRESHOLD_MS
        ) {
            candidates += FrictionHintType.UNREACHABLE_PEER
        }

        val winner = candidates
            .sortedByDescending { it.priority }
            .firstOrNull { !isOnCooldown(it) }
            ?: return null

        return buildHint(winner, context)
    }

    /**
     * Marks [type] as shown/dismissed now, starting its 24-hour cooldown.
     */
    fun markHintShown(type: FrictionHintType) {
        cooldownStore.markShown(type.id, clockMs())
    }

    fun dismissHint(type: FrictionHintType) {
        markHintShown(type)
    }

    fun resetCooldown(type: FrictionHintType) {
        cooldownStore.clear(type.id)
    }

    fun resetAllCooldowns() {
        cooldownStore.clearAll()
    }

    /**
     * Searches the plain-English "Find a Feature" index.
     * Blank queries return the top featured entries.
     */
    fun searchFeatures(query: String, limit: Int = 10): List<FeatureSearchEntry> {
        if (limit <= 0) return emptyList()
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) {
            return featureIndex.take(limit)
        }
        val tokens = normalized.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return featureIndex.take(limit)

        return featureIndex
            .mapNotNull { entry ->
                val score = scoreEntry(entry, normalized, tokens)
                if (score > 0) entry to score else null
            }
            .sortedWith(compareByDescending<Pair<FeatureSearchEntry, Int>> { it.second }.thenBy { it.first.title })
            .take(limit)
            .map { it.first }
    }

    private fun scoreEntry(
        entry: FeatureSearchEntry,
        fullQuery: String,
        tokens: List<String>
    ): Int {
        val titleLower = entry.title.lowercase()
        val subtitleLower = entry.subtitle.lowercase()
        val categoryLower = entry.category.lowercase()
        val keywordsLower = entry.keywords.map { it.lowercase() }

        var totalScore = 0
        if (titleLower == fullQuery) totalScore += 120
        else if (titleLower.startsWith(fullQuery)) totalScore += 90
        else if (titleLower.contains(fullQuery)) totalScore += 60

        for (token in tokens) {
            var tokenScore = 0
            if (titleLower.startsWith(token)) tokenScore = maxOf(tokenScore, 45)
            else if (titleLower.contains(token)) tokenScore = maxOf(tokenScore, 35)

            for (kw in keywordsLower) {
                if (kw == token) tokenScore = maxOf(tokenScore, 40)
                else if (kw.startsWith(token)) tokenScore = maxOf(tokenScore, 30)
                else if (kw.contains(token)) tokenScore = maxOf(tokenScore, 20)
            }

            if (subtitleLower.contains(token)) tokenScore = maxOf(tokenScore, 15)
            if (categoryLower.contains(token)) tokenScore = maxOf(tokenScore, 10)

            if (tokenScore == 0) {
                return 0
            }
            totalScore += tokenScore
        }
        return totalScore
    }

    private fun buildHint(type: FrictionHintType, context: FrictionContext): SmartHelpHint {
        return when (type) {
            FrictionHintType.MISSING_PERMISSION -> {
                val permName = context.missingPermissionLabel?.takeIf { it.isNotBlank() }
                    ?: "nearby device permissions"
                SmartHelpHint(
                    type = type,
                    title = strings.get(BridgeVocabKey.HINT_MISSING_PERMISSION_TITLE),
                    message = strings.format(BridgeVocabKey.HINT_MISSING_PERMISSION_BODY, permName),
                    actionLabel = strings.get(BridgeVocabKey.HINT_MISSING_PERMISSION_ACTION),
                    targetRoute = "readiness"
                )
            }
            FrictionHintType.STALLED_BT_TRANSFER -> SmartHelpHint(
                type = type,
                title = strings.get(BridgeVocabKey.HINT_STALLED_BT_TITLE),
                message = strings.get(BridgeVocabKey.HINT_STALLED_BT_BODY),
                actionLabel = strings.get(BridgeVocabKey.HINT_STALLED_BT_ACTION),
                targetRoute = "devices"
            )
            FrictionHintType.SINGLE_RADIO_HOTSPOT_WIFI_PAUSE -> SmartHelpHint(
                type = type,
                title = strings.get(BridgeVocabKey.HINT_HOTSPOT_WIFI_PAUSE_TITLE),
                message = strings.get(BridgeVocabKey.HINT_HOTSPOT_WIFI_PAUSE_BODY),
                actionLabel = strings.get(BridgeVocabKey.HINT_HOTSPOT_WIFI_PAUSE_ACTION),
                targetRoute = null
            )
            FrictionHintType.UNREACHABLE_PEER -> {
                val peerLabel = context.peerName?.takeIf { it.isNotBlank() } ?: "your other device"
                SmartHelpHint(
                    type = type,
                    title = strings.format(BridgeVocabKey.HINT_UNREACHABLE_PEER_TITLE, peerLabel),
                    message = strings.get(BridgeVocabKey.HINT_UNREACHABLE_PEER_BODY),
                    actionLabel = strings.get(BridgeVocabKey.HINT_UNREACHABLE_PEER_ACTION),
                    targetRoute = "devices"
                )
            }
        }
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS: Long = 24L * 60L * 60L * 1000L
        const val BT_STALL_DURATION_THRESHOLD_MS: Long = 8_000L
        const val BT_STALL_BYTES_PER_SEC_THRESHOLD: Long = 2_048L
        const val UNREACHABLE_PEER_THRESHOLD_MS: Long = 10_000L

        private val WHITESPACE_REGEX = Regex("\\s+")

        fun defaultFeatureIndex(): List<FeatureSearchEntry> = listOf(
            FeatureSearchEntry(
                id = "qr_pairing",
                title = "Pair a New Device with QR",
                subtitle = "Scan or show a code to link two phones or a tablet",
                category = "Devices",
                keywords = listOf("pair", "connect", "qr", "code", "scan", "new device", "add"),
                destinationRoute = "devices/qr_pair"
            ),
            FeatureSearchEntry(
                id = "usb_fast_transfer",
                title = "USB Cable High-Speed Link",
                subtitle = "Plug in a USB-C cable for gigabit file transfers",
                category = "Devices",
                keywords = listOf("usb", "cable", "wired", "fast", "speed", "otg", "20gb"),
                destinationRoute = "devices/usb"
            ),
            FeatureSearchEntry(
                id = "hotspot_bridge",
                title = "Hotspot Bridge (No Router Needed)",
                subtitle = "Link devices directly when Wi-Fi isn't available",
                category = "Devices",
                keywords = listOf("hotspot", "tether", "offline", "no wifi", "ap", "travel"),
                destinationRoute = "devices/hotspot"
            ),
            FeatureSearchEntry(
                id = "multi_speaker_beatsync",
                title = "Multi-Speaker Audio (BeatSync)",
                subtitle = "Play music in sync across multiple phones and tablets",
                category = "Studio",
                keywords = listOf("speaker", "music", "audio", "sync", "party", "surround", "beatsync"),
                destinationRoute = "studio/audio"
            ),
            FeatureSearchEntry(
                id = "universal_cast",
                title = "Screen & Media Cast",
                subtitle = "Mirror your screen or video to another device",
                category = "Studio",
                keywords = listOf("cast", "mirror", "screen", "display", "video", "tv"),
                destinationRoute = "studio/cast"
            ),
            FeatureSearchEntry(
                id = "calls_and_dialer",
                title = "Answer Calls on Either Device",
                subtitle = "Make or pick up phone calls from your secondary device",
                category = "Phone",
                keywords = listOf("call", "phone", "dialer", "ring", "voice", "answer"),
                destinationRoute = "comms/calls"
            ),
            FeatureSearchEntry(
                id = "notification_mirroring",
                title = "Notification Mirroring & App Filter",
                subtitle = "Choose which apps send alerts to your linked device",
                category = "Phone",
                keywords = listOf("notifications", "alerts", "filter", "messages", "apps", "otp"),
                destinationRoute = "comms/notifications"
            ),
            FeatureSearchEntry(
                id = "quick_share_clipboard",
                title = "Shared Clipboard & Quick Share",
                subtitle = "Copy text on one device and paste it on the other",
                category = "Files",
                keywords = listOf("clipboard", "copy", "paste", "share", "text", "links"),
                destinationRoute = "files/quick_share"
            ),
            FeatureSearchEntry(
                id = "remote_file_browser",
                title = "Browse & Download Files",
                subtitle = "Open folders on your other device without cables",
                category = "Files",
                keywords = listOf("files", "folders", "photos", "videos", "download", "browse"),
                destinationRoute = "files/browser"
            ),
            FeatureSearchEntry(
                id = "banking_privacy_pause",
                title = "Banking App Privacy Pause",
                subtitle = "Automatically pauses sharing when a banking app opens",
                category = "Privacy",
                keywords = listOf("bank", "banking", "privacy", "pause", "security", "hide"),
                destinationRoute = "settings/privacy"
            ),
            FeatureSearchEntry(
                id = "pocket_mode",
                title = "Pocket & Battery Saver Mode",
                subtitle = "Dims activity and saves power when your phone is in a bag",
                category = "Battery",
                keywords = listOf("pocket", "backpack", "bag", "battery", "power", "eco", "save"),
                destinationRoute = "settings/power"
            ),
            FeatureSearchEntry(
                id = "permissions_readiness",
                title = "Check Permissions & Readiness",
                subtitle = "Fix missing Bluetooth, Wi-Fi, or notification access",
                category = "Help",
                keywords = listOf("permission", "fix", "troubleshoot", "ready", "setup", "not working"),
                destinationRoute = "readiness"
            )
        )
    }
}
