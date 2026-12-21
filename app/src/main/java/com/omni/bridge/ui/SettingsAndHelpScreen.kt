package com.omni.bridge.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omni.bridge.AutoBypassAccessibilityService
import com.omni.bridge.BuildConfig
import com.omni.bridge.HeadphoneRoutingMode
import com.omni.bridge.HotspotBand
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportType
import com.omni.bridge.data.ConnectionPriority
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.ui.components.TransportSwitchMenuCard
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.JetBrainsMonoFamily
import com.omni.bridge.ui.theme.MaterialThemePalette

private enum class PixelSettingsSubPage(val title: String) {
    MAIN("Settings"),
    NETWORK("Network & Hotspot"),
    NOTIFICATIONS("Notifications & OTP"),
    AUDIO_HEADPHONES("Audio & Headphones"),
    PERMISSIONS("Permissions & System Check"),
    PRO_ADVANCED("Pro & Advanced Settings"),
    NOTIFICATION_APP_FILTER("App Notification Filter"),
    DEVELOPER_DIAGNOSTICS("Developer Diagnostics"),
    BUG_REPORTS("Bug Reports"),
    POWER_MODULES("Power Modules & Battery Gate")
}

@Composable
fun SettingsAndHelpScreen(
    uiState: BridgeUiState,
    hotspotWarning: String,
    batteryOptimizationIntent: Intent,
    hotspotSettingsIntent: Intent,
    dndPolicyIntent: Intent,
    isCompact: Boolean,
    isExpanded: Boolean,
    onThemeModeChange: (AppThemeMode) -> Unit,
    onFontPresetChange: (AppFontPreset) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    onMaterialPaletteChange: (MaterialThemePalette) -> Unit = {},
    onTopologyModeChange: (TopologyMode) -> Unit,
    onConnectionPriorityChange: (ConnectionPriority) -> Unit,
    onHotspotAutoWakeChange: (Boolean) -> Unit = {},
    onAllowHotspotPasswordSharingChange: (Boolean) -> Unit = {},
    onLanHttpPortalChange: (Boolean) -> Unit = {},
    onBackpackFirewallChange: (Boolean) -> Unit = {},
    onRoutingModeChange: (HeadphoneRoutingMode) -> Unit,
    onSelectHeadphone: (String, String?) -> Unit,
    onRefreshHeadphones: () -> Unit,
    onToggleModule: (String, Boolean) -> Unit,
    onMasterDelayChange: (Long) -> Unit,
    onActionDelayChange: (Long) -> Unit,
    onDismissPreFlightChange: (Boolean) -> Unit,
    onDeveloperDiagnosticsChange: (Boolean) -> Unit,
    onSelectPacketKind: (PacketSampleKind) -> Unit,
    onRequestRuntimePermissions: () -> Unit,
    onRequestCapabilityPermissions: (String) -> Unit = { onRequestRuntimePermissions() },
    onRefreshReadiness: () -> Unit,
    onLoadNotificationApps: () -> Unit = {},
    onSelectNotifFilterMode: (NotificationFilterMode) -> Unit = {},
    onSetNotifAppAllowed: (String, Boolean) -> Unit = { _, _ -> },
    onSetNotifAppExcluded: (String, Boolean) -> Unit = { _, _ -> },
    onPauseForBankingAppsChange: (Boolean) -> Unit = {},
    onAllowReceiverStudioBroadcastChange: (Boolean) -> Unit = {},
    onAutoCopyIncomingOtpChange: (Boolean) -> Unit = {},
    onTwoWayNotificationDismissSyncChange: (Boolean) -> Unit = {},
    onRequireFileAcceptConfirmationChange: (Boolean) -> Unit = {},
    onAutoPlayOpenGroupAudioChange: (Boolean) -> Unit = {},
    onLowBatteryGateChange: (Boolean) -> Unit = {},
    onBackgroundAutoReconnectChange: (Boolean) -> Unit = {},
    onWakeOnDemandCommandsChange: (Boolean) -> Unit = {},
    onShowDeviceLatencyTelemetryChange: (Boolean) -> Unit = {},
    onAnnounceCallerIdOnReceiverChange: (Boolean) -> Unit = {},
    onAnnounceCallerIdOnHostAccessoriesChange: (Boolean) -> Unit = {},
    onAutoReadIncomingSmsAloudChange: (Boolean) -> Unit = {},
    onHotspotBandChange: (HotspotBand) -> Unit = {},
    connectedPeers: List<PeerDeviceState> = emptyList(),
    activeTransport: TransportType = TransportType.NONE,
    onSwitchToWifi: (String?) -> Unit = {},
    onSwitchToBluetooth: (String?) -> Unit = {},
    onAutoSwitchSameWifiChange: (Boolean) -> Unit = {},
    onChatAutoSwitchWifiForFilesChange: (Boolean) -> Unit = {},
    onChatAutoDownloadIncomingFilesChange: (Boolean) -> Unit = {},
    onToggleFtpServer: (() -> Unit)? = null,
    onConnectByIp: (String) -> Unit = {},
    onClearSavedDevices: () -> Unit = {},
    onShutDownApp: () -> Unit = {},
    onShowAllDiscoveryRolesChange: (Boolean) -> Unit = {},
    onDefaultAccessPermissionsChange: (com.omni.bridge.PeerAccessPermissions) -> Unit = {}
) {
    val context = LocalContext.current
    val settingsStore = remember(context) { BridgeSettingsStore(context.applicationContext) }
    val notifCustomConfig by settingsStore.notificationCustomizationConfig.collectAsState()
    val savedAccessories by settingsStore.savedAudioAccessories.collectAsState()
    val isAutoBypassConnected by AutoBypassAccessibilityService.isConnected.collectAsState()
    var localHotspotBand by remember(uiState.selectedHotspotBand) {
        mutableStateOf(uiState.selectedHotspotBand)
    }
    var showVisualHelpModal by rememberSaveable { mutableStateOf(false) }
    var activeSubPage by rememberSaveable {
        mutableStateOf(if (isExpanded) PixelSettingsSubPage.NETWORK else PixelSettingsSubPage.MAIN)
    }

    val horizontalPadding = if (isCompact) 16.dp else 24.dp

    if (showVisualHelpModal) {
        VisualHelpGuideModal(
            isExpandedScreen = isExpanded,
            onDismiss = { showVisualHelpModal = false }
        )
    }

    // Dedicated Full-Screen Page for App Notification Filter
    if (activeSubPage == PixelSettingsSubPage.NOTIFICATION_APP_FILTER) {
        BackHandler {
            activeSubPage = PixelSettingsSubPage.NOTIFICATIONS
        }
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            Box(modifier = Modifier.widthIn(max = 720.dp)) {
                NotificationMirroringDedicatedPage(
                    filterMode = uiState.notificationFilterMode,
                    installedApps = uiState.installedApps,
                    allowedPackages = uiState.allowedNotificationPackages,
                    hiddenPackages = uiState.hiddenNotificationPackages,
                    isListenerConnected = uiState.isNotificationListenerConnected,
                    isLoadingApps = uiState.isLoadingInstalledApps,
                    isHubRole = uiState.isHubRole,
                    onLoadApps = onLoadNotificationApps,
                    onSelectFilterMode = onSelectNotifFilterMode,
                    onSetAppAllowed = onSetNotifAppAllowed,
                    onSetAppExcluded = onSetNotifAppExcluded,
                    onBack = { activeSubPage = PixelSettingsSubPage.NOTIFICATIONS }
                )
            }
        }
        return
    }

    if (!isExpanded && activeSubPage == PixelSettingsSubPage.BUG_REPORTS) {
        BugReportSubPage(
            showHeader = true,
            onBack = { activeSubPage = PixelSettingsSubPage.PRO_ADVANCED }
        )
        return
    }

    @Composable
    fun SubPageDetailContent(page: PixelSettingsSubPage) {
        when (page) {
            PixelSettingsSubPage.NETWORK, PixelSettingsSubPage.MAIN -> {
                NetworkAndHotspotSettingsCard(
                    hotspotAutoWakeEnabled = uiState.hotspotAutoWakeEnabled,
                    allowHotspotPasswordSharing = uiState.allowHotspotPasswordSharing,
                    lanHttpPortalEnabled = uiState.lanHttpPortalEnabled,
                    backgroundAutoReconnectDefault = uiState.backgroundAutoReconnectDefault,
                    wakeOnDemandCommandsEnabled = uiState.wakeOnDemandCommandsEnabled,
                    showDeviceLatencyTelemetry = uiState.showDeviceLatencyTelemetry,
                    autoSwitchSameWifiEnabled = uiState.autoSwitchSameWifiEnabled,
                    chatAutoSwitchWifiForFiles = uiState.chatAutoSwitchWifiForFiles,
                    chatAutoDownloadIncomingFiles = uiState.chatAutoDownloadIncomingFiles,
                    onHotspotAutoWakeChange = onHotspotAutoWakeChange,
                    onAllowHotspotPasswordSharingChange = onAllowHotspotPasswordSharingChange,
                    onLanHttpPortalChange = onLanHttpPortalChange,
                    onBackgroundAutoReconnectChange = onBackgroundAutoReconnectChange,
                    onWakeOnDemandCommandsChange = onWakeOnDemandCommandsChange,
                    onShowDeviceLatencyTelemetryChange = onShowDeviceLatencyTelemetryChange,
                    onAutoSwitchSameWifiChange = onAutoSwitchSameWifiChange,
                    onChatAutoSwitchWifiForFilesChange = onChatAutoSwitchWifiForFilesChange,
                    onChatAutoDownloadIncomingFilesChange = onChatAutoDownloadIncomingFilesChange,
                    topologyMode = uiState.topologyMode,
                    showAllDiscoveryRoles = uiState.showAllDiscoveryRoles,
                    defaultAccessPermissions = uiState.defaultAccessPermissions,
                    onTopologyModeChange = onTopologyModeChange,
                    onShowAllDiscoveryRolesChange = onShowAllDiscoveryRolesChange,
                    onDefaultAccessPermissionsChange = onDefaultAccessPermissionsChange
                )
            }

            PixelSettingsSubPage.NOTIFICATIONS -> {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    NotificationsAndOtpSettingsCard(
                        autoCopyIncomingOtp = uiState.autoCopyIncomingOtp,
                        twoWayNotificationDismissSync = uiState.twoWayNotificationDismissSync,
                        onAutoCopyIncomingOtpChange = onAutoCopyIncomingOtpChange,
                        onTwoWayNotificationDismissSyncChange = onTwoWayNotificationDismissSyncChange,
                        onOpenAppFilterPage = { activeSubPage = PixelSettingsSubPage.NOTIFICATION_APP_FILTER }
                    )
                    NotificationCustomizationCard(
                        config = notifCustomConfig,
                        onUpdateConfig = { updated ->
                            settingsStore.setNotificationCustomizationConfig(updated)
                        }
                    )
                }
            }

            PixelSettingsSubPage.AUDIO_HEADPHONES -> {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    HeadphoneRoutingCategoryCard(
                        handoffState = uiState.headphoneHandoff,
                        backpackSpeakerFirewallEnabled = uiState.backpackSpeakerFirewallEnabled,
                        onRoutingModeChange = onRoutingModeChange,
                        onSelectHeadphone = onSelectHeadphone,
                        onRefreshHeadphones = onRefreshHeadphones,
                        onBackpackFirewallChange = onBackpackFirewallChange
                    )
                    VoiceAnnouncementSettingsCard(
                        announceCallerIdOnReceiver = uiState.announceCallerIdOnReceiver,
                        announceCallerIdOnHostAccessories = uiState.announceCallerIdOnHostAccessories,
                        autoReadIncomingSmsAloud = uiState.autoReadIncomingSmsAloud,
                        onAnnounceCallerIdOnReceiverChange = onAnnounceCallerIdOnReceiverChange,
                        onAnnounceCallerIdOnHostAccessoriesChange = onAnnounceCallerIdOnHostAccessoriesChange,
                        onAutoReadIncomingSmsAloudChange = onAutoReadIncomingSmsAloudChange
                    )
                    Surface(
                        shape = RoundedCornerShape(28.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(modifier = Modifier.padding(18.dp)) {
                            MinimalistSwitchRow(
                                icon = painterResource(R.drawable.ic_volume_up),
                                title = "Auto-Play Open Group Audio",
                                checked = uiState.autoPlayOpenGroupAudio,
                                onCheckedChange = onAutoPlayOpenGroupAudioChange,
                                switchTestTag = "auto_play_open_group_audio_switch"
                            )
                        }
                    }
                }
            }

            PixelSettingsSubPage.PERMISSIONS -> {
                ReadinessScreen(
                    capabilities = uiState.capabilities,
                    hotspotWarning = hotspotWarning,
                    batteryOptimizationIntent = batteryOptimizationIntent,
                    hotspotSettingsIntent = hotspotSettingsIntent,
                    dndPolicyIntent = dndPolicyIntent,
                    isCompact = isCompact,
                    onRequestRuntimePermissions = onRequestRuntimePermissions,
                    onRequestCapabilityPermissions = onRequestCapabilityPermissions,
                    onRefresh = onRefreshReadiness
                )
            }

            PixelSettingsSubPage.PRO_ADVANCED -> {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    ProAdvancedSettingsCard(
                        allowReceiverStudioBroadcast = uiState.allowReceiverStudioBroadcast,
                        requireFileAcceptConfirmation = uiState.requireFileAcceptConfirmation,
                        onAllowReceiverStudioBroadcastChange = onAllowReceiverStudioBroadcastChange,
                        onRequireFileAcceptConfirmationChange = onRequireFileAcceptConfirmationChange,
                        connectionPriority = uiState.connectionPriority,
                        onConnectionPriorityChange = onConnectionPriorityChange,
                        selectedHotspotBand = localHotspotBand,
                        onHotspotBandChange = { band ->
                            localHotspotBand = band
                            onHotspotBandChange(band)
                        },
                        wakeOnDemandCommandsEnabled = uiState.wakeOnDemandCommandsEnabled,
                        onWakeOnDemandCommandsChange = onWakeOnDemandCommandsChange,
                        developerDiagnosticsEnabled = uiState.developerDiagnosticsEnabled,
                        onDeveloperDiagnosticsChange = onDeveloperDiagnosticsChange,
                        onOpenDeveloperDiagnostics = { activeSubPage = PixelSettingsSubPage.DEVELOPER_DIAGNOSTICS },
                        onOpenBugReports = { activeSubPage = PixelSettingsSubPage.BUG_REPORTS },
                        ftpServerState = uiState.clipboardQuickShare.ftpServerState,
                        onToggleFtpServer = onToggleFtpServer,
                        isProxyRunning = uiState.localNode.isHotspotOrProxySharingActive,
                        isMailRelayActive = uiState.isBridgeServiceActive,
                        isAutoBypassConnected = isAutoBypassConnected,
                        onOpenAccessibilitySettings = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                )
                            }
                        },
                        networkTelemetry = uiState.networkTelemetry,
                        isCompact = isCompact
                    )

                    PowerModulesCategoryCard(
                        modules = uiState.backpackFirewall.modules,
                        onToggleModule = onToggleModule,
                        onOpenDedicatedPage = { activeSubPage = PixelSettingsSubPage.POWER_MODULES },
                        powerTaskGate = uiState.powerTaskGate,
                        osCapabilities = uiState.osCapabilities,
                        onToggleLowBatteryGate = onLowBatteryGateChange
                    )
                }
            }

            PixelSettingsSubPage.DEVELOPER_DIAGNOSTICS -> {
                ProtocolScreen(
                    uiState = uiState,
                    isExpanded = isExpanded,
                    onSelectKind = onSelectPacketKind,
                    onConnectByIp = onConnectByIp
                )
            }

            PixelSettingsSubPage.BUG_REPORTS -> {
                BugReportSubPage(
                    showHeader = !isExpanded,
                    onBack = { activeSubPage = PixelSettingsSubPage.PRO_ADVANCED }
                )
            }

            PixelSettingsSubPage.POWER_MODULES -> {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    PowerModulesCategoryCard(
                        modules = uiState.backpackFirewall.modules,
                        onToggleModule = onToggleModule,
                        powerTaskGate = uiState.powerTaskGate,
                        osCapabilities = uiState.osCapabilities,
                        onToggleLowBatteryGate = onLowBatteryGateChange
                    )
                    Surface(
                        shape = RoundedCornerShape(28.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("power_modules_dedicated_details")
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "BATTERY & OS CAPABILITY GATE",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = if (uiState.powerTaskGate.autoGateEnabled) {
                                    "Low-battery sync gate is active. Non-critical transfers pause at or below 20% battery."
                                } else {
                                    "Low-battery sync gate is off. Sync continues at all battery levels."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            PixelSettingsSubPage.NOTIFICATION_APP_FILTER -> Unit
        }
    }

    // Tablet / Desktop 2-Pane Master-Detail Layout (Adaptive Tablet Settings style)
    if (isExpanded) {
        val tabletDetailPage = if (activeSubPage == PixelSettingsSubPage.MAIN) {
            PixelSettingsSubPage.NETWORK
        } else {
            activeSubPage
        }
        BackHandler(
            enabled = tabletDetailPage == PixelSettingsSubPage.DEVELOPER_DIAGNOSTICS ||
                tabletDetailPage == PixelSettingsSubPage.BUG_REPORTS ||
                tabletDetailPage == PixelSettingsSubPage.POWER_MODULES
        ) {
            activeSubPage = PixelSettingsSubPage.PRO_ADVANCED
        }
        Row(
            modifier = Modifier
                .fillMaxSize()
                .testTag("settings_tablet_split_pane")
        ) {
            LazyColumn(
                modifier = Modifier
                    .weight(0.45f)
                    .fillMaxSize()
                    .testTag("settings_lazy_column"),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                    )
                }

                item {
                    HelpGuideTopCard(
                        isExpanded = true,
                        onClick = { showVisualHelpModal = true }
                    )
                }

                item {
                    TransportSwitchMenuCard(
                        peers = connectedPeers,
                        activeTransport = activeTransport,
                        autoSwitchSameWifiEnabled = uiState.autoSwitchSameWifiEnabled,
                        onSwitchToWifi = onSwitchToWifi,
                        onSwitchToBluetooth = onSwitchToBluetooth,
                        onAutoSwitchSameWifiChange = onAutoSwitchSameWifiChange
                    )
                }

                item {
                    AppearanceAndAudioCategoryCard(
                        themeMode = uiState.themeMode,
                        fontPreset = uiState.fontPreset,
                        dynamicColor = uiState.dynamicColor,
                        materialPalette = uiState.materialPalette,
                        onThemeModeChange = onThemeModeChange,
                        onFontPresetChange = onFontPresetChange,
                        onDynamicColorChange = onDynamicColorChange,
                        onMaterialPaletteChange = onMaterialPaletteChange
                    )
                }

                item {
                    PixelCategoryListSection(
                        selectedSubPage = tabletDetailPage,
                        onSelectSubPage = { activeSubPage = it }
                    )
                }

                item {
                    RemotePreviewCacheRowCard()
                }

                item {
                    ClearSavedDevicesRowCard(
                        savedCount = uiState.savedPeers.size + savedAccessories.size,
                        onClearSavedDevices = onClearSavedDevices
                    )
                }

                item {
                    ShutDownAppRowCard(onShutDownApp = onShutDownApp)
                }

                item {
                    AboutVersionRowCard()
                }
            }

            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (tabletDetailPage == PixelSettingsSubPage.BUG_REPORTS) {
                Column(
                    modifier = Modifier
                        .weight(0.55f)
                        .fillMaxSize()
                        .padding(horizontal = 24.dp, vertical = 14.dp)
                        .testTag("settings_tablet_detail_pane"),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconButton(
                            onClick = { activeSubPage = PixelSettingsSubPage.PRO_ADVANCED },
                            modifier = Modifier.testTag("tablet_detail_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to Pro & Advanced Settings"
                            )
                        }
                        Text(
                            text = tabletDetailPage.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        BugReportSubPage(
                            showHeader = false,
                            onBack = { activeSubPage = PixelSettingsSubPage.PRO_ADVANCED }
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .weight(0.55f)
                        .fillMaxSize()
                        .testTag("settings_tablet_detail_pane"),
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (tabletDetailPage == PixelSettingsSubPage.DEVELOPER_DIAGNOSTICS ||
                                tabletDetailPage == PixelSettingsSubPage.POWER_MODULES
                            ) {
                                IconButton(
                                    onClick = { activeSubPage = PixelSettingsSubPage.PRO_ADVANCED },
                                    modifier = Modifier.testTag("tablet_detail_back_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Back to Pro & Advanced Settings"
                                    )
                                }
                            }
                            Text(
                                text = tabletDetailPage.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    item {
                        SubPageDetailContent(page = tabletDetailPage)
                    }
                }
            }
        }
        return
    }

    // Phone Sub-Page View
    if (activeSubPage != PixelSettingsSubPage.MAIN) {
        val parentSubPage = when (activeSubPage) {
            PixelSettingsSubPage.DEVELOPER_DIAGNOSTICS,
            PixelSettingsSubPage.POWER_MODULES -> PixelSettingsSubPage.PRO_ADVANCED
            else -> PixelSettingsSubPage.MAIN
        }
        BackHandler {
            activeSubPage = parentSubPage
        }
        Box(
            modifier = Modifier
                .fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp)
            ) {
                com.omni.bridge.ui.components.SafeSubpageHeader(
                    title = activeSubPage.title,
                    onBack = { activeSubPage = parentSubPage },
                    backTestTag = "settings_subpage_back_button"
                )

                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("settings_subpage_lazy_column"),
                    contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    item {
                        SubPageDetailContent(page = activeSubPage)
                    }
                }
            }
        }
        return
    }

    // Phone Main Pixel-Style Settings List
    Box(
        modifier = Modifier
            .fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 580.dp)
                .testTag("settings_lazy_column"),
            contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                        .testTag("settings_screen_header")
                )
            }

            // 1. Visual Button & Feature Guide Card (Zero Subtitle)
            item {
                HelpGuideTopCard(
                    isExpanded = false,
                    onClick = { showVisualHelpModal = true }
                )
            }

            // 1b. Instant Wi-Fi / Bluetooth Transport Switcher Card
            item {
                TransportSwitchMenuCard(
                    peers = connectedPeers,
                    activeTransport = activeTransport,
                    autoSwitchSameWifiEnabled = uiState.autoSwitchSameWifiEnabled,
                    onSwitchToWifi = onSwitchToWifi,
                    onSwitchToBluetooth = onSwitchToBluetooth,
                    onAutoSwitchSameWifiChange = onAutoSwitchSameWifiChange
                )
            }

            // 2. Appearance & Typography Card (Theme, Font, Dynamic Color)
            item {
                AppearanceAndAudioCategoryCard(
                    themeMode = uiState.themeMode,
                    fontPreset = uiState.fontPreset,
                    dynamicColor = uiState.dynamicColor,
                    materialPalette = uiState.materialPalette,
                    onThemeModeChange = onThemeModeChange,
                    onFontPresetChange = onFontPresetChange,
                    onDynamicColorChange = onDynamicColorChange,
                    onMaterialPaletteChange = onMaterialPaletteChange
                )
            }

            // 3. Clean Pixel-Style Category Rows + Bottom Pro & Advanced Section
            item {
                PixelCategoryListSection(
                    selectedSubPage = null,
                    onSelectSubPage = { activeSubPage = it }
                )
            }

            // 3b. Remote Preview Cache Row
            item {
                RemotePreviewCacheRowCard()
            }

            // 4. Clear Saved Devices Row
            item {
                ClearSavedDevicesRowCard(
                    savedCount = uiState.savedPeers.size + savedAccessories.size,
                    onClearSavedDevices = onClearSavedDevices
                )
            }

            // 5. Shut Down App Row
            item {
                ShutDownAppRowCard(onShutDownApp = onShutDownApp)
            }

            // 6. Version Badge Row
            item {
                AboutVersionRowCard()
            }
        }
    }
}

@Composable
private fun HelpGuideTopCard(
    isExpanded: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onClick)
            .testTag("help_section_toggle"),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(38.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_help_outline_outlined),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                Text(
                    text = "Button & Feature Guide",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }

            FilledTonalButton(
                onClick = onClick,
                shape = RoundedCornerShape(999.dp)
            ) {
                Icon(
                    painter = if (isExpanded) painterResource(R.drawable.ic_open_in_full) else painterResource(R.drawable.ic_auto_awesome),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Guide", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun PixelCategoryListSection(
    selectedSubPage: PixelSettingsSubPage?,
    onSelectSubPage: (PixelSettingsSubPage) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PixelSettingsCategoryRow(
            title = "Network & Hotspot",
            icon = painterResource(R.drawable.ic_wifi),
            selected = selectedSubPage == PixelSettingsSubPage.NETWORK,
            onClick = { onSelectSubPage(PixelSettingsSubPage.NETWORK) },
            rowTestTag = "pixel_row_network"
        )

        PixelSettingsCategoryRow(
            title = "Notifications & OTP",
            icon = Icons.Default.Notifications,
            selected = selectedSubPage == PixelSettingsSubPage.NOTIFICATIONS,
            onClick = { onSelectSubPage(PixelSettingsSubPage.NOTIFICATIONS) },
            rowTestTag = "pixel_row_notifications"
        )

        PixelSettingsCategoryRow(
            title = "Audio & Headphones",
            icon = painterResource(R.drawable.ic_headphones),
            selected = selectedSubPage == PixelSettingsSubPage.AUDIO_HEADPHONES,
            onClick = { onSelectSubPage(PixelSettingsSubPage.AUDIO_HEADPHONES) },
            rowTestTag = "pixel_row_audio"
        )

        PixelSettingsCategoryRow(
            title = "Permissions & System Check",
            icon = painterResource(R.drawable.ic_verified_user_outlined),
            selected = selectedSubPage == PixelSettingsSubPage.PERMISSIONS,
            onClick = { onSelectSubPage(PixelSettingsSubPage.PERMISSIONS) },
            rowTestTag = "readiness_section_toggle"
        )

        // Separate Pro & Experienced User Section at the bottom
        PixelSettingsCategoryRow(
            title = "Pro & Advanced Settings",
            icon = painterResource(R.drawable.ic_tune),
            selected = selectedSubPage == PixelSettingsSubPage.PRO_ADVANCED,
            onClick = { onSelectSubPage(PixelSettingsSubPage.PRO_ADVANCED) },
            rowTestTag = "pixel_row_pro_advanced"
        )
    }
}

@Composable
private fun ClearSavedDevicesRowCard(
    savedCount: Int,
    onClearSavedDevices: () -> Unit
) {
    var showConfirm by rememberSaveable { mutableStateOf(false) }

    Surface(
        onClick = { showConfirm = true },
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_clear_saved_devices_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_devices),
                    contentDescription = "Clear Saved Devices",
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Clear Saved Devices",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = if (savedCount > 0) "Reset ($savedCount)" else "Empty",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = if (savedCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_devices),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            },
            title = { Text("Clear Saved Devices?", fontWeight = FontWeight.Bold) },
            text = {
                Text("Removes all saved phones, tablets, and Bluetooth audio accessories until you pair anew.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirm = false
                        onClearSavedDevices()
                    },
                    modifier = Modifier.testTag("confirm_clear_saved_devices_button")
                ) {
                    Text("Clear All")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun ShutDownAppRowCard(
    onShutDownApp: () -> Unit
) {
    var showConfirm by rememberSaveable { mutableStateOf(false) }

    Surface(
        onClick = { showConfirm = true },
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_shutdown_app_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Shut down Bridge",
                    tint = MaterialTheme.colorScheme.error
                )
                Text(
                    text = "Shut Down App",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            Text(
                text = "Exit",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.error
            )
        }
    }

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            icon = {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("Shut Down Bridge?", fontWeight = FontWeight.Bold) },
            text = {
                Text("Disconnects active devices, stops background services and notifications, and closes the app completely.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirm = false
                        onShutDownApp()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("confirm_shutdown_app_button")
                ) {
                    Text("Shut Down")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AboutVersionRowCard() {
    var showAboutSheet by rememberSaveable { mutableStateOf(false) }

    Surface(
        onClick = { showAboutSheet = true },
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_about_version_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_launcher_foreground),
                    contentDescription = "Bridge logo",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
                Column {
                    Text(
                        text = "Bridge",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Zero-Cloud P2P Bridge",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Text(
                    text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }

    if (showAboutSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAboutSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.testTag("about_bridge_sheet")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_launcher_foreground),
                        contentDescription = "Bridge logo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(16.dp))
                    )
                    Column {
                        Text(
                            text = "Bridge",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "v${BuildConfig.VERSION_NAME} · Build ${BuildConfig.VERSION_CODE} · Android 8–16+",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = JetBrainsMonoFamily,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                AboutInfoRow(
                    title = "Architecture",
                    detail = "Pure-Kotlin :core-protocol + native :app engine with zero cloud servers or accounts."
                )
                AboutInfoRow(
                    title = "Security & Privacy",
                    detail = "mTLS 1.3/1.2, SPAKE2 / SB2 QR, LinkSeal (XChaCha20-Poly1305 / AES-256-GCM), TinkEncryptedPrefs, and 4-pillar Banking & UPI Guard."
                )
                AboutInfoRow(
                    title = "Open-Source Stack",
                    detail = "Jetpack Compose, Material 3, Media3, Google Tink, NanoHTTPD, Java-WebSocket, ZXing, Kotlinx Coroutines & Serialization."
                )
                AboutInfoRow(
                    title = "License",
                    detail = "Apache License 2.0"
                )
            }
        }
    }
}

@Composable
private fun AboutInfoRow(title: String, detail: String) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RemotePreviewCacheRowCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cacheManager = remember(context) { com.omni.bridge.files.RemotePreviewCacheManager(context) }
    var cacheBytes by remember { mutableStateOf(0L) }
    var isClearing by remember { mutableStateOf(false) }

    LaunchedEffect(isClearing) {
        if (!isClearing) {
            cacheBytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                cacheManager.cacheSizeBytes()
            }
        }
    }

    val cacheLabel = remember(cacheBytes) {
        if (cacheBytes <= 0L) "Empty"
        else com.omni.bridge.ui.files.formatFileSizeBytes(cacheBytes)
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_remote_preview_cache_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_storage),
                    contentDescription = "Remote preview cache",
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Preview Cache · $cacheLabel",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(
                onClick = {
                    isClearing = true
                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        cacheManager.clearAllCache()
                        cacheBytes = 0L
                        isClearing = false
                    }
                },
                enabled = cacheBytes > 0L && !isClearing,
                modifier = Modifier.testTag("settings_clear_preview_cache_button")
            ) {
                Text(if (isClearing) "Clearing..." else "Clear Cache")
            }
        }
    }
}

