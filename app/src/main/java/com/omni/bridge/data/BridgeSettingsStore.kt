package com.omni.bridge.data

import android.content.Context
import android.content.SharedPreferences
import com.omni.bridge.AudioEqPreset
import com.omni.bridge.AudioQualityPreset
import com.omni.bridge.HeadphoneRoutingMode
import com.omni.bridge.PacketCodec
import com.omni.bridge.PeerAccessPermission
import com.omni.bridge.PeerAccessPermissions
import com.omni.bridge.PowerSavingModules
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.TopologyMode
import com.omni.bridge.audioaccessory.SavedAudioAccessory
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.MaterialThemePalette
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

enum class DeviceFormFactor(val label: String) {
    PHONE("Phone"),
    TABLET("Tablet")
}

enum class ConnectionPriority(val label: String) {
    WIFI_HOTSPOT_FIRST("Wi-Fi / Hotspot"),
    WIFI_DIRECT_FIRST("Wi-Fi Direct"),
    BLUETOOTH_LOW_POWER("BT Low Power")
}

enum class NotificationFilterMode(val label: String) {
    ALL_APPS("All Apps"),
    CHOOSE_APPS("Selected Only"),
    EXCLUDE_FROM_CHOSEN("Hide Selected"),
    DISABLED("Paused")
}

data class AudioCalibrationSettings(
    val actionDelayMs: Long = DEFAULT_ACTION_DELAY_MS,
    val masterSpeakerDelayMs: Long = DEFAULT_MASTER_SPEAKER_DELAY_MS,
    val perDeviceOffsetMap: Map<String, Long> = emptyMap()
) {
    companion object {
        const val DEFAULT_ACTION_DELAY_MS = 60L
        const val DEFAULT_MASTER_SPEAKER_DELAY_MS = 45L
    }
}

@Serializable
data class NotificationCustomizationConfig(
    val showDeviceName: Boolean = true,
    val showBatteryPercent: Boolean = false,
    val showConnectionAndSpeed: Boolean = false,
    val showActiveFeatures: Boolean = false,
    val lockScreenPrivacyPrivate: Boolean = true
)

fun buildBridgeServiceNotificationText(
    config: NotificationCustomizationConfig,
    deviceName: String? = null,
    batteryPercent: Int? = null,
    connectionLabel: String? = null,
    transferSpeedLabel: String? = null,
    activeFeatures: List<String> = emptyList(),
    fallbackText: String = "Bridge service active"
): String {
    val parts = mutableListOf<String>()
    if (config.showDeviceName && !deviceName.isNullOrBlank()) {
        parts.add(deviceName.trim())
    }
    if (config.showBatteryPercent && batteryPercent != null) {
        parts.add("${batteryPercent.coerceIn(0, 100)}%")
    }
    if (config.showConnectionAndSpeed) {
        val connParts = listOfNotNull(
            connectionLabel?.trim()?.ifEmpty { null },
            transferSpeedLabel?.trim()?.ifEmpty { null }
        )
        if (connParts.isNotEmpty()) {
            parts.add(connParts.joinToString(" "))
        }
    }
    if (config.showActiveFeatures && activeFeatures.isNotEmpty()) {
        val cleanFeatures = activeFeatures.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanFeatures.isNotEmpty()) {
            parts.add(cleanFeatures.joinToString(", "))
        }
    }
    return if (parts.isEmpty()) fallbackText else parts.joinToString(" • ")
}

/**
 * Persistent SharedPreferences ("bridge_settings") store backing hardware,
 * topology mode, routing, power module, audio calibration, file transfer privacy,
 * dual-SIM selection, and UI preference state.
 */
class BridgeSettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        runLegacySavedRecordsResetIfNeeded()
    }

    private val _deviceFormFactor = MutableStateFlow(
        detectFormFactor(context.resources.configuration.smallestScreenWidthDp)
    )
    val deviceFormFactor: StateFlow<DeviceFormFactor> = _deviceFormFactor.asStateFlow()

    private val _topologyMode = MutableStateFlow(
        readEnum(KEY_TOPOLOGY_MODE, TopologyMode.SIMULTANEOUS)
    )
    val topologyMode: StateFlow<TopologyMode> = _topologyMode.asStateFlow()

    private val _savedPeers = MutableStateFlow(readSavedPeers())
    val savedPeers: StateFlow<List<SavedPeerRecord>> = _savedPeers.asStateFlow()

    private val _defaultAccessPermissions = MutableStateFlow(
        PeerAccessPermissions(
            allowCalls = prefs.getBoolean(KEY_DEFAULT_ALLOW_CALLS, true),
            allowContacts = prefs.getBoolean(KEY_DEFAULT_ALLOW_CONTACTS, true),
            allowSms = prefs.getBoolean(KEY_DEFAULT_ALLOW_SMS, true),
            allowFiles = prefs.getBoolean(KEY_DEFAULT_ALLOW_FILES, true)
        )
    )
    val defaultAccessPermissions: StateFlow<PeerAccessPermissions> = _defaultAccessPermissions.asStateFlow()

    private val _showAllDiscoveryRoles = MutableStateFlow(
        prefs.getBoolean(KEY_SHOW_ALL_DISCOVERY_ROLES, true)
    )
    val showAllDiscoveryRoles: StateFlow<Boolean> = _showAllDiscoveryRoles.asStateFlow()

    private val _savedAudioAccessories = MutableStateFlow(readSavedAudioAccessories())
    val savedAudioAccessories: StateFlow<List<SavedAudioAccessory>> = _savedAudioAccessories.asStateFlow()

    fun resolvePrimarySavedPeer(): SavedPeerRecord? = _savedPeers.value.firstOrNull()

    private val _allowHotspotPasswordSharing = MutableStateFlow(
        prefs.getBoolean(KEY_ALLOW_HOTSPOT_PASSWORD_SHARING, false)
    )
    val allowHotspotPasswordSharing: StateFlow<Boolean> = _allowHotspotPasswordSharing.asStateFlow()

    private val _mirrorAllNotifications = MutableStateFlow(
        prefs.getBoolean(KEY_MIRROR_ALL_NOTIFICATIONS, false)
    )
    val mirrorAllNotifications: StateFlow<Boolean> = _mirrorAllNotifications.asStateFlow()

    private val _notificationFilterMode = MutableStateFlow(
        readEnum(KEY_NOTIFICATION_FILTER_MODE, NotificationFilterMode.CHOOSE_APPS)
    )
    val notificationFilterMode: StateFlow<NotificationFilterMode> = _notificationFilterMode.asStateFlow()

    private val _allowedNotificationPackages = MutableStateFlow(
        prefs.getStringSet(KEY_ALLOWED_NOTIFICATION_PACKAGES, emptySet())?.toSet() ?: emptySet()
    )
    val allowedNotificationPackages: StateFlow<Set<String>> = _allowedNotificationPackages.asStateFlow()

    private val _hiddenNotificationPackages = MutableStateFlow(
        prefs.getStringSet(KEY_HIDDEN_NOTIFICATION_PACKAGES, emptySet())?.toSet() ?: emptySet()
    )
    val hiddenNotificationPackages: StateFlow<Set<String>> = _hiddenNotificationPackages.asStateFlow()

    private val _connectionPriority = MutableStateFlow(
        readEnum(KEY_CONNECTION_PRIORITY, ConnectionPriority.WIFI_HOTSPOT_FIRST)
    )
    val connectionPriority: StateFlow<ConnectionPriority> = _connectionPriority.asStateFlow()

    private val _headphoneRoutingMode = MutableStateFlow(
        readEnum(KEY_HEADPHONE_ROUTING_MODE, HeadphoneRoutingMode.MULTIPOINT)
    )
    val headphoneRoutingMode: StateFlow<HeadphoneRoutingMode> = _headphoneRoutingMode.asStateFlow()

    private val _savedHeadphoneMac = MutableStateFlow(
        prefs.getString(KEY_SAVED_HEADPHONE_MAC, "").orEmpty()
    )
    val savedHeadphoneMac: StateFlow<String> = _savedHeadphoneMac.asStateFlow()

    private val _powerModules = MutableStateFlow(readPowerModules())
    val powerModules: StateFlow<PowerSavingModules> = _powerModules.asStateFlow()

    private val _audioCalibration = MutableStateFlow(readAudioCalibration())
    val audioCalibration: StateFlow<AudioCalibrationSettings> = _audioCalibration.asStateFlow()

    private val _dismissedPreFlightBanner = MutableStateFlow(
        prefs.getBoolean(KEY_DISMISSED_PREFLIGHT_BANNER, false)
    )
    val dismissedPreFlightBanner: StateFlow<Boolean> = _dismissedPreFlightBanner.asStateFlow()

    private val _dismissedCommsCapabilityNotice = MutableStateFlow(
        prefs.getBoolean(KEY_DISMISSED_COMMS_CAPABILITY_NOTICE, false)
    )
    val dismissedCommsCapabilityNotice: StateFlow<Boolean> =
        _dismissedCommsCapabilityNotice.asStateFlow()

    private val _dismissedFilesStorageNotice = MutableStateFlow(
        prefs.getBoolean(KEY_DISMISSED_FILES_STORAGE_NOTICE, false)
    )
    val dismissedFilesStorageNotice: StateFlow<Boolean> =
        _dismissedFilesStorageNotice.asStateFlow()

    private val _dismissedDialerInfoNotice = MutableStateFlow(
        prefs.getBoolean(KEY_DISMISSED_DIALER_INFO_NOTICE, false)
    )
    val dismissedDialerInfoNotice: StateFlow<Boolean> =
        _dismissedDialerInfoNotice.asStateFlow()

    private val _dismissedNotificationsInfoNotice = MutableStateFlow(
        prefs.getBoolean(KEY_DISMISSED_NOTIFICATIONS_INFO_NOTICE, false)
    )
    val dismissedNotificationsInfoNotice: StateFlow<Boolean> =
        _dismissedNotificationsInfoNotice.asStateFlow()

    private val _dismissedAudioInfoNotice = MutableStateFlow(
        prefs.getBoolean(KEY_DISMISSED_AUDIO_INFO_NOTICE, false)
    )
    val dismissedAudioInfoNotice: StateFlow<Boolean> =
        _dismissedAudioInfoNotice.asStateFlow()

    private val _developerDiagnosticsEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_DEVELOPER_DIAGNOSTICS_ENABLED, false)
    )
    val developerDiagnosticsEnabled: StateFlow<Boolean> =
        _developerDiagnosticsEnabled.asStateFlow()

    private val _showDeviceLatencyTelemetry = MutableStateFlow(
        prefs.getBoolean(KEY_SHOW_DEVICE_LATENCY_TELEMETRY, false)
    )
    val showDeviceLatencyTelemetry: StateFlow<Boolean> =
        _showDeviceLatencyTelemetry.asStateFlow()

    private val _themeMode = MutableStateFlow(readEnum(KEY_THEME_MODE, AppThemeMode.NIGHT))
    val themeMode: StateFlow<AppThemeMode> = _themeMode.asStateFlow()

    private val _fontPreset = MutableStateFlow(readEnum(KEY_FONT_PRESET, AppFontPreset.PREMIUM))
    val fontPreset: StateFlow<AppFontPreset> = _fontPreset.asStateFlow()

    private val _dynamicColor = MutableStateFlow(prefs.getBoolean(KEY_DYNAMIC_COLOR, true))
    val dynamicColor: StateFlow<Boolean> = _dynamicColor.asStateFlow()

    private val _materialPalette = MutableStateFlow(
        readEnum(KEY_MATERIAL_PALETTE, MaterialThemePalette.COBALT_BRIDGE)
    )
    val materialPalette: StateFlow<MaterialThemePalette> = _materialPalette.asStateFlow()

    private val _hotspotAutoWakeEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_HOTSPOT_AUTO_WAKE_ENABLED, true)
    )
    val hotspotAutoWakeEnabled: StateFlow<Boolean> = _hotspotAutoWakeEnabled.asStateFlow()

    private val _lanHttpPortalEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_LAN_HTTP_PORTAL_ENABLED, false)
    )
    val lanHttpPortalEnabled: StateFlow<Boolean> = _lanHttpPortalEnabled.asStateFlow()

    private val _backpackSpeakerFirewallEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_BACKPACK_SPEAKER_FIREWALL_ENABLED, true)
    )
    val backpackSpeakerFirewallEnabled: StateFlow<Boolean> =
        _backpackSpeakerFirewallEnabled.asStateFlow()

    private val _hasCompletedPermissionOnboarding = MutableStateFlow(
        prefs.getBoolean(KEY_HAS_COMPLETED_PERMISSION_ONBOARDING, false)
    )
    val hasCompletedPermissionOnboarding: StateFlow<Boolean> =
        _hasCompletedPermissionOnboarding.asStateFlow()

    private val _pauseForBankingAppsEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_PAUSE_FOR_BANKING_APPS_ENABLED, true)
    )
    val pauseForBankingAppsEnabled: StateFlow<Boolean> =
        _pauseForBankingAppsEnabled.asStateFlow()

    private val _autoPlayOpenGroupAudio = MutableStateFlow(
        prefs.getBoolean(KEY_AUTO_PLAY_OPEN_GROUP_AUDIO, true)
    )
    val autoPlayOpenGroupAudio: StateFlow<Boolean> =
        _autoPlayOpenGroupAudio.asStateFlow()

    // Phase 2 User-Confirmed Controls:
    // 1. Host control over whether secondary Receiver devices are allowed to start Studio broadcasts
    private val _allowReceiverStudioBroadcast = MutableStateFlow(
        prefs.getBoolean(KEY_ALLOW_RECEIVER_STUDIO_BROADCAST, false)
    )
    val allowReceiverStudioBroadcast: StateFlow<Boolean> =
        _allowReceiverStudioBroadcast.asStateFlow()

    // 2. Incoming File Transfer Confirmation (Default: true = ask for privacy; false = auto-save to Downloads/Bridge)
    private val _requireFileAcceptConfirmation = MutableStateFlow(
        prefs.getBoolean(KEY_REQUIRE_FILE_ACCEPT_CONFIRMATION, true)
    )
    val requireFileAcceptConfirmation: StateFlow<Boolean> =
        _requireFileAcceptConfirmation.asStateFlow()

    // 3. Auto-copy incoming 4-8 digit OTP to clipboard
    private val _autoCopyIncomingOtp = MutableStateFlow(
        prefs.getBoolean(KEY_AUTO_COPY_INCOMING_OTP, false)
    )
    val autoCopyIncomingOtp: StateFlow<Boolean> =
        _autoCopyIncomingOtp.asStateFlow()

    // 4. Two-way notification dismiss sync
    private val _twoWayNotificationDismissSync = MutableStateFlow(
        prefs.getBoolean(KEY_TWO_WAY_NOTIF_DISMISS_SYNC, true)
    )
    val twoWayNotificationDismissSync: StateFlow<Boolean> =
        _twoWayNotificationDismissSync.asStateFlow()

    private val notificationPrefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
            when (changedKey) {
                KEY_MIRROR_ALL_NOTIFICATIONS ->
                    _mirrorAllNotifications.value = prefs.getBoolean(KEY_MIRROR_ALL_NOTIFICATIONS, false)
                KEY_NOTIFICATION_FILTER_MODE ->
                    _notificationFilterMode.value = readEnum(KEY_NOTIFICATION_FILTER_MODE, NotificationFilterMode.CHOOSE_APPS)
                KEY_ALLOWED_NOTIFICATION_PACKAGES ->
                    _allowedNotificationPackages.value = prefs.getStringSet(KEY_ALLOWED_NOTIFICATION_PACKAGES, emptySet())?.toSet() ?: emptySet()
                KEY_HIDDEN_NOTIFICATION_PACKAGES ->
                    _hiddenNotificationPackages.value = prefs.getStringSet(KEY_HIDDEN_NOTIFICATION_PACKAGES, emptySet())?.toSet() ?: emptySet()
                KEY_TWO_WAY_NOTIF_DISMISS_SYNC ->
                    _twoWayNotificationDismissSync.value = prefs.getBoolean(KEY_TWO_WAY_NOTIF_DISMISS_SYNC, true)
                KEY_NOTIFICATION_CUSTOMIZATION_CONFIG ->
                    _notificationCustomizationConfig.value = readNotificationCustomizationConfig()
                KEY_SAVED_PEERS ->
                    _savedPeers.value = readSavedPeers()
                KEY_SAVED_AUDIO_ACCESSORIES ->
                    _savedAudioAccessories.value = readSavedAudioAccessories()
                KEY_SAVED_HEADPHONE_MAC ->
                    _savedHeadphoneMac.value = prefs.getString(KEY_SAVED_HEADPHONE_MAC, "").orEmpty()
                KEY_AUTO_SWITCH_SAME_WIFI ->
                    _autoSwitchSameWifiEnabled.value = prefs.getBoolean(KEY_AUTO_SWITCH_SAME_WIFI, true)
                KEY_CHAT_AUTO_SWITCH_WIFI_FILES ->
                    _chatAutoSwitchWifiForFiles.value = prefs.getBoolean(KEY_CHAT_AUTO_SWITCH_WIFI_FILES, true)
                KEY_CHAT_AUTO_DOWNLOAD_INCOMING_FILES ->
                    _chatAutoDownloadIncomingFiles.value = prefs.getBoolean(KEY_CHAT_AUTO_DOWNLOAD_INCOMING_FILES, true)
            }
        }

    init {
        prefs.registerOnSharedPreferenceChangeListener(notificationPrefsListener)
    }

    // 5. Dual-SIM outgoing preference (-1 = Ask every time when dual SIM, 0 = SIM 1, 1 = SIM 2)
    private val _preferredOutgoingSimSlot = MutableStateFlow(
        prefs.getInt(KEY_PREFERRED_OUTGOING_SIM_SLOT, -1)
    )
    val preferredOutgoingSimSlot: StateFlow<Int> =
        _preferredOutgoingSimSlot.asStateFlow()

    // 6. Studio Local Speaker Monitor (Play on Host too while broadcasting)
    private val _localSpeakerMonitorEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_LOCAL_SPEAKER_MONITOR_ENABLED, true)
    )
    val localSpeakerMonitorEnabled: StateFlow<Boolean> =
        _localSpeakerMonitorEnabled.asStateFlow()

    // 7. Studio Audio Quality & EQ Presets
    private val _audioQualityPreset = MutableStateFlow(
        readEnum(KEY_AUDIO_QUALITY_PRESET, AudioQualityPreset.LOSSLESS_48KHZ)
    )
    val audioQualityPreset: StateFlow<AudioQualityPreset> =
        _audioQualityPreset.asStateFlow()

    private val _audioEqPreset = MutableStateFlow(
        readEnum(KEY_AUDIO_EQ_PRESET, AudioEqPreset.FLAT)
    )
    val audioEqPreset: StateFlow<AudioEqPreset> =
        _audioEqPreset.asStateFlow()

    // 8. Background Auto-Reconnect Default Device & Wake-on-Demand Command Queue
    private val _backgroundAutoReconnectDefault = MutableStateFlow(
        prefs.getBoolean(KEY_BACKGROUND_AUTO_RECONNECT_DEFAULT, true)
    )
    val backgroundAutoReconnectDefault: StateFlow<Boolean> =
        _backgroundAutoReconnectDefault.asStateFlow()

    private val _wakeOnDemandCommandsEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_WAKE_ON_DEMAND_COMMANDS_ENABLED, true)
    )
    val wakeOnDemandCommandsEnabled: StateFlow<Boolean> =
        _wakeOnDemandCommandsEnabled.asStateFlow()

    // 9. Optional Voice Announcements (Caller ID on Receiver, Caller ID on Host Audio Accessories, SMS-to-Voice)
    private val _announceCallerIdOnReceiver = MutableStateFlow(
        prefs.getBoolean(KEY_ANNOUNCE_CALLER_ID_RECEIVER, false)
    )
    val announceCallerIdOnReceiver: StateFlow<Boolean> =
        _announceCallerIdOnReceiver.asStateFlow()

    private val _announceCallerIdOnHostAccessories = MutableStateFlow(
        prefs.getBoolean(KEY_ANNOUNCE_CALLER_ID_HOST_ACCESSORIES, false)
    )
    val announceCallerIdOnHostAccessories: StateFlow<Boolean> =
        _announceCallerIdOnHostAccessories.asStateFlow()

    private val _autoReadIncomingSmsAloud = MutableStateFlow(
        prefs.getBoolean(KEY_AUTO_READ_INCOMING_SMS_ALOUD, false)
    )
    val autoReadIncomingSmsAloud: StateFlow<Boolean> =
        _autoReadIncomingSmsAloud.asStateFlow()

    // 10. Foreground Service Notification Customization & Lock-Screen Privacy
    private val _notificationCustomizationConfig = MutableStateFlow(
        readNotificationCustomizationConfig()
    )
    val notificationCustomizationConfig: StateFlow<NotificationCustomizationConfig> =
        _notificationCustomizationConfig.asStateFlow()

    // 11. Automatic Same-Wi-Fi Upgrade & Chat Instant Wi-Fi File Transfer / Auto-Download
    private val _autoSwitchSameWifiEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_AUTO_SWITCH_SAME_WIFI, true)
    )
    val autoSwitchSameWifiEnabled: StateFlow<Boolean> =
        _autoSwitchSameWifiEnabled.asStateFlow()

    private val _chatAutoSwitchWifiForFiles = MutableStateFlow(
        prefs.getBoolean(KEY_CHAT_AUTO_SWITCH_WIFI_FILES, true)
    )
    val chatAutoSwitchWifiForFiles: StateFlow<Boolean> =
        _chatAutoSwitchWifiForFiles.asStateFlow()

    private val _chatAutoDownloadIncomingFiles = MutableStateFlow(
        prefs.getBoolean(KEY_CHAT_AUTO_DOWNLOAD_INCOMING_FILES, true)
    )
    val chatAutoDownloadIncomingFiles: StateFlow<Boolean> =
        _chatAutoDownloadIncomingFiles.asStateFlow()

    fun setAutoSwitchSameWifiEnabled(enabled: Boolean) {
        _autoSwitchSameWifiEnabled.value = enabled
        prefs.edit().putBoolean(KEY_AUTO_SWITCH_SAME_WIFI, enabled).apply()
    }

    fun setChatAutoSwitchWifiForFiles(enabled: Boolean) {
        _chatAutoSwitchWifiForFiles.value = enabled
        prefs.edit().putBoolean(KEY_CHAT_AUTO_SWITCH_WIFI_FILES, enabled).apply()
    }

    fun setChatAutoDownloadIncomingFiles(enabled: Boolean) {
        _chatAutoDownloadIncomingFiles.value = enabled
        prefs.edit().putBoolean(KEY_CHAT_AUTO_DOWNLOAD_INCOMING_FILES, enabled).apply()
    }

    fun refreshFormFactor(smallestScreenWidthDp: Int) {
        _deviceFormFactor.value = detectFormFactor(smallestScreenWidthDp)
    }

    fun resolveIsHubRole(mode: TopologyMode = _topologyMode.value): Boolean = when (mode) {
        TopologyMode.HOST -> true
        TopologyMode.RECEIVER -> false
        TopologyMode.SIMULTANEOUS -> true
    }

    /**
     * Returns the exact discovery role filter without collapsing SIMULTANEOUS into HOST.
     */
    fun resolveDiscoveryRoleFilter(mode: TopologyMode = _topologyMode.value): TopologyMode = mode

    fun setShowAllDiscoveryRoles(enabled: Boolean) {
        _showAllDiscoveryRoles.value = enabled
        prefs.edit().putBoolean(KEY_SHOW_ALL_DISCOVERY_ROLES, enabled).apply()
    }

    fun setDefaultAccessPermissions(permissions: PeerAccessPermissions) {
        _defaultAccessPermissions.value = permissions
        prefs.edit()
            .putBoolean(KEY_DEFAULT_ALLOW_CALLS, permissions.allowCalls)
            .putBoolean(KEY_DEFAULT_ALLOW_CONTACTS, permissions.allowContacts)
            .putBoolean(KEY_DEFAULT_ALLOW_SMS, permissions.allowSms)
            .putBoolean(KEY_DEFAULT_ALLOW_FILES, permissions.allowFiles)
            .apply()
    }

    fun getPeerAccessPermissions(deviceId: String?): PeerAccessPermissions {
        val raw = deviceId?.trim().orEmpty()
        if (raw.isNotEmpty()) {
            val stripped = when {
                raw.startsWith("bt-in-", ignoreCase = true) -> raw.removePrefix("bt-in-").substringBeforeLast("-")
                raw.startsWith("bt-", ignoreCase = true) -> raw.substring(3)
                raw.startsWith("lan-in-", ignoreCase = true) -> raw.removePrefix("lan-in-").substringBeforeLast("-")
                raw.startsWith("lan-", ignoreCase = true) -> raw.substring(4)
                else -> raw
            }
            val saved = _savedPeers.value.firstOrNull {
                it.deviceId.equals(raw, ignoreCase = true) ||
                    it.deviceId.equals(stripped, ignoreCase = true) ||
                    (it.btMac.isNotBlank() && (it.btMac.equals(raw, ignoreCase = true) || it.btMac.equals(stripped, ignoreCase = true))) ||
                    (it.knownBleMac.isNotBlank() && (it.knownBleMac.equals(raw, ignoreCase = true) || it.knownBleMac.equals(stripped, ignoreCase = true))) ||
                    (!it.lastIp.isNullOrBlank() && (it.lastIp.equals(raw, ignoreCase = true) || it.lastIp.equals(stripped, ignoreCase = true)))
            }
            if (saved != null) return saved.accessPermissions()
        }
        return PeerAccessPermissions(
            allowCalls = false,
            allowContacts = false,
            allowSms = false,
            allowFiles = false
        )
    }

    fun isPermissionAllowedForPeer(deviceId: String?, permission: PeerAccessPermission): Boolean =
        getPeerAccessPermissions(deviceId).isAllowed(permission)

    fun updatePeerAccessPermissions(deviceId: String, permissions: PeerAccessPermissions) {
        val cleanId = deviceId.trim()
        if (cleanId.isEmpty()) return
        val current = _savedPeers.value.toMutableList()
        val idx = current.indexOfFirst { it.deviceId.equals(cleanId, ignoreCase = true) }
        if (idx >= 0) {
            current[idx] = current[idx].copy(
                allowCalls = permissions.allowCalls,
                allowContacts = permissions.allowContacts,
                allowSms = permissions.allowSms,
                allowFiles = permissions.allowFiles
            )
            _savedPeers.value = current
            persistSavedPeers(current)
        }
    }

    fun updatePeerPairwiseSecret(deviceId: String, secretHex: String) {
        val cleanId = deviceId.trim()
        val cleanSecret = secretHex.trim()
        if (cleanId.isEmpty() || cleanSecret.isEmpty()) return
        val current = _savedPeers.value.toMutableList()
        val idx = current.indexOfFirst { it.deviceId.equals(cleanId, ignoreCase = true) }
        if (idx >= 0) {
            current[idx] = current[idx].copy(pairwiseSecretHex = cleanSecret)
            _savedPeers.value = current
            persistSavedPeers(current)
        }
    }

    fun setTopologyMode(mode: TopologyMode) {
        _topologyMode.value = mode
        prefs.edit().putString(KEY_TOPOLOGY_MODE, mode.name).apply()
    }

    fun setBackgroundAutoReconnectDefault(enabled: Boolean) {
        _backgroundAutoReconnectDefault.value = enabled
        prefs.edit().putBoolean(KEY_BACKGROUND_AUTO_RECONNECT_DEFAULT, enabled).apply()
    }

    fun setWakeOnDemandCommandsEnabled(enabled: Boolean) {
        _wakeOnDemandCommandsEnabled.value = enabled
        prefs.edit().putBoolean(KEY_WAKE_ON_DEMAND_COMMANDS_ENABLED, enabled).apply()
    }

    fun setAnnounceCallerIdOnReceiver(enabled: Boolean) {
        _announceCallerIdOnReceiver.value = enabled
        prefs.edit().putBoolean(KEY_ANNOUNCE_CALLER_ID_RECEIVER, enabled).apply()
    }

    fun setAnnounceCallerIdOnHostAccessories(enabled: Boolean) {
        _announceCallerIdOnHostAccessories.value = enabled
        prefs.edit().putBoolean(KEY_ANNOUNCE_CALLER_ID_HOST_ACCESSORIES, enabled).apply()
    }

    fun setAutoReadIncomingSmsAloud(enabled: Boolean) {
        _autoReadIncomingSmsAloud.value = enabled
        prefs.edit().putBoolean(KEY_AUTO_READ_INCOMING_SMS_ALOUD, enabled).apply()
    }

    fun setNotificationCustomizationConfig(config: NotificationCustomizationConfig) {
        _notificationCustomizationConfig.value = config
        val encoded = runCatching { PacketCodec.json.encodeToString(config) }.getOrDefault("{}")
        prefs.edit().putString(KEY_NOTIFICATION_CUSTOMIZATION_CONFIG, encoded).apply()
    }

    fun updateNotificationCustomizationConfig(
        transform: (NotificationCustomizationConfig) -> NotificationCustomizationConfig
    ) {
        setNotificationCustomizationConfig(transform(_notificationCustomizationConfig.value))
    }

    fun setHasCompletedPermissionOnboarding(completed: Boolean) {
        _hasCompletedPermissionOnboarding.value = completed
        prefs.edit().putBoolean(KEY_HAS_COMPLETED_PERMISSION_ONBOARDING, completed).apply()
    }

    fun setPauseForBankingAppsEnabled(enabled: Boolean) {
        _pauseForBankingAppsEnabled.value = enabled
        prefs.edit().putBoolean(KEY_PAUSE_FOR_BANKING_APPS_ENABLED, enabled).apply()
    }

    fun setAutoPlayOpenGroupAudio(enabled: Boolean) {
        _autoPlayOpenGroupAudio.value = enabled
        prefs.edit().putBoolean(KEY_AUTO_PLAY_OPEN_GROUP_AUDIO, enabled).apply()
    }

    fun setAllowReceiverStudioBroadcast(allowed: Boolean) {
        _allowReceiverStudioBroadcast.value = allowed
        prefs.edit().putBoolean(KEY_ALLOW_RECEIVER_STUDIO_BROADCAST, allowed).apply()
    }

    fun setRequireFileAcceptConfirmation(required: Boolean) {
        _requireFileAcceptConfirmation.value = required
        prefs.edit().putBoolean(KEY_REQUIRE_FILE_ACCEPT_CONFIRMATION, required).apply()
    }

    fun setAutoCopyIncomingOtp(enabled: Boolean) {
        _autoCopyIncomingOtp.value = enabled
        prefs.edit().putBoolean(KEY_AUTO_COPY_INCOMING_OTP, enabled).apply()
    }

    fun setTwoWayNotificationDismissSync(enabled: Boolean) {
        _twoWayNotificationDismissSync.value = enabled
        prefs.edit().putBoolean(KEY_TWO_WAY_NOTIF_DISMISS_SYNC, enabled).apply()
    }

    fun setPreferredOutgoingSimSlot(slotIndex: Int) {
        val clamped = slotIndex.coerceIn(-1, 1)
        _preferredOutgoingSimSlot.value = clamped
        prefs.edit().putInt(KEY_PREFERRED_OUTGOING_SIM_SLOT, clamped).apply()
    }

    fun setLocalSpeakerMonitorEnabled(enabled: Boolean) {
        _localSpeakerMonitorEnabled.value = enabled
        prefs.edit().putBoolean(KEY_LOCAL_SPEAKER_MONITOR_ENABLED, enabled).apply()
    }

    fun setAudioQualityPreset(preset: AudioQualityPreset) {
        _audioQualityPreset.value = preset
        prefs.edit().putString(KEY_AUDIO_QUALITY_PRESET, preset.name).apply()
    }

    fun setAudioEqPreset(preset: AudioEqPreset) {
        _audioEqPreset.value = preset
        prefs.edit().putString(KEY_AUDIO_EQ_PRESET, preset.name).apply()
    }

    fun getSavedPeer(id: String): SavedPeerRecord? {
        val clean = id.trim()
        if (clean.isEmpty()) return null
        return _savedPeers.value.firstOrNull {
            it.deviceId.equals(clean, ignoreCase = true) ||
                (it.btMac.isNotBlank() && it.btMac.equals(clean, ignoreCase = true))
        }
    }

    fun findSavedPeerByIdOrMac(deviceId: String?, btMac: String?): SavedPeerRecord? {
        val cleanId = deviceId?.trim().orEmpty()
        val cleanMac = btMac?.trim()?.uppercase().orEmpty()
        if (cleanId.isNotEmpty()) {
            _savedPeers.value.firstOrNull { it.deviceId.equals(cleanId, ignoreCase = true) }?.let { return it }
        }
        if (cleanMac.isNotEmpty()) {
            _savedPeers.value.firstOrNull { it.btMac.equals(cleanMac, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    fun saveOrUpdatePeer(peer: SavedPeerRecord) {
        val normalized = peer.copy(isDefault = false)
        val current = _savedPeers.value.toMutableList()
        val idx = current.indexOfFirst {
            it.deviceId.equals(normalized.deviceId, ignoreCase = true) ||
                (normalized.btMac.isNotBlank() && it.btMac.equals(normalized.btMac, ignoreCase = true))
        }
        if (idx >= 0) {
            current[idx] = normalized
        } else {
            current.add(normalized)
        }
        _savedPeers.value = current
        persistSavedPeers(current)
    }

    fun upsertSavedPeer(peer: SavedPeerRecord) = saveOrUpdatePeer(peer)

    fun renamePeer(id: String, newName: String) {
        val cleanName = newName.trim().ifEmpty { null }
        val current = _savedPeers.value.map {
            if (it.deviceId == id) it.copy(customName = cleanName) else it
        }
        _savedPeers.value = current
        persistSavedPeers(current)
    }

    fun renameSavedPeer(id: String, newName: String) = renamePeer(id, newName)

    fun disconnectPeerKeepSaved(id: String) {
        val exists = _savedPeers.value.any { it.deviceId == id }
        if (!exists) {
            saveOrUpdatePeer(SavedPeerRecord(deviceId = id))
        }
    }

    fun removeSavedPeer(id: String) {
        val current = _savedPeers.value.filter { !it.deviceId.equals(id, ignoreCase = true) }
        _savedPeers.value = current
        persistSavedPeers(current)
    }

    fun setAllowHotspotPasswordSharing(allowed: Boolean) {
        _allowHotspotPasswordSharing.value = allowed
        prefs.edit().putBoolean(KEY_ALLOW_HOTSPOT_PASSWORD_SHARING, allowed).apply()
    }

    fun setMirrorAllNotifications(mirror: Boolean) {
        _mirrorAllNotifications.value = mirror
        prefs.edit().putBoolean(KEY_MIRROR_ALL_NOTIFICATIONS, mirror).apply()
    }

    fun setNotificationFilterMode(mode: NotificationFilterMode) {
        _notificationFilterMode.value = mode
        prefs.edit().putString(KEY_NOTIFICATION_FILTER_MODE, mode.name).apply()
    }

    fun setAllowedNotificationPackages(pkgs: Set<String>) {
        _allowedNotificationPackages.value = pkgs
        prefs.edit().putStringSet(KEY_ALLOWED_NOTIFICATION_PACKAGES, pkgs).apply()
    }

    fun setAppAllowedForMirroring(pkg: String, allowed: Boolean) {
        val clean = pkg.trim()
        if (clean.isEmpty()) return
        val nextAllowed = if (allowed) {
            _allowedNotificationPackages.value + clean
        } else {
            _allowedNotificationPackages.value - clean
        }
        setAllowedNotificationPackages(nextAllowed)
        if (allowed && _hiddenNotificationPackages.value.contains(clean)) {
            removeHiddenNotificationPackage(clean)
        }
    }

    fun setHiddenNotificationPackages(pkgs: Set<String>) {
        _hiddenNotificationPackages.value = pkgs
        prefs.edit().putStringSet(KEY_HIDDEN_NOTIFICATION_PACKAGES, pkgs).apply()
    }

    fun setAppExcludedFromMirroring(pkg: String, excluded: Boolean) {
        val clean = pkg.trim()
        if (clean.isEmpty()) return
        if (excluded) {
            addHiddenNotificationPackage(clean)
        } else {
            removeHiddenNotificationPackage(clean)
        }
    }

    fun addHiddenNotificationPackage(pkg: String) {
        setHiddenNotificationPackages(_hiddenNotificationPackages.value + pkg)
    }

    fun removeHiddenNotificationPackage(pkg: String) {
        setHiddenNotificationPackages(_hiddenNotificationPackages.value - pkg)
    }

    fun isNotificationAllowed(packageName: String): Boolean {
        val mode = _notificationFilterMode.value
        if (mode == NotificationFilterMode.DISABLED) return false
        if (_hiddenNotificationPackages.value.contains(packageName)) return false
        if (_mirrorAllNotifications.value) return true
        return when (mode) {
            NotificationFilterMode.ALL_APPS -> true
            NotificationFilterMode.CHOOSE_APPS ->
                _allowedNotificationPackages.value.contains(packageName)
            NotificationFilterMode.EXCLUDE_FROM_CHOSEN ->
                if (_allowedNotificationPackages.value.isNotEmpty()) {
                    _allowedNotificationPackages.value.contains(packageName)
                } else {
                    true
                }
            NotificationFilterMode.DISABLED -> false
        }
    }

    private fun persistSavedPeers(peers: List<SavedPeerRecord>) {
        val encoded = runCatching {
            PacketCodec.json.encodeToString(peers)
        }.getOrDefault("[]")
        prefs.edit().putString(KEY_SAVED_PEERS, encoded).apply()
    }

    private fun readSavedPeers(): List<SavedPeerRecord> {
        val raw = prefs.getString(KEY_SAVED_PEERS, "[]").orEmpty()
        return runCatching {
            PacketCodec.json.decodeFromString<List<SavedPeerRecord>>(raw)
        }.getOrDefault(emptyList())
    }

    fun saveAudioAccessory(accessory: SavedAudioAccessory) {
        val normalized = accessory.copy(macAddress = accessory.macAddress.uppercase())
        val current = _savedAudioAccessories.value.toMutableList()
        val idx = current.indexOfFirst { it.macAddress.equals(normalized.macAddress, ignoreCase = true) }
        if (idx >= 0) {
            current[idx] = normalized
        } else {
            current.add(normalized)
        }
        _savedAudioAccessories.value = current
        persistSavedAudioAccessories(current)
    }

    fun renameAudioAccessory(macAddress: String, newAlias: String) {
        val clean = newAlias.trim()
        val updated = _savedAudioAccessories.value.map {
            if (it.macAddress.equals(macAddress, ignoreCase = true)) it.copy(customAlias = clean) else it
        }
        _savedAudioAccessories.value = updated
        persistSavedAudioAccessories(updated)
    }

    fun removeAudioAccessory(macAddress: String) {
        val updated = _savedAudioAccessories.value.filterNot {
            it.macAddress.equals(macAddress, ignoreCase = true)
        }
        _savedAudioAccessories.value = updated
        persistSavedAudioAccessories(updated)
    }

    private fun persistSavedAudioAccessories(items: List<SavedAudioAccessory>) {
        val encoded = runCatching { PacketCodec.json.encodeToString(items) }.getOrDefault("[]")
        prefs.edit().putString(KEY_SAVED_AUDIO_ACCESSORIES, encoded).apply()
    }

    fun clearAllSavedDevicesAndAccessories() {
        _savedPeers.value = emptyList()
        _savedAudioAccessories.value = emptyList()
        _savedHeadphoneMac.value = ""
        prefs.edit()
            .remove(KEY_SAVED_PEERS)
            .remove(KEY_LEGACY_DEFAULT_PEER_ID)
            .remove(KEY_SAVED_AUDIO_ACCESSORIES)
            .remove(KEY_SAVED_HEADPHONE_MAC)
            .commit()
    }

    private fun runLegacySavedRecordsResetIfNeeded() {
        val resetVersion = prefs.getInt(KEY_SAVED_RECORDS_RESET_VERSION, 0)
        if (resetVersion < CURRENT_SAVED_RECORDS_RESET_VERSION) {
            prefs.edit()
                .remove(KEY_SAVED_PEERS)
                .remove(KEY_LEGACY_DEFAULT_PEER_ID)
                .remove(KEY_SAVED_AUDIO_ACCESSORIES)
                .remove(KEY_SAVED_HEADPHONE_MAC)
                .putInt(KEY_SAVED_RECORDS_RESET_VERSION, CURRENT_SAVED_RECORDS_RESET_VERSION)
                .commit()
        }
    }

    private fun readSavedAudioAccessories(): List<SavedAudioAccessory> {
        val raw = prefs.getString(KEY_SAVED_AUDIO_ACCESSORIES, "[]").orEmpty()
        return runCatching {
            PacketCodec.json.decodeFromString<List<SavedAudioAccessory>>(raw)
        }.getOrDefault(emptyList())
    }

    fun setConnectionPriority(priority: ConnectionPriority) {
        _connectionPriority.value = priority
        prefs.edit().putString(KEY_CONNECTION_PRIORITY, priority.name).apply()
    }

    fun setHeadphoneRoutingMode(mode: HeadphoneRoutingMode) {
        _headphoneRoutingMode.value = mode
        prefs.edit().putString(KEY_HEADPHONE_ROUTING_MODE, mode.name).apply()
    }

    fun setSavedHeadphoneMac(mac: String) {
        val clean = mac.trim()
        _savedHeadphoneMac.value = clean
        prefs.edit().putString(KEY_SAVED_HEADPHONE_MAC, clean).apply()
    }

    fun setPowerModules(modules: PowerSavingModules) {
        _powerModules.value = modules
        prefs.edit()
            .putBoolean(KEY_MOD_TRUECALLER_SCRAPER, modules.isTruecallerScraperEnabled)
            .putBoolean(KEY_MOD_SINGLE_HEADPHONE_BYPASS, modules.isSingleHeadphoneBypassEnabled)
            .apply()
    }

    fun updatePowerModules(transform: (PowerSavingModules) -> PowerSavingModules) {
        setPowerModules(transform(_powerModules.value))
    }

    fun setActionDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(50L, 500L)
        val updated = _audioCalibration.value.copy(actionDelayMs = clamped)
        _audioCalibration.value = updated
        prefs.edit().putLong(KEY_ACTION_DELAY_MS, clamped).apply()
    }

    fun setMasterSpeakerDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(0L, 500L)
        val updated = _audioCalibration.value.copy(masterSpeakerDelayMs = clamped)
        _audioCalibration.value = updated
        prefs.edit().putLong(KEY_MASTER_SPEAKER_DELAY_MS, clamped).apply()
    }

    fun setPerDeviceOffsetMs(deviceId: String, offsetMs: Long) {
        val clamped = offsetMs.coerceIn(-300L, 300L)
        val updatedMap = _audioCalibration.value.perDeviceOffsetMap.toMutableMap().apply {
            put(deviceId, clamped)
        }
        setPerDeviceOffsetMap(updatedMap)
    }

    fun setPerDeviceOffsetMap(offsetMap: Map<String, Long>) {
        val sanitized = offsetMap.mapValues { (_, v) -> v.coerceIn(-300L, 300L) }
        _audioCalibration.value = _audioCalibration.value.copy(perDeviceOffsetMap = sanitized)
        val encoded = runCatching { PacketCodec.json.encodeToString(sanitized) }.getOrDefault("{}")
        prefs.edit().putString(KEY_PER_DEVICE_OFFSET_MAP, encoded).apply()
    }

    fun setDismissedPreFlightBanner(dismissed: Boolean) {
        _dismissedPreFlightBanner.value = dismissed
        prefs.edit().putBoolean(KEY_DISMISSED_PREFLIGHT_BANNER, dismissed).apply()
    }

    fun setDismissedCommsCapabilityNotice(dismissed: Boolean) {
        _dismissedCommsCapabilityNotice.value = dismissed
        prefs.edit().putBoolean(KEY_DISMISSED_COMMS_CAPABILITY_NOTICE, dismissed).apply()
    }

    fun setDismissedFilesStorageNotice(dismissed: Boolean) {
        _dismissedFilesStorageNotice.value = dismissed
        prefs.edit().putBoolean(KEY_DISMISSED_FILES_STORAGE_NOTICE, dismissed).apply()
    }

    fun setDismissedDialerInfoNotice(dismissed: Boolean) {
        _dismissedDialerInfoNotice.value = dismissed
        prefs.edit().putBoolean(KEY_DISMISSED_DIALER_INFO_NOTICE, dismissed).apply()
    }

    fun setDismissedNotificationsInfoNotice(dismissed: Boolean) {
        _dismissedNotificationsInfoNotice.value = dismissed
        prefs.edit().putBoolean(KEY_DISMISSED_NOTIFICATIONS_INFO_NOTICE, dismissed).apply()
    }

    fun setDismissedAudioInfoNotice(dismissed: Boolean) {
        _dismissedAudioInfoNotice.value = dismissed
        prefs.edit().putBoolean(KEY_DISMISSED_AUDIO_INFO_NOTICE, dismissed).apply()
    }

    fun setDeveloperDiagnosticsEnabled(enabled: Boolean) {
        _developerDiagnosticsEnabled.value = enabled
        prefs.edit().putBoolean(KEY_DEVELOPER_DIAGNOSTICS_ENABLED, enabled).apply()
    }

    fun setThemeMode(mode: AppThemeMode) {
        _themeMode.value = mode
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    fun setFontPreset(preset: AppFontPreset) {
        _fontPreset.value = preset
        prefs.edit().putString(KEY_FONT_PRESET, preset.name).apply()
    }

    fun setDynamicColor(enabled: Boolean) {
        _dynamicColor.value = enabled
        prefs.edit().putBoolean(KEY_DYNAMIC_COLOR, enabled).apply()
    }

    fun setMaterialPalette(palette: MaterialThemePalette) {
        _materialPalette.value = palette
        prefs.edit().putString(KEY_MATERIAL_PALETTE, palette.name).apply()
    }

    fun setHotspotAutoWakeEnabled(enabled: Boolean) {
        _hotspotAutoWakeEnabled.value = enabled
        prefs.edit().putBoolean(KEY_HOTSPOT_AUTO_WAKE_ENABLED, enabled).apply()
    }

    fun setLanHttpPortalEnabled(enabled: Boolean) {
        _lanHttpPortalEnabled.value = enabled
        prefs.edit().putBoolean(KEY_LAN_HTTP_PORTAL_ENABLED, enabled).apply()
    }

    fun setBackpackSpeakerFirewallEnabled(enabled: Boolean) {
        _backpackSpeakerFirewallEnabled.value = enabled
        prefs.edit().putBoolean(KEY_BACKPACK_SPEAKER_FIREWALL_ENABLED, enabled).apply()
    }

    fun setShowDeviceLatencyTelemetry(enabled: Boolean) {
        _showDeviceLatencyTelemetry.value = enabled
        prefs.edit().putBoolean(KEY_SHOW_DEVICE_LATENCY_TELEMETRY, enabled).apply()
    }

    private fun readPowerModules(): PowerSavingModules = PowerSavingModules(
        isTruecallerScraperEnabled = prefs.getBoolean(KEY_MOD_TRUECALLER_SCRAPER, false),
        isSingleHeadphoneBypassEnabled = prefs.getBoolean(KEY_MOD_SINGLE_HEADPHONE_BYPASS, false)
    )

    private fun readNotificationCustomizationConfig(): NotificationCustomizationConfig {
        val raw = prefs.getString(KEY_NOTIFICATION_CUSTOMIZATION_CONFIG, null).orEmpty()
        if (raw.isBlank()) return NotificationCustomizationConfig()
        return runCatching {
            PacketCodec.json.decodeFromString<NotificationCustomizationConfig>(raw)
        }.getOrDefault(NotificationCustomizationConfig())
    }

    private fun readAudioCalibration(): AudioCalibrationSettings {
        val rawMap = prefs.getString(KEY_PER_DEVICE_OFFSET_MAP, "{}").orEmpty()
        val parsedMap = runCatching {
            PacketCodec.json.decodeFromString<Map<String, Long>>(rawMap)
        }.getOrDefault(emptyMap())

        return AudioCalibrationSettings(
            actionDelayMs = prefs.getLong(
                KEY_ACTION_DELAY_MS,
                AudioCalibrationSettings.DEFAULT_ACTION_DELAY_MS
            ).coerceIn(50L, 500L),
            masterSpeakerDelayMs = prefs.getLong(
                KEY_MASTER_SPEAKER_DELAY_MS,
                AudioCalibrationSettings.DEFAULT_MASTER_SPEAKER_DELAY_MS
            ).coerceIn(0L, 500L),
            perDeviceOffsetMap = parsedMap.mapValues { (_, v) -> v.coerceIn(-300L, 300L) }
        )
    }

    private inline fun <reified T : Enum<T>> readEnum(key: String, default: T): T {
        val raw = prefs.getString(key, default.name) ?: default.name
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(default)
    }

    companion object {
        const val PREFS_NAME = "bridge_settings"

        private const val KEY_TOPOLOGY_MODE = "topology_mode"
        private const val KEY_CONNECTION_PRIORITY = "connection_priority"
        private const val KEY_HEADPHONE_ROUTING_MODE = "headphone_routing_mode"
        private const val KEY_SAVED_HEADPHONE_MAC = "saved_headphone_mac"
        private const val KEY_MOD_TRUECALLER_SCRAPER = "mod_truecaller_scraper"
        private const val KEY_MOD_SINGLE_HEADPHONE_BYPASS = "mod_single_headphone_bypass"
        private const val KEY_ACTION_DELAY_MS = "audio_action_delay_ms"
        private const val KEY_MASTER_SPEAKER_DELAY_MS = "audio_master_speaker_delay_ms"
        private const val KEY_PER_DEVICE_OFFSET_MAP = "audio_per_device_offset_map"
        private const val KEY_DISMISSED_PREFLIGHT_BANNER = "dismissed_preflight_banner"
        private const val KEY_DISMISSED_COMMS_CAPABILITY_NOTICE = "dismissed_comms_capability_notice"
        private const val KEY_DISMISSED_FILES_STORAGE_NOTICE = "dismissed_files_storage_notice"
        private const val KEY_DISMISSED_DIALER_INFO_NOTICE = "dismissed_dialer_info_notice"
        private const val KEY_DISMISSED_NOTIFICATIONS_INFO_NOTICE = "dismissed_notifications_info_notice"
        private const val KEY_DISMISSED_AUDIO_INFO_NOTICE = "dismissed_audio_info_notice"
        private const val KEY_DEVELOPER_DIAGNOSTICS_ENABLED = "developer_diagnostics_enabled"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_FONT_PRESET = "font_preset"
        private const val KEY_DYNAMIC_COLOR = "dynamic_color"
        private const val KEY_MATERIAL_PALETTE = "material_palette"
        private const val KEY_HOTSPOT_AUTO_WAKE_ENABLED = "hotspot_auto_wake_enabled"
        private const val KEY_BACKPACK_SPEAKER_FIREWALL_ENABLED = "backpack_speaker_firewall_enabled"
        private const val KEY_SAVED_PEERS = "saved_peers_json"
        private const val KEY_LEGACY_DEFAULT_PEER_ID = "default_peer_id"
        private const val KEY_ALLOW_HOTSPOT_PASSWORD_SHARING = "allow_hotspot_password_sharing"
        private const val KEY_MIRROR_ALL_NOTIFICATIONS = "mirror_all_notifications"
        private const val KEY_NOTIFICATION_FILTER_MODE = "notification_filter_mode"
        private const val KEY_ALLOWED_NOTIFICATION_PACKAGES = "allowed_notification_packages"
        private const val KEY_HIDDEN_NOTIFICATION_PACKAGES = "hidden_notification_packages"
        private const val KEY_HAS_COMPLETED_PERMISSION_ONBOARDING = "has_completed_permission_onboarding"
        private const val KEY_PAUSE_FOR_BANKING_APPS_ENABLED = "pause_for_banking_apps_enabled"
        private const val KEY_AUTO_PLAY_OPEN_GROUP_AUDIO = "auto_play_open_group_audio"
        private const val KEY_ALLOW_RECEIVER_STUDIO_BROADCAST = "allow_receiver_studio_broadcast"
        private const val KEY_REQUIRE_FILE_ACCEPT_CONFIRMATION = "require_file_accept_confirmation"
        private const val KEY_AUTO_COPY_INCOMING_OTP = "auto_copy_incoming_otp"
        private const val KEY_TWO_WAY_NOTIF_DISMISS_SYNC = "two_way_notif_dismiss_sync"
        private const val KEY_PREFERRED_OUTGOING_SIM_SLOT = "preferred_outgoing_sim_slot"
        private const val KEY_LOCAL_SPEAKER_MONITOR_ENABLED = "local_speaker_monitor_enabled"
        private const val KEY_AUDIO_QUALITY_PRESET = "audio_quality_preset"
        private const val KEY_AUDIO_EQ_PRESET = "audio_eq_preset"
        private const val KEY_BACKGROUND_AUTO_RECONNECT_DEFAULT = "background_auto_reconnect_default"
        private const val KEY_WAKE_ON_DEMAND_COMMANDS_ENABLED = "wake_on_demand_commands_enabled"
        private const val KEY_SAVED_AUDIO_ACCESSORIES = "saved_audio_accessories_json"
        private const val KEY_SHOW_DEVICE_LATENCY_TELEMETRY = "show_device_latency_telemetry"
        private const val KEY_ANNOUNCE_CALLER_ID_RECEIVER = "announce_caller_id_receiver"
        private const val KEY_ANNOUNCE_CALLER_ID_HOST_ACCESSORIES = "announce_caller_id_host_accessories"
        private const val KEY_AUTO_READ_INCOMING_SMS_ALOUD = "auto_read_incoming_sms_aloud"
        private const val KEY_NOTIFICATION_CUSTOMIZATION_CONFIG = "notification_customization_config_json"
        private const val KEY_LAN_HTTP_PORTAL_ENABLED = "lan_http_portal_enabled"
        private const val KEY_AUTO_SWITCH_SAME_WIFI = "auto_switch_same_wifi_enabled"
        private const val KEY_CHAT_AUTO_SWITCH_WIFI_FILES = "chat_auto_switch_wifi_for_files"
        private const val KEY_CHAT_AUTO_DOWNLOAD_INCOMING_FILES = "chat_auto_download_incoming_files"
        private const val KEY_DEFAULT_ALLOW_CALLS = "default_allow_calls"
        private const val KEY_DEFAULT_ALLOW_CONTACTS = "default_allow_contacts"
        private const val KEY_DEFAULT_ALLOW_SMS = "default_allow_sms"
        private const val KEY_DEFAULT_ALLOW_FILES = "default_allow_files"
        private const val KEY_SHOW_ALL_DISCOVERY_ROLES = "show_all_discovery_roles"
        const val KEY_SAVED_RECORDS_RESET_VERSION = "saved_records_reset_version"
        const val CURRENT_SAVED_RECORDS_RESET_VERSION = 1

        fun detectFormFactor(smallestScreenWidthDp: Int): DeviceFormFactor =
            if (smallestScreenWidthDp >= 600) DeviceFormFactor.TABLET else DeviceFormFactor.PHONE
    }
}
