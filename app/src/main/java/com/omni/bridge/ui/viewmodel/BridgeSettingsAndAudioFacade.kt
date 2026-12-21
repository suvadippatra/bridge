package com.omni.bridge.ui.viewmodel

import android.app.Application
import android.net.Uri
import com.omni.bridge.AudioEqPreset
import com.omni.bridge.AudioQualityPreset
import com.omni.bridge.BridgeModuleKeys
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.ControlPacket
import com.omni.bridge.HeadphoneRoutingMode
import com.omni.bridge.HotspotBand
import com.omni.bridge.HybridTransportService
import com.omni.bridge.InstalledAppEntry
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.TopologyMode
import com.omni.bridge.data.ConnectionPriority
import com.omni.bridge.security.BankingAppPauseGuard
import com.omni.bridge.ui.BackpackScopeMode
import com.omni.bridge.ui.BridgeUiState
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.MaterialThemePalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Handles Bridge settings persistence, theme/font/notification filter mutations,
 * radio/hotspot/backpack/power-module switching, voice announcements, and Studio media helpers.
 */
class BridgeSettingsAndAudioFacade(
    private val app: Application,
    private val scope: CoroutineScope,
    private val settingsStore: BridgeSettingsStore,
    private val uiState: MutableStateFlow<BridgeUiState>,
    private val connectedPeers: MutableStateFlow<List<PeerDeviceState>>,
    private val registry: BridgeSubsystemRegistry
) {
    fun castFileEntryToStudio(entry: RemoteFileEntry) {
        scope.launch {
            val isVideo = entry.mimeType.startsWith("video/")
            val localFile = File(entry.path)
            if (localFile.exists() && localFile.isFile) {
                registry.activeAudioEngine().castFileToStudio(Uri.fromFile(localFile), entry.name, isVideo)
            } else {
                val peerId = uiState.value.selectedWorkspacePeerId
                val peer = connectedPeers.value.firstOrNull { it.deviceId == peerId }
                    ?: connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
                val streamHost = peer?.ipAddress
                    ?: uiState.value.fileExplorer.selectedPeerHost
                    ?: uiState.value.transportHealth.localIpv4
                    ?: "127.0.0.1"
                val streamPort = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else registry.activeFileServer().getListeningPort()
                val streamUrl = if (entry.sealedResourceToken.isNotBlank()) {
                    registry.activeFileServer().buildSealedResourceUrl(streamHost, streamPort, entry.sealedResourceToken)
                } else {
                    registry.activeFileServer().buildStreamUrl(streamHost, streamPort, entry.path)
                }
                registry.activeAudioEngine().playRemoteHttpStream(streamUrl, entry.name)
            }
        }
    }

    fun setLocalSpeakerMonitorEnabled(enabled: Boolean) {
        settingsStore.setLocalSpeakerMonitorEnabled(enabled)
        registry.activeAudioEngine().setLocalSpeakerMonitorEnabled(enabled)
        uiState.update { it.copy(localSpeakerMonitorEnabled = enabled) }
    }

    fun setAudioQualityPreset(preset: AudioQualityPreset) {
        settingsStore.setAudioQualityPreset(preset)
        registry.activeAudioEngine().setAudioQualityPreset(preset)
    }

    fun setAudioEqPreset(preset: AudioEqPreset) {
        settingsStore.setAudioEqPreset(preset)
        registry.activeAudioEngine().setAudioEqPreset(preset)
    }

    fun leaveOrCloseBroadcastGroup() {
        val engine = registry.activeAudioEngine()
        if (engine.state.value.isReceiving) engine.stopReceiverPipeline()
        if (engine.state.value.isLiveMicCapturing) engine.stopLiveMicCapture()
        if (engine.state.value.isCapturing) engine.stopSystemAudioCapture()
        engine.leaveOrCloseBroadcastGroup()
    }

    fun toggleGroupMemberAudio(peerId: String, enabled: Boolean? = null) {
        val engine = registry.activeAudioEngine()
        val shouldMute = if (enabled != null) !enabled else !engine.state.value.mutedGroupMemberIds.contains(peerId)
        engine.setGroupMemberMuted(peerId, shouldMute)
    }

    fun toggleSecondaryReceiver() {
        val engine = registry.activeAudioEngine()
        if (engine.state.value.isReceiving) engine.stopReceiverPipeline() else engine.startSecondaryReceiver()
    }

    // Settings, Theme, Notification Filters & Voice Announcements
    fun setTopologyMode(mode: TopologyMode) {
        settingsStore.setTopologyMode(mode)
        val isHub = mode != TopologyMode.RECEIVER
        registry.activeRouter()?.setRole(isHub)
        uiState.update { it.copy(topologyMode = mode, isHubRole = isHub) }
    }

    fun setShowAllDiscoveryRoles(enabled: Boolean) {
        val router = registry.activeRouter()
        if (router != null) {
            router.setShowAllDiscoveryRoles(enabled)
        } else {
            settingsStore.setShowAllDiscoveryRoles(enabled)
        }
        uiState.update { it.copy(showAllDiscoveryRoles = enabled) }
    }

    fun setDefaultAccessPermissions(permissions: com.omni.bridge.PeerAccessPermissions) {
        settingsStore.setDefaultAccessPermissions(permissions)
        uiState.update { it.copy(defaultAccessPermissions = permissions) }
    }

    fun setPeerAccessPermissions(deviceId: String, permissions: com.omni.bridge.PeerAccessPermissions) {
        val router = registry.activeRouter()
        if (router != null) {
            router.setPeerAccessPermissions(deviceId, permissions)
        } else {
            settingsStore.updatePeerAccessPermissions(deviceId, permissions)
        }
        uiState.update { it.copy(savedPeers = settingsStore.savedPeers.value) }
    }

    fun setConnectionPriority(priority: ConnectionPriority) {
        settingsStore.setConnectionPriority(priority)
        uiState.update { it.copy(connectionPriority = priority) }
        registry.activeRouter()?.setRole(settingsStore.resolveIsHubRole())
    }

    fun setLanHttpPortalEnabled(enabled: Boolean) {
        settingsStore.setLanHttpPortalEnabled(enabled)
        val router = registry.activeRouter()
        if (router != null) {
            router.setLanHttpPortalEnabled(enabled)
        } else {
            registry.fallbackFileServer.setLanHttpPortalEnabled(enabled)
            registry.fallbackClipboardQuickShareManager.refreshAuthenticatedWebDropUrl()
        }
        uiState.update { it.copy(lanHttpPortalEnabled = enabled) }
    }

    fun setAnnounceCallerIdOnReceiver(enabled: Boolean) {
        settingsStore.setAnnounceCallerIdOnReceiver(enabled)
        uiState.update { it.copy(announceCallerIdOnReceiver = enabled) }
        if (!enabled) registry.activeVoiceAnnouncementEngine().stopSpeaking()
    }

    fun setAnnounceCallerIdOnHostAccessories(enabled: Boolean) {
        settingsStore.setAnnounceCallerIdOnHostAccessories(enabled)
        uiState.update { it.copy(announceCallerIdOnHostAccessories = enabled) }
        if (!enabled) registry.activeVoiceAnnouncementEngine().stopSpeaking()
    }

    fun setAutoReadIncomingSmsAloud(enabled: Boolean) {
        settingsStore.setAutoReadIncomingSmsAloud(enabled)
        uiState.update { it.copy(autoReadIncomingSmsAloud = enabled) }
        if (!enabled) registry.activeVoiceAnnouncementEngine().stopSpeaking()
    }

    fun toggleSpeakSmsMessage(messageId: Long, senderDisplayName: String, body: String) {
        val started = registry.activeVoiceAnnouncementEngine().toggleSpeakSmsMessage(messageId, senderDisplayName, body)
        uiState.update {
            it.copy(isSpeakingVoiceAnnouncement = started, activeSpeakingSmsMessageId = if (started) messageId else null)
        }
    }

    fun stopVoiceAnnouncement() {
        registry.activeVoiceAnnouncementEngine().stopSpeaking()
        uiState.update { it.copy(isSpeakingVoiceAnnouncement = false, activeSpeakingSmsMessageId = null) }
    }

    fun setRequireFileAcceptConfirmation(required: Boolean) {
        settingsStore.setRequireFileAcceptConfirmation(required)
        registry.activeFileServer().setRequireFileAcceptConfirmation(required)
        uiState.update { it.copy(requireFileAcceptConfirmation = required) }
    }

    fun setTwoWayNotificationDismissSync(enabled: Boolean) {
        settingsStore.setTwoWayNotificationDismissSync(enabled)
        registry.activeRouter()?.settingsStore?.setTwoWayNotificationDismissSync(enabled)
        uiState.update { it.copy(twoWayNotificationDismissSync = enabled) }
    }

    fun setPreferredOutgoingSimSlot(slotIndex: Int) {
        settingsStore.setPreferredOutgoingSimSlot(slotIndex)
        registry.activeTelecomBridge().setSelectedSimSlotIndex(slotIndex)
        registry.activePersonalDataManager().setSelectedSimSlotIndex(slotIndex)
        uiState.update { it.copy(preferredOutgoingSimSlot = slotIndex) }
    }

    fun setThemeMode(m: AppThemeMode) {
        settingsStore.setThemeMode(m)
        uiState.update { it.copy(themeMode = m) }
        HybridTransportService.refreshNotificationTheme(app)
    }

    fun setFontPreset(p: AppFontPreset) {
        settingsStore.setFontPreset(p)
        uiState.update { it.copy(fontPreset = p) }
    }

    fun setDynamicColor(e: Boolean) {
        settingsStore.setDynamicColor(e)
        uiState.update { it.copy(dynamicColor = e) }
        HybridTransportService.refreshNotificationTheme(app)
    }

    fun setMaterialPalette(palette: MaterialThemePalette) {
        settingsStore.setMaterialPalette(palette)
        if (settingsStore.dynamicColor.value) settingsStore.setDynamicColor(false)
        uiState.update { it.copy(materialPalette = palette, dynamicColor = false) }
        HybridTransportService.refreshNotificationTheme(app)
    }

    fun setNotificationFilterMode(m: NotificationFilterMode) {
        settingsStore.setNotificationFilterMode(m)
        val router = registry.activeRouter()
        router?.notificationFilterManager?.setFilterMode(m)
        uiState.update { it.copy(notificationFilterMode = m) }
        router?.replayActiveNotificationsToPeer("")
    }

    fun setAppNotificationAllowed(pkg: String, allowed: Boolean) {
        registry.fallbackNotificationFilterManager.setAppAllowed(pkg, allowed)
        val router = registry.activeRouter()
        router?.notificationFilterManager?.setAppAllowed(pkg, allowed)
        uiState.update { it.copy(allowedNotificationPackages = settingsStore.allowedNotificationPackages.value) }
        if (allowed) router?.replayActiveNotificationsToPeer("")
    }

    fun setAppNotificationExcluded(pkg: String, excluded: Boolean) {
        registry.fallbackNotificationFilterManager.setAppExcluded(pkg, excluded)
        val router = registry.activeRouter()
        router?.notificationFilterManager?.setAppExcluded(pkg, excluded)
        uiState.update { it.copy(hiddenNotificationPackages = settingsStore.hiddenNotificationPackages.value) }
        if (!excluded) router?.replayActiveNotificationsToPeer("")
    }

    fun loadInstalledAppsForNotifications(forceRefresh: Boolean = false) {
        registry.activeRouter()?.requestRemoteAppCatalog(null)
        if (uiState.value.isLoadingInstalledApps) return
        if (!forceRefresh && uiState.value.installedApps.isNotEmpty()) return
        uiState.update { it.copy(isLoadingInstalledApps = true) }
        scope.launch {
            val localApps = withContext(Dispatchers.IO) {
                registry.fallbackNotificationFilterManager.queryInstalledAppsSync(forceRefresh = forceRefresh)
            }
            uiState.update { cur ->
                val remoteEntries = cur.remoteAppCatalog.map {
                    InstalledAppEntry(it.packageName, it.label.ifBlank { it.packageName }, isSystemApp = false)
                }
                val mirroredEntries = cur.mirroredNotifications.map {
                    InstalledAppEntry(it.packageName, it.appName.ifBlank { it.packageName }, isSystemApp = false)
                }
                val merged = (remoteEntries + mirroredEntries + localApps)
                    .distinctBy { it.packageName }
                    .sortedBy { it.appName.lowercase() }
                cur.copy(installedApps = merged, isLoadingInstalledApps = false)
            }
        }
    }

    fun setBackpackScopeMode(m: BackpackScopeMode) {
        val prev = uiState.value.backpackScopeMode
        val router = registry.activeRouter()
        when (m) {
            BackpackScopeMode.LOCAL -> {
                if (router != null) router.setBackpackMode(true) else registry.activePowerManager().setBackpackMode(true, broadcastToPeers = false)
            }
            BackpackScopeMode.REMOTE -> {
                if (prev == BackpackScopeMode.LOCAL) {
                    if (router != null) router.setBackpackMode(false) else registry.activePowerManager().setBackpackMode(false, broadcastToPeers = false)
                }
                toggleRemoteBackpackMode(true)
            }
            BackpackScopeMode.OFF -> {
                if (router != null) router.setBackpackMode(false) else registry.activePowerManager().setBackpackMode(false, broadcastToPeers = false)
                if (prev == BackpackScopeMode.REMOTE) toggleRemoteBackpackMode(false)
            }
        }
        uiState.update { it.copy(backpackScopeMode = m, localNode = it.localNode.copy(isBackpackMode = m == BackpackScopeMode.LOCAL)) }
    }

    fun toggleRemoteBackpackMode(enable: Boolean) {
        registry.activeRouter()?.sendPacket(ControlPacket.ModeToggleCommand(targetDeviceId = "*", enableBackpackMode = enable))
    }

    fun toggleRemoteBackpackMode(peerId: String, enable: Boolean) {
        registry.activeRouter()?.sendPacket(ControlPacket.ModeToggleCommand(targetDeviceId = peerId, enableBackpackMode = enable), targetDeviceId = peerId)
    }

    fun setPauseForBankingAppsEnabled(e: Boolean) {
        settingsStore.setPauseForBankingAppsEnabled(e)
        BankingAppPauseGuard.setEnabled(e)
        uiState.update { it.copy(pauseForBankingAppsEnabled = e) }
    }

    fun togglePowerModule(moduleKey: String, enabled: Boolean) {
        registry.activePowerManager().updateModules(
            transform = { current ->
                when (moduleKey) {
                    BridgeModuleKeys.TRUECALLER_SCRAPER -> current.copy(isTruecallerScraperEnabled = enabled)
                    BridgeModuleKeys.SINGLE_HEADPHONE_BYPASS -> current.copy(isSingleHeadphoneBypassEnabled = enabled)
                    else -> current
                }
            },
            broadcastToPeers = true
        )
    }

    fun escalateToWifiDirect(peerId: String? = null) {
        val router = registry.activeRouter() ?: return
        val resolved = peerId ?: connectedPeers.value.firstOrNull()?.deviceId
        if (!resolved.isNullOrBlank()) {
            router.switchPeerToWifi(resolved, preferWifiDirect = true, reason = "manual_wifi_direct")
        } else {
            router.escalateToWifiDirect()
        }
    }

    fun escalateToSystemHotspot(band: HotspotBand = HotspotBand.BAND_5GHZ, targetPeerKey: String? = null) {
        if (connectedPeers.value.none { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }) return
        registry.activeRouter()?.escalateToSystemHotspot(band, targetPeerKey)
    }

    fun controlRemoteHotspotViaBluetooth(enable: Boolean, band: HotspotBand = HotspotBand.BAND_5GHZ): Boolean {
        if (connectedPeers.value.none { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }) return false
        return registry.activeRouter()?.sendPacket(ControlPacket.HotspotWakeCommand(enable, band), preferLowPowerBt = true) ?: false
    }

    fun wakeRemoteHotspotViaBluetooth(targetPeerKey: String? = null): Boolean {
        if (connectedPeers.value.none { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }) return false
        return registry.activeRouter()?.sendPacket(
            ControlPacket.HotspotWakeCommand(enableHotspot = true, preferredBand = uiState.value.selectedHotspotBand),
            targetDeviceId = targetPeerKey,
            preferLowPowerBt = true
        ) ?: false
    }

    fun setHeadphoneRoutingMode(mode: HeadphoneRoutingMode) {
        settingsStore.setHeadphoneRoutingMode(mode)
        registry.activeHeadphoneController().setRoutingMode(mode)
    }

    fun selectTargetHeadphone(mac: String, name: String? = null) {
        settingsStore.setSavedHeadphoneMac(mac)
        registry.activeHeadphoneController().selectTargetHeadphone(mac, name)
    }
}
