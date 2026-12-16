package com.omni.bridge.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.CallBridgeState
import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.ControlPacket
import com.omni.bridge.DataSyncScope
import com.omni.bridge.FileExplorerUiState
import com.omni.bridge.HotspotBand
import com.omni.bridge.HotspotWakeState
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.PersonalDataUiState
import com.omni.bridge.R
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportHealthState
import com.omni.bridge.TransportType
import com.omni.bridge.audio.WalkieTalkieUiState
import com.omni.bridge.data.DeviceChatFilter
import com.omni.bridge.data.DeviceChatHubUiState
import com.omni.bridge.data.DeviceChatItem
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.files.MediaBucketFilter
import com.omni.bridge.transport.NetworkTelemetryDashboardState
import com.omni.bridge.ui.comms.CommsWorkspaceMode
import com.omni.bridge.ui.comms.DeviceChatAndMediaHubView
import com.omni.bridge.ui.device.DedicatedTrackpadDialog
import com.omni.bridge.ui.device.DeviceConnectionOverviewCard
import com.omni.bridge.ui.device.GatheredDeviceNotificationsView
import com.omni.bridge.ui.device.PerDeviceSettingsPage
import com.omni.bridge.ui.device.PersistentDeviceTopHeader
import com.omni.bridge.ui.onboarding.PreConnectScope
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.MaterialThemePalette

private enum class WorkspaceSubTab(
    val id: Int,
    val label: String,
    val testTag: String
) {
    ALERTS(0, "Alerts", "workspace_tab_notifs"),
    CALLS(1, "Calls", "workspace_tab_calls"),
    MESSAGES(2, "Messages", "workspace_tab_sms"),
    FILES(3, "Files", "workspace_tab_files"),
    CHAT(4, "Chat", "workspace_tab_chat_hub")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceWorkspaceScreen(
    peerId: String,
    peer: PeerDeviceState?,
    savedPeer: SavedPeerRecord?,
    isHubRole: Boolean,
    topologyMode: TopologyMode = TopologyMode.SIMULTANEOUS,
    isExpanded: Boolean = false,
    health: TransportHealthState,
    hotspotState: HotspotWakeState,
    allowHotspotPasswordSharing: Boolean,
    allowReceiverStudioBroadcast: Boolean = false,
    selectedSimSlotIndex: Int = -1,
    callState: CallBridgeState,
    personalData: PersonalDataUiState,
    dismissedCommsCapabilityNotice: Boolean,
    fileState: FileExplorerUiState,
    peers: List<PeerDeviceState>,
    exoPlayer: ExoPlayer?,
    playbackProgressFraction: Float,
    mirroredNotifications: List<ControlPacket.MirroredNotificationPacket>,
    hostFilterMode: NotificationFilterMode,
    showBackButton: Boolean = true,
    onBack: () -> Unit,
    onDismissCommsNotice: () -> Unit,
    onDialNumber: (String, Int) -> Unit,
    onSendSms: (String, String, Long?, Int) -> Unit,
    onSelectSmsThread: (Long, String?) -> Unit,
    onSyncContacts: () -> Unit,
    onSyncCallHistory: () -> Unit,
    onSyncSmsThreads: () -> Unit,
    onLoadOlderCommsPage: (DataSyncScope) -> Unit,
    onCopyOtp: (String) -> Unit,
    onMutateContact: (ControlPacket.RemoteContactMutationCommand) -> Unit = {},
    onDeleteCallLog: (Long) -> Unit = {},
    onSelectSimSlotIndex: (Int) -> Unit = {},
    onRefreshDirectory: () -> Unit,
    onOpenDirectory: (String) -> Unit,
    onNavigateUp: () -> Unit,
    onSelectBucketFilter: (MediaBucketFilter) -> Unit = {},
    onPlayStreamEntry: (RemoteFileEntry) -> Unit,
    onCloseStreamEntry: () -> Unit,
    onDownloadEntry: (RemoteFileEntry) -> Unit,
    onRequestUploadFile: () -> Unit,
    onTriggerTransportElevation: () -> Unit,
    onCastEntryToStudio: (RemoteFileEntry) -> Unit,
    onToggleRequireFileAcceptConfirmation: (Boolean) -> Unit = {},
    onApproveIncomingTransfer: (String) -> Unit = {},
    onCancelOrRemoveTransfer: (String) -> Unit = {},
    onClearCompletedTransfers: () -> Unit = {},
    onDismissNotification: (String) -> Unit,
    onReplyNotification: (String, String) -> Unit,
    onClearAllNotifications: () -> Unit = {},
    onConnectBluetooth: () -> Unit,
    onEscalateWifiDirect: () -> Unit,
    onEscalateHotspot: (HotspotBand) -> Unit,
    onAskHostHotspotPassword: () -> Unit,
    onToggleBtOnHotspot: (Boolean) -> Unit,
    onToggleRemoteBackpackMode: (Boolean) -> Unit,
    onSetAllowHotspotPasswordSharing: (Boolean) -> Unit,
    onSetAllowReceiverStudioBroadcast: (Boolean) -> Unit = {},
    onRenamePeer: (String) -> Unit = {},
    onDisconnectKeepSaved: () -> Unit = {},
    onRemovePeerPermanently: () -> Unit = {},
    onSetTopologyMode: (TopologyMode) -> Unit = {},
    onOpenSettingsForNotifApps: () -> Unit,
    onCheckScopePermissions: (PreConnectScope, () -> Unit) -> Unit = { _, action -> action() },
    walkieTalkieState: WalkieTalkieUiState = WalkieTalkieUiState(),
    onToggleWalkieTalkie: () -> Unit = {},
    isPeerSecurityVerified: Boolean = false,
    onOpenSecurityVerification: () -> Unit = {},
    onOpenRemoteScreenDialog: () -> Unit = {},
    onSendRemoteInputJson: (String) -> Unit = {},
    onSendDtmf: (Char) -> Unit = {},
    onRequestHostStorageAccess: () -> Unit = onRefreshDirectory,
    onRequestHostAccessibility: (String) -> Unit = {},
    dismissedFilesStorageNotice: Boolean = false,
    onDismissFilesStorageNotice: () -> Unit = {},
    showDeviceLatencyTelemetry: Boolean = false,
    networkTelemetry: NetworkTelemetryDashboardState = NetworkTelemetryDashboardState(),
    activeSpeakingSmsMessageId: Long? = null,
    onSpeakSmsMessage: (messageId: Long, senderDisplayName: String, body: String) -> Unit = { _, _, _ -> },
    onStopSpeakingSms: () -> Unit = {},
    chatHubState: DeviceChatHubUiState = DeviceChatHubUiState(),
    onSelectChatFilter: (DeviceChatFilter) -> Unit = {},
    onReadClipboardForChat: () -> String = { "" },
    onCopyChatText: (String) -> Unit = {},
    onSendChatText: (String) -> Unit = {},
    onSendChatMediaUris: (List<android.net.Uri>) -> Unit = {},
    onStartChatVoiceRecording: () -> Unit = {},
    onStopChatVoiceRecording: (Boolean) -> Unit = {},
    onPlayOrPauseChatAudio: (DeviceChatItem) -> Unit = {},
    onSaveChatItemToDownloads: (DeviceChatItem) -> Unit = {},
    onOpenChatForwardSheet: (DeviceChatItem) -> Unit = {},
    onDeleteChatItem: (String) -> Unit = {},
    onDismissChatStatusBanner: () -> Unit = {},
    chatAutoSwitchWifiForFiles: Boolean = true,
    onToggleChatAutoSwitchWifi: ((Boolean) -> Unit)? = null,
    onPulseConnectionNow: () -> Unit = {},
    onSyncNotificationsNow: () -> Unit = {},
    appThemeMode: AppThemeMode = AppThemeMode.NIGHT,
    appFontPreset: AppFontPreset = AppFontPreset.PREMIUM,
    dynamicColor: Boolean = true,
    materialPalette: MaterialThemePalette = MaterialThemePalette.COBALT_BRIDGE
) {
    val isPeerConnected = peer != null && peer.connectionLifecycleState == ConnectionLifecycleState.CONNECTED
    val hasSimCard = peer?.hasSimCard ?: savedPeer?.hasSimCard ?: false
    val defaultInitialTab = remember(isExpanded, hasSimCard) {
        when {
            !isExpanded -> WorkspaceSubTab.ALERTS.id
            hasSimCard -> WorkspaceSubTab.CALLS.id
            else -> WorkspaceSubTab.FILES.id
        }
    }
    var selectedSubTab by remember { mutableIntStateOf(defaultInitialTab) }
    var showDeviceSettings by remember { mutableStateOf(false) }
    var showInlineLatencyChart by remember { mutableStateOf(false) }
    var showTrackpadDialog by remember { mutableStateOf(false) }

    val peerChatMessages = remember(chatHubState.threadsByPeerId, peerId) {
        chatHubState.itemsForPeer(peerId, DeviceChatFilter.ALL)
    }

    val effectivePeerLatencyMs = remember(peer?.rttMs, networkTelemetry.currentLatencyMs) {
        val peerRtt = peer?.rttMs?.toInt() ?: 0
        if (peerRtt > 0) peerRtt else networkTelemetry.currentLatencyMs
    }
    val peerScopedTelemetry = remember(networkTelemetry, peer, effectivePeerLatencyMs) {
        if (peer == null) {
            networkTelemetry
        } else {
            val transportName = when (peer.activeTransport) {
                TransportType.WIFI_DIRECT -> "Wi-Fi Direct"
                TransportType.HOTSPOT_AP -> "Hotspot AP"
                TransportType.LAN_MDNS -> "LAN Wi-Fi"
                TransportType.BLUETOOTH_RFCOMM -> "Bluetooth"
                else -> networkTelemetry.activeProtocolLabel
            }
            networkTelemetry.copy(
                currentLatencyMs = effectivePeerLatencyMs,
                activeProtocolLabel = if (networkTelemetry.isWebSocketSessionActive) {
                    networkTelemetry.activeProtocolLabel
                } else {
                    transportName
                }
            )
        }
    }

    val peerRole = peer?.topologyMode ?: savedPeer?.topologyMode ?: if (hasSimCard) TopologyMode.HOST else TopologyMode.RECEIVER
    val peerRoleLabel = if (peerRole == TopologyMode.RECEIVER) "Receiver" else "Host"
    val peerSdkVersion: Int? = peer?.takeIf { it.hasLiveTelemetry }?.capabilities?.androidSdkVersion?.takeIf { it > 0 }
    val simSlotLabels = peer?.capabilities?.simSlotLabels?.ifEmpty { savedPeer?.simSlotLabels.orEmpty() }.orEmpty()
    val displayName = peer?.customAliasName?.takeIf { it.isNotBlank() }
        ?: savedPeer?.customName?.takeIf { it.isNotBlank() }
        ?: peer?.deviceName
        ?: "Companion Device"

    // On expanded 2-panel desktop layouts, the Left Rail already displays Mirrored Notifications,
    // so avoid duplicating Alerts as a right-pane tab.
    val visibleTabs = remember(hasSimCard, isExpanded) {
        buildList {
            if (!isExpanded) add(WorkspaceSubTab.ALERTS)
            if (hasSimCard) {
                add(WorkspaceSubTab.CALLS)
                add(WorkspaceSubTab.MESSAGES)
            }
            add(WorkspaceSubTab.FILES)
            add(WorkspaceSubTab.CHAT)
        }
    }

    LaunchedEffect(hasSimCard, isPeerConnected, isExpanded, visibleTabs) {
        if (visibleTabs.none { it.id == selectedSubTab }) {
            selectedSubTab = visibleTabs.first().id
        } else if (!isPeerConnected && hasSimCard && selectedSubTab != WorkspaceSubTab.CALLS.id) {
            selectedSubTab = WorkspaceSubTab.CALLS.id
        }
    }

    LaunchedEffect(peer) {
        if (peer == null) {
            showTrackpadDialog = false
        }
    }

    if (showBackButton || showDeviceSettings) {
        BackHandler {
            if (showDeviceSettings) {
                showDeviceSettings = false
            } else {
                onBack()
            }
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("device_workspace_screen"),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            PersistentDeviceTopHeader(
                displayName = displayName,
                peerRoleLabel = peerRoleLabel,
                peer = peer,
                showBackButton = showBackButton || showDeviceSettings,
                showDeviceSettings = showDeviceSettings,
                onBackClick = {
                    if (showDeviceSettings) showDeviceSettings = false else onBack()
                },
                onToggleSettingsClick = { showDeviceSettings = !showDeviceSettings },
                onOpenTrackpadClick = { showTrackpadDialog = true },
                peerId = peerId,
                walkieTalkieState = walkieTalkieState,
                onToggleWalkieTalkie = onToggleWalkieTalkie
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (showDeviceSettings) {
                PerDeviceSettingsPage(
                    displayName = displayName,
                    peer = peer,
                    savedPeer = savedPeer,
                    isHubRole = isHubRole,
                    topologyMode = topologyMode,
                    peerSdkVersion = peerSdkVersion,
                    health = health,
                    hotspotState = hotspotState,
                    allowHotspotPasswordSharing = allowHotspotPasswordSharing,
                    allowReceiverStudioBroadcast = allowReceiverStudioBroadcast,
                    showDeviceLatencyTelemetry = showDeviceLatencyTelemetry,
                    peerTelemetry = peerScopedTelemetry,
                    onConnectBluetooth = onConnectBluetooth,
                    onEscalateWifiDirect = onEscalateWifiDirect,
                    onEscalateHotspot = onEscalateHotspot,
                    onAskHostHotspotPassword = onAskHostHotspotPassword,
                    onToggleBtOnHotspot = onToggleBtOnHotspot,
                    onToggleRemoteBackpackMode = onToggleRemoteBackpackMode,
                    onSetAllowHotspotPasswordSharing = onSetAllowHotspotPasswordSharing,
                    onSetAllowReceiverStudioBroadcast = onSetAllowReceiverStudioBroadcast,
                    onRenamePeer = onRenamePeer,
                    onDisconnectKeepSaved = onDisconnectKeepSaved,
                    onRemovePeerPermanently = onRemovePeerPermanently,
                    onSetTopologyMode = onSetTopologyMode,
                    onSendRemoteInputJson = onSendRemoteInputJson
                )
            } else {
                val selectedTabIndex = visibleTabs.indexOfFirst { it.id == selectedSubTab }.coerceAtLeast(0)

                Column(modifier = Modifier.fillMaxSize()) {
                    PrimaryTabRow(
                        selectedTabIndex = selectedTabIndex,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("workspace_subtab_bar")
                    ) {
                        visibleTabs.forEach { tab ->
                            val isTabEnabled = isPeerConnected || tab == WorkspaceSubTab.CALLS
                            val badgeCount = if (!isPeerConnected) 0 else when (tab) {
                                WorkspaceSubTab.ALERTS -> mirroredNotifications.size
                                WorkspaceSubTab.CHAT -> peerChatMessages.size
                                else -> 0
                            }
                            Tab(
                                selected = tab.id == selectedSubTab,
                                enabled = isTabEnabled,
                                onClick = { if (isTabEnabled) selectedSubTab = tab.id },
                                modifier = Modifier
                                    .alpha(if (isTabEnabled) 1f else 0.38f)
                                    .testTag(tab.testTag),
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = tab.label,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (badgeCount > 0) {
                                            Badge {
                                                Text(
                                                    text = if (badgeCount > 99) "99+" else "$badgeCount",
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        }
                                    }
                                }
                            )
                        }
                    }

                    if (!isPeerConnected) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("workspace_disconnected_banner")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest
                                ) {
                                    Text(
                                        text = "Saved Offline",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                                Text(
                                    text = if (hasSimCard) "$peerRoleLabel · Call info read-only" else "$peerRoleLabel · Disconnected",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                FilledTonalButton(
                                    onClick = onConnectBluetooth,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    modifier = Modifier.height(34.dp)
                                ) {
                                    Text("Reconnect", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        if (!isPeerConnected && selectedSubTab != WorkspaceSubTab.CALLS.id) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .alpha(0.55f)
                                    .padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_link_off),
                                        contentDescription = "Disconnected",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(36.dp)
                                    )
                                    Text(
                                        text = "$displayName is disconnected",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = if (hasSimCard) {
                                            "Reconnect to use Messages, Files, and Chat. Cached call info remains viewable in Calls."
                                        } else {
                                            "Reconnect to use Files and Chat."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            when (selectedSubTab) {
                                WorkspaceSubTab.ALERTS.id -> GatheredDeviceNotificationsView(
                                    notifications = mirroredNotifications,
                                    isPeerConnected = isPeerConnected,
                                    hostFilterMode = hostFilterMode,
                                    onDismiss = onDismissNotification,
                                    onReply = onReplyNotification,
                                    onClearAll = onClearAllNotifications,
                                    onOpenSettingsForNotifApps = onOpenSettingsForNotifApps,
                                    onSyncNotificationsNow = onSyncNotificationsNow,
                                    topOverviewHeader = {
                                        DeviceConnectionOverviewCard(
                                            peerId = peerId,
                                            peer = peer,
                                            savedPeer = savedPeer,
                                            isPeerConnected = isPeerConnected,
                                            hasSimCard = hasSimCard,
                                            isHotspotActive = hotspotState.isActive ||
                                                hotspotState.isClientBoundToRemoteHotspot ||
                                                peer?.isHotspotOrProxySharingActive == true ||
                                                peer?.activeTransport == TransportType.HOTSPOT_AP,
                                            walkieTalkieState = walkieTalkieState,
                                            onToggleWalkieTalkie = onToggleWalkieTalkie,
                                            onQuickToggleHotspot = { onEscalateHotspot(hotspotState.activeBand) },
                                            isPeerSecurityVerified = isPeerSecurityVerified,
                                            onOpenSecurityVerification = onOpenSecurityVerification,
                                            onOpenAppFilter = onOpenSettingsForNotifApps,
                                            telemetry = peerScopedTelemetry,
                                            showInlineLatencyChart = showInlineLatencyChart,
                                            onToggleLatencyChart = { showInlineLatencyChart = !showInlineLatencyChart },
                                            onPulseConnectionNow = onPulseConnectionNow
                                        )
                                    }
                                )
                                WorkspaceSubTab.CALLS.id -> CommsHubScreen(
                                    callState = callState,
                                    personalData = personalData,
                                    peerName = displayName,
                                    isExpanded = isExpanded,
                                    forceSingleColumnInRightPane = isExpanded,
                                    hasConnectedPeer = isPeerConnected,
                                    workspaceMode = CommsWorkspaceMode.CALLS_ONLY,
                                    dismissedCapabilityNotice = dismissedCommsCapabilityNotice,
                                    onDismissCapabilityNotice = onDismissCommsNotice,
                                    onDialNumber = { num, slot -> if (isPeerConnected) onDialNumber(num, slot) },
                                    onSendSms = { a, b, t, s -> if (isPeerConnected) onSendSms(a, b, t, s) },
                                    onSelectSmsThread = { t, a -> if (isPeerConnected) onSelectSmsThread(t, a) },
                                    onSyncContacts = { if (isPeerConnected) onSyncContacts() },
                                    onSyncCallHistory = { if (isPeerConnected) onSyncCallHistory() },
                                    onSyncSmsThreads = { if (isPeerConnected) onSyncSmsThreads() },
                                    onLoadOlderPage = { sc -> if (isPeerConnected) onLoadOlderCommsPage(sc) },
                                    onCopyOtp = onCopyOtp,
                                    onMutateContact = { cmd -> if (isPeerConnected) onMutateContact(cmd) },
                                    onDeleteCallLog = { id -> if (isPeerConnected) onDeleteCallLog(id) },
                                    simSlotLabels = simSlotLabels,
                                    selectedSimSlotIndex = selectedSimSlotIndex,
                                    onSelectSimSlotIndex = onSelectSimSlotIndex,
                                    onSendDtmf = onSendDtmf,
                                    activeSpeakingSmsMessageId = activeSpeakingSmsMessageId,
                                    onSpeakSmsMessage = onSpeakSmsMessage,
                                    onStopSpeakingSms = onStopSpeakingSms,
                                    onSwitchToSmsTab = {
                                        if (hasSimCard && isPeerConnected) selectedSubTab = WorkspaceSubTab.MESSAGES.id
                                    }
                                )
                                WorkspaceSubTab.MESSAGES.id -> CommsHubScreen(
                                    callState = callState,
                                    personalData = personalData,
                                    peerName = displayName,
                                    isExpanded = isExpanded,
                                    forceSingleColumnInRightPane = isExpanded,
                                    hasConnectedPeer = isPeerConnected,
                                    workspaceMode = CommsWorkspaceMode.SMS_ONLY,
                                    dismissedCapabilityNotice = dismissedCommsCapabilityNotice,
                                    onDismissCapabilityNotice = onDismissCommsNotice,
                                    onDialNumber = onDialNumber,
                                    onSendSms = onSendSms,
                                    onSelectSmsThread = onSelectSmsThread,
                                    onSyncContacts = onSyncContacts,
                                    onSyncCallHistory = onSyncCallHistory,
                                    onSyncSmsThreads = onSyncSmsThreads,
                                    onLoadOlderPage = onLoadOlderCommsPage,
                                    onCopyOtp = onCopyOtp,
                                    onMutateContact = onMutateContact,
                                    onDeleteCallLog = onDeleteCallLog,
                                    simSlotLabels = simSlotLabels,
                                    selectedSimSlotIndex = selectedSimSlotIndex,
                                    onSelectSimSlotIndex = onSelectSimSlotIndex,
                                    onSendDtmf = onSendDtmf,
                                    activeSpeakingSmsMessageId = activeSpeakingSmsMessageId,
                                    onSpeakSmsMessage = onSpeakSmsMessage,
                                    onStopSpeakingSms = onStopSpeakingSms
                                )
                                WorkspaceSubTab.FILES.id -> FileExplorerScreen(
                                    fileState = if (isPeerConnected) fileState else fileState.copy(selectedPeerHost = null),
                                    peers = if (peer != null) listOf(peer) else emptyList(),
                                    isExpanded = isExpanded,
                                    forceSingleColumnInRightPane = isExpanded,
                                    exoPlayer = exoPlayer,
                                    playbackProgressFraction = playbackProgressFraction,
                                    onRefreshDirectory = onRefreshDirectory,
                                    onOpenDirectory = onOpenDirectory,
                                    onNavigateUp = onNavigateUp,
                                    onSelectBucketFilter = onSelectBucketFilter,
                                    onPlayStreamEntry = onPlayStreamEntry,
                                    onCloseStreamEntry = onCloseStreamEntry,
                                    onDownloadEntry = onDownloadEntry,
                                    onRequestUploadFile = onRequestUploadFile,
                                    onTriggerTransportElevation = onTriggerTransportElevation,
                                    onGoToDevicesTab = onBack,
                                    onCastEntryToStudio = onCastEntryToStudio,
                                    onToggleRequireFileAcceptConfirmation = onToggleRequireFileAcceptConfirmation,
                                    onApproveIncomingTransfer = onApproveIncomingTransfer,
                                    onCancelOrRemoveTransfer = onCancelOrRemoveTransfer,
                                    onClearCompletedTransfers = onClearCompletedTransfers,
                                    onRequestHostStorageAccess = onRequestHostStorageAccess,
                                    dismissedFilesStorageNotice = dismissedFilesStorageNotice,
                                    onDismissFilesStorageNotice = onDismissFilesStorageNotice
                                )
                                WorkspaceSubTab.CHAT.id -> DeviceChatAndMediaHubView(
                                    peerId = peerId,
                                    peerDisplayName = displayName,
                                    chatHubState = chatHubState,
                                    onSelectFilter = onSelectChatFilter,
                                    onReadClipboard = onReadClipboardForChat,
                                    onCopyText = onCopyChatText,
                                    onSendText = onSendChatText,
                                    onAttachUris = onSendChatMediaUris,
                                    onStartVoiceRecording = onStartChatVoiceRecording,
                                    onStopVoiceRecording = onStopChatVoiceRecording,
                                    onTogglePlayVoiceOrAudio = onPlayOrPauseChatAudio,
                                    onSaveToDownloads = onSaveChatItemToDownloads,
                                    onRequestForwardItem = onOpenChatForwardSheet,
                                    onDeleteItem = onDeleteChatItem,
                                    onDismissStatusBanner = onDismissChatStatusBanner,
                                    chatAutoSwitchWifiForFiles = chatAutoSwitchWifiForFiles,
                                    onToggleChatAutoSwitchWifi = onToggleChatAutoSwitchWifi
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showTrackpadDialog && peer != null) {
        DedicatedTrackpadDialog(
            displayName = displayName,
            engineMode = peer.capabilities.resolvedEngineMode,
            isHostAccessibilityReady = peer.capabilities.hasAccessibilityControl,
            appThemeMode = appThemeMode,
            appFontPreset = appFontPreset,
            dynamicColor = dynamicColor,
            materialPalette = materialPalette,
            onSendRemoteInputJson = onSendRemoteInputJson,
            onRequestHostAccessibility = { onRequestHostAccessibility(peer.deviceId) },
            onDismiss = { showTrackpadDialog = false }
        )
    }
}
