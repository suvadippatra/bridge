package com.omni.bridge

import java.util.Locale

/**
 * Stable vocabulary keys for Bridge's plain-English, Apple-simple UI and notification copy.
 *
 * Each entry binds:
 * - [key]: Stable dot-delimited identifier for analytics, tests, and cross-module references.
 * - [defaultText]: Plain-English fallback used in previews and pure JVM unit tests without a Context.
 */
enum class BridgeVocabKey(
    val key: String,
    val defaultText: String
) {
    // Core navigation & status
    DEVICES("nav.devices", "Devices"),
    NEARBY_DEVICES("nav.nearby_devices", "Nearby Devices"),
    CONNECTED("status.connected", "Connected"),
    CONNECTING("status.connecting", "Connecting…"),
    RECONNECTING("status.reconnecting", "Reconnecting…"),
    READY("status.ready", "Ready"),
    PAUSED("status.paused", "Paused"),
    OFFLINE("status.offline", "Not Connected"),

    // Casual connection monitor labels
    CONNECTION_WIFI_STRONG("connection.wifi_strong", "Wi-Fi · Strong"),
    CONNECTION_WIFI_GOOD("connection.wifi_good", "Wi-Fi · Good"),
    CONNECTION_BLUETOOTH_ECO("connection.bluetooth_eco", "Bluetooth Eco"),
    CONNECTION_USB_CABLE("connection.usb_cable", "USB Cable"),
    CONNECTION_HOTSPOT("connection.hotspot", "Hotspot Bridge"),
    CONNECTION_DIRECT("connection.direct", "Direct Wi-Fi"),
    SWITCH_BANNER_WIFI_TO_USB(
        "connection.switch_banner_wifi_to_usb",
        "USB cable detected — switch for faster transfers"
    ),
    SWITCH_BANNER_BT_TO_WIFI(
        "connection.switch_banner_bt_to_wifi",
        "Wi-Fi available — switch for smoother audio and files"
    ),
    SWITCH_BANNER_GENERIC(
        "connection.switch_banner_generic",
        "A faster connection is ready"
    ),
    SWITCH_ACTION("connection.switch_action", "Switch"),

    // Pro connection monitor labels
    PRO_MONITOR_TITLE("pro.monitor_title", "Link Telemetry"),
    PRO_TX("pro.tx", "TX"),
    PRO_RX("pro.rx", "RX"),
    PRO_JITTER("pro.jitter", "JITTER"),
    PRO_DROPS("pro.drops", "DROPS"),
    PRO_ESCALATION_LOG("pro.escalation_log", "Escalation Log"),
    PRO_NO_EVENTS("pro.no_events", "No recent transport switches"),

    // Background status pill
    BG_ERROR_TITLE("bg_status.error_title", "Connection needs attention"),
    BG_ERROR_SUBTITLE("bg_status.error_subtitle", "Tap to check device link"),
    BG_BANKING_PAUSE_TITLE("bg_status.banking_pause_title", "Paused for privacy"),
    BG_BANKING_PAUSE_SUBTITLE(
        "bg_status.banking_pause_subtitle",
        "Banking or sensitive app is open"
    ),
    BG_AUTO_HEAL_TITLE("bg_status.auto_heal_title", "Restoring connection…"),
    BG_AUTO_HEAL_SUBTITLE(
        "bg_status.auto_heal_subtitle",
        "Reconnecting automatically"
    ),
    BG_POCKET_MODE_TITLE("bg_status.pocket_mode_title", "Pocket Mode active"),
    BG_POCKET_MODE_SUBTITLE(
        "bg_status.pocket_mode_subtitle",
        "Screen and transfers dimmed to save battery"
    ),

    // Link load badge
    LINK_LOAD_IDLE("link_load.idle", "IDLE"),
    LINK_LOAD_LIGHT("link_load.light", "LIGHT"),
    LINK_LOAD_BUSY("link_load.busy", "BUSY"),
    LINK_LOAD_SATURATED("link_load.saturated", "MAX"),

    // Smart help hints
    HINT_STALLED_BT_TITLE(
        "smart_help.stalled_bt_title",
        "Bluetooth transfer is slow"
    ),
    HINT_STALLED_BT_BODY(
        "smart_help.stalled_bt_body",
        "Large files move much faster over Wi-Fi or a USB cable."
    ),
    HINT_STALLED_BT_ACTION(
        "smart_help.stalled_bt_action",
        "Switch to Wi-Fi"
    ),
    HINT_HOTSPOT_WIFI_PAUSE_TITLE(
        "smart_help.hotspot_wifi_pause_title",
        "Wi-Fi paused for Hotspot"
    ),
    HINT_HOTSPOT_WIFI_PAUSE_BODY(
        "smart_help.hotspot_wifi_pause_body",
        "Your phone shares one Wi-Fi radio, so normal Wi-Fi pauses while Hotspot Bridge is on."
    ),
    HINT_HOTSPOT_WIFI_PAUSE_ACTION(
        "smart_help.hotspot_wifi_pause_action",
        "Got it"
    ),
    HINT_MISSING_PERMISSION_TITLE(
        "smart_help.missing_permission_title",
        "A permission is needed"
    ),
    HINT_MISSING_PERMISSION_BODY(
        "smart_help.missing_permission_body",
        "Bridge needs %1\$s to keep this feature working smoothly."
    ),
    HINT_MISSING_PERMISSION_ACTION(
        "smart_help.missing_permission_action",
        "Review Permissions"
    ),
    HINT_UNREACHABLE_PEER_TITLE(
        "smart_help.unreachable_peer_title",
        "Can't reach %1\$s"
    ),
    HINT_UNREACHABLE_PEER_BODY(
        "smart_help.unreachable_peer_body",
        "Make sure both devices are awake and nearby, or tap to reconnect."
    ),
    HINT_UNREACHABLE_PEER_ACTION(
        "smart_help.unreachable_peer_action",
        "Reconnect"
    ),
    SMART_HELP_DISMISS("smart_help.dismiss", "Dismiss"),

    // Notifications
    NOTIF_SERVICE_ACTIVE_TITLE(
        "notif.service_active_title",
        "Bridge is ready"
    ),
    NOTIF_SERVICE_CONNECTED_BODY(
        "notif.service_connected_body",
        "Connected to %1\$s via %2\$s"
    ),
    NOTIF_SERVICE_SEARCHING_BODY(
        "notif.service_searching_body",
        "Looking for your saved devices nearby…"
    ),
    NOTIF_SERVICE_POCKET_PAUSED_BODY(
        "notif.service_pocket_paused_body",
        "Pocket Mode active · Saving battery"
    ),
    NOTIF_SERVICE_BANKING_PAUSED_BODY(
        "notif.service_banking_paused_body",
        "Sharing paused while a banking app is open"
    );

    companion object {
        private val byKey: Map<String, BridgeVocabKey> = entries.associateBy { it.key }

        fun fromKey(key: String): BridgeVocabKey? = byKey[key]
    }
}

/**
 * Abstraction for resolving [BridgeVocabKey] values so UI components, services, and engines
 * remain testable without an Android [android.content.Context].
 */
interface BridgeStringProvider {
    fun get(key: BridgeVocabKey): String
    fun format(key: BridgeVocabKey, vararg args: Any): String
}

/**
 * Pure JVM / Compose Preview implementation backed by [BridgeVocabKey.defaultText].
 */
object DefaultBridgeStringProvider : BridgeStringProvider {
    override fun get(key: BridgeVocabKey): String = key.defaultText

    override fun format(key: BridgeVocabKey, vararg args: Any): String {
        return if (args.isEmpty()) {
            key.defaultText
        } else {
            runCatching { String.format(Locale.US, key.defaultText, *args) }
                .getOrElse { key.defaultText }
        }
    }
}

/**
 * Convenience helpers for mapping low-level transport states into Apple-simple vocabulary.
 */
object BridgeVocabulary {
    fun casualTransportLabel(
        transport: TransportType,
        isWifiSignalStrong: Boolean = true,
        isUsbConnected: Boolean = false,
        strings: BridgeStringProvider = DefaultBridgeStringProvider
    ): String {
        if (isUsbConnected) {
            return strings.get(BridgeVocabKey.CONNECTION_USB_CABLE)
        }
        return when (transport) {
            TransportType.LAN_MDNS -> strings.get(
                if (isWifiSignalStrong) BridgeVocabKey.CONNECTION_WIFI_STRONG
                else BridgeVocabKey.CONNECTION_WIFI_GOOD
            )
            TransportType.WIFI_DIRECT -> strings.get(BridgeVocabKey.CONNECTION_DIRECT)
            TransportType.HOTSPOT_AP -> strings.get(BridgeVocabKey.CONNECTION_HOTSPOT)
            TransportType.BLUETOOTH_RFCOMM,
            TransportType.BLE_GATT -> strings.get(BridgeVocabKey.CONNECTION_BLUETOOTH_ECO)
            TransportType.NONE -> strings.get(BridgeVocabKey.OFFLINE)
        }
    }
}
