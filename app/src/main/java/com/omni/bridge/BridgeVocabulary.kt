package com.omni.bridge

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes

/**
 * Android resource-backed implementation mapping [BridgeVocabKey] to `R.string.*`.
 * Falls back safely to [DefaultBridgeStringProvider] if a resource cannot be resolved.
 */
class AndroidBridgeStringProvider(context: Context) : BridgeStringProvider {
    private val appContext: Context = context.applicationContext ?: context

    @StringRes
    private fun stringResFor(key: BridgeVocabKey): Int = when (key) {
        BridgeVocabKey.DEVICES -> R.string.bridge_vocab_devices
        BridgeVocabKey.NEARBY_DEVICES -> R.string.bridge_vocab_nearby_devices
        BridgeVocabKey.CONNECTED -> R.string.bridge_vocab_connected
        BridgeVocabKey.CONNECTING -> R.string.bridge_vocab_connecting
        BridgeVocabKey.RECONNECTING -> R.string.bridge_vocab_reconnecting
        BridgeVocabKey.READY -> R.string.bridge_vocab_ready
        BridgeVocabKey.PAUSED -> R.string.bridge_vocab_paused
        BridgeVocabKey.OFFLINE -> R.string.bridge_vocab_offline
        BridgeVocabKey.CONNECTION_WIFI_STRONG -> R.string.bridge_vocab_connection_wifi_strong
        BridgeVocabKey.CONNECTION_WIFI_GOOD -> R.string.bridge_vocab_connection_wifi_good
        BridgeVocabKey.CONNECTION_BLUETOOTH_ECO -> R.string.bridge_vocab_connection_bluetooth_eco
        BridgeVocabKey.CONNECTION_USB_CABLE -> R.string.bridge_vocab_connection_usb_cable
        BridgeVocabKey.CONNECTION_HOTSPOT -> R.string.bridge_vocab_connection_hotspot
        BridgeVocabKey.CONNECTION_DIRECT -> R.string.bridge_vocab_connection_direct
        BridgeVocabKey.SWITCH_BANNER_WIFI_TO_USB -> R.string.bridge_vocab_switch_banner_wifi_to_usb
        BridgeVocabKey.SWITCH_BANNER_BT_TO_WIFI -> R.string.bridge_vocab_switch_banner_bt_to_wifi
        BridgeVocabKey.SWITCH_BANNER_GENERIC -> R.string.bridge_vocab_switch_banner_generic
        BridgeVocabKey.SWITCH_ACTION -> R.string.bridge_vocab_switch_action
        BridgeVocabKey.PRO_MONITOR_TITLE -> R.string.bridge_vocab_pro_monitor_title
        BridgeVocabKey.PRO_TX -> R.string.bridge_vocab_pro_tx
        BridgeVocabKey.PRO_RX -> R.string.bridge_vocab_pro_rx
        BridgeVocabKey.PRO_JITTER -> R.string.bridge_vocab_pro_jitter
        BridgeVocabKey.PRO_DROPS -> R.string.bridge_vocab_pro_drops
        BridgeVocabKey.PRO_ESCALATION_LOG -> R.string.bridge_vocab_pro_escalation_log
        BridgeVocabKey.PRO_NO_EVENTS -> R.string.bridge_vocab_pro_no_events
        BridgeVocabKey.BG_ERROR_TITLE -> R.string.bridge_status_error_title
        BridgeVocabKey.BG_ERROR_SUBTITLE -> R.string.bridge_status_error_subtitle
        BridgeVocabKey.BG_BANKING_PAUSE_TITLE -> R.string.bridge_status_banking_pause_title
        BridgeVocabKey.BG_BANKING_PAUSE_SUBTITLE -> R.string.bridge_status_banking_pause_subtitle
        BridgeVocabKey.BG_AUTO_HEAL_TITLE -> R.string.bridge_status_auto_heal_title
        BridgeVocabKey.BG_AUTO_HEAL_SUBTITLE -> R.string.bridge_status_auto_heal_subtitle
        BridgeVocabKey.BG_POCKET_MODE_TITLE -> R.string.bridge_status_pocket_mode_title
        BridgeVocabKey.BG_POCKET_MODE_SUBTITLE -> R.string.bridge_status_pocket_mode_subtitle
        BridgeVocabKey.LINK_LOAD_IDLE -> R.string.bridge_link_load_idle
        BridgeVocabKey.LINK_LOAD_LIGHT -> R.string.bridge_link_load_light
        BridgeVocabKey.LINK_LOAD_BUSY -> R.string.bridge_link_load_busy
        BridgeVocabKey.LINK_LOAD_SATURATED -> R.string.bridge_link_load_saturated
        BridgeVocabKey.HINT_STALLED_BT_TITLE -> R.string.smart_help_hint_stalled_bt_title
        BridgeVocabKey.HINT_STALLED_BT_BODY -> R.string.smart_help_hint_stalled_bt_body
        BridgeVocabKey.HINT_STALLED_BT_ACTION -> R.string.smart_help_hint_stalled_bt_action
        BridgeVocabKey.HINT_HOTSPOT_WIFI_PAUSE_TITLE -> R.string.smart_help_hint_hotspot_wifi_pause_title
        BridgeVocabKey.HINT_HOTSPOT_WIFI_PAUSE_BODY -> R.string.smart_help_hint_hotspot_wifi_pause_body
        BridgeVocabKey.HINT_HOTSPOT_WIFI_PAUSE_ACTION -> R.string.smart_help_hint_hotspot_wifi_pause_action
        BridgeVocabKey.HINT_MISSING_PERMISSION_TITLE -> R.string.smart_help_hint_missing_permission_title
        BridgeVocabKey.HINT_MISSING_PERMISSION_BODY -> R.string.smart_help_hint_missing_permission_body
        BridgeVocabKey.HINT_MISSING_PERMISSION_ACTION -> R.string.smart_help_hint_missing_permission_action
        BridgeVocabKey.HINT_UNREACHABLE_PEER_TITLE -> R.string.smart_help_hint_unreachable_peer_title
        BridgeVocabKey.HINT_UNREACHABLE_PEER_BODY -> R.string.smart_help_hint_unreachable_peer_body
        BridgeVocabKey.HINT_UNREACHABLE_PEER_ACTION -> R.string.smart_help_hint_unreachable_peer_action
        BridgeVocabKey.SMART_HELP_DISMISS -> R.string.smart_help_dismiss
        BridgeVocabKey.NOTIF_SERVICE_ACTIVE_TITLE -> R.string.notif_service_active_title
        BridgeVocabKey.NOTIF_SERVICE_CONNECTED_BODY -> R.string.notif_service_connected_body
        BridgeVocabKey.NOTIF_SERVICE_SEARCHING_BODY -> R.string.notif_service_searching_body
        BridgeVocabKey.NOTIF_SERVICE_POCKET_PAUSED_BODY -> R.string.notif_service_pocket_paused_body
        BridgeVocabKey.NOTIF_SERVICE_BANKING_PAUSED_BODY -> R.string.notif_service_banking_paused_body
    }

    override fun get(key: BridgeVocabKey): String {
        return try {
            appContext.getString(stringResFor(key))
        } catch (_: Resources.NotFoundException) {
            DefaultBridgeStringProvider.get(key)
        }
    }

    override fun format(key: BridgeVocabKey, vararg args: Any): String {
        if (args.isEmpty()) return get(key)
        return try {
            appContext.getString(stringResFor(key), *args)
        } catch (_: Resources.NotFoundException) {
            DefaultBridgeStringProvider.format(key, *args)
        }
    }
}
