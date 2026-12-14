package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.*
import com.omni.bridge.data.DeviceChatFilter
import com.omni.bridge.data.DeviceChatHubUiState
import com.omni.bridge.data.DeviceChatItem
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.files.MediaBucketFilter
import com.omni.bridge.transport.NetworkTelemetryDashboardState
import com.omni.bridge.ui.comms.CommsWorkspaceMode
import com.omni.bridge.ui.comms.DeviceChatAndMediaHubView
import com.omni.bridge.ui.components.TelemetryChartDashboardCard
import com.omni.bridge.ui.onboarding.PreConnectScope
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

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
    walkieTalkieState: com.omni.bridge.audio.WalkieTalkieUiState = com.omni.bridge.audio.WalkieTalkieUiState(),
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
    appThemeMode: com.omni.bridge.ui.theme.AppThemeMode = com.omni.bridge.ui.theme.AppThemeMode.NIGHT,
    appFontPreset: com.omni.bridge.ui.theme.AppFontPreset = com.omni.bridge.ui.theme.AppFontPreset.PREMIUM,
    dynamicColor: Boolean = true,
    materialPalette: com.omni.bridge.ui.theme.MaterialThemePalette = com.omni.bridge.ui.theme.MaterialThemePalette.COBALT_BRIDGE
) {
    // 0 = Alerts, 1 = Calls, 2 = Messages, 3 = Files, 4 = Chat
    var selectedSubTab by remember { mutableIntStateOf(0) }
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

    val isPeerConnected = peer != null && peer.connectionLifecycleState == ConnectionLifecycleState.CONNECTED
    val hasSimCard = peer?.hasSimCard ?: savedPeer?.hasSimCard ?: false
    val peerRole = peer?.topologyMode ?: savedPeer?.topologyMode ?: if (hasSimCard) TopologyMode.HOST else TopologyMode.RECEIVER
    val peerRoleLabel = if (peerRole == TopologyMode.RECEIVER) "Receiver" else "Host"
    val peerSdkVersion: Int? = peer?.takeIf { it.hasLiveTelemetry }?.capabilities?.androidSdkVersion?.takeIf { it > 0 }
    val simSlotLabels = peer?.capabilities?.simSlotLabels?.ifEmpty { savedPeer?.simSlotLabels.orEmpty() }.orEmpty()
    val displayName = peer?.customAliasName?.takeIf { it.isNotBlank() }
        ?: savedPeer?.customName?.takeIf { it.isNotBlank() }
        ?: peer?.deviceName
        ?: "Companion Device"

    // Hide Calls & Messages tabs completely when the other peer has no SIM card (Wi-Fi-only tablet).
    // When disconnected, lock workspace to read-only Call Info (if peer has SIM).
    LaunchedEffect(hasSimCard, isPeerConnected) {
        if (!hasSimCard && (selectedSubTab == 1 || selectedSubTab == 2)) {
            selectedSubTab = 0
        } else if (!isPeerConnected && hasSimCard && selectedSubTab != 1) {
            selectedSubTab = 1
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
                    if (showDeviceSettings) {
                        showDeviceSettings = false
                    } else {
                        onBack()
                    }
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
                val visibleTabs = remember(hasSimCard) {
                    if (hasSimCard) {
                        listOf(
                            WorkspaceSubTab.ALERTS,
                            WorkspaceSubTab.CALLS,
                            WorkspaceSubTab.MESSAGES,
                            WorkspaceSubTab.FILES,
                            WorkspaceSubTab.CHAT
                        )
                    } else {
                        listOf(
                            WorkspaceSubTab.ALERTS,
                            WorkspaceSubTab.FILES,
                            WorkspaceSubTab.CHAT
                        )
                    }
                }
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
                                    text = if (hasSimCard) {
                                        "$peerRoleLabel · Call info read-only"
                                    } else {
                                        "$peerRoleLabel · Disconnected"
                                    },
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
                        if (!isPeerConnected && selectedSubTab != 1) {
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
                                            "Reconnect to use Alerts, Messages, Files, and Chat. Cached call info remains viewable in Calls."
                                        } else {
                                            "Reconnect to use Alerts, Files, and Chat."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            when (selectedSubTab) {
                                0 -> GatheredDeviceNotificationsView(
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
                                1 -> CommsHubScreen(
                                    callState = callState,
                                    personalData = personalData,
                                    peerName = displayName,
                                    isExpanded = isExpanded,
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
                                        if (hasSimCard && isPeerConnected) selectedSubTab = 2
                                    }
                                )
                                2 -> CommsHubScreen(
                                    callState = callState,
                                    personalData = personalData,
                                    peerName = displayName,
                                    isExpanded = isExpanded,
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
                                3 -> FileExplorerScreen(
                                    fileState = if (isPeerConnected) fileState else fileState.copy(selectedPeerHost = null),
                                    peers = if (peer != null) listOf(peer) else emptyList(),
                                    isExpanded = isExpanded,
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
                                4 -> DeviceChatAndMediaHubView(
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

@Composable
private fun PersistentDeviceTopHeader(
    displayName: String,
    peerRoleLabel: String = "Host",
    peer: PeerDeviceState?,
    showBackButton: Boolean,
    showDeviceSettings: Boolean,
    onBackClick: () -> Unit,
    onToggleSettingsClick: () -> Unit,
    onOpenTrackpadClick: () -> Unit = {},
    peerId: String = "",
    walkieTalkieState: com.omni.bridge.audio.WalkieTalkieUiState = com.omni.bridge.audio.WalkieTalkieUiState(),
    onToggleWalkieTalkie: () -> Unit = {}
) {
    val isPeerConnected = peer != null && peer.connectionLifecycleState == ConnectionLifecycleState.CONNECTED
    val isWalkieActiveHere = walkieTalkieState.isActive &&
        (walkieTalkieState.activePeerId.isNullOrBlank() || walkieTalkieState.activePeerId == peerId)
    val isPeerTalkingHere = walkieTalkieState.isPeerTransmitting &&
        (walkieTalkieState.activePeerId.isNullOrBlank() || walkieTalkieState.activePeerId == peerId)
    val semanticColors = LocalBridgeSemanticColors.current

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("workspace_persistent_header")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
        ) {
            // 1-Line Compact Top Header: [←] Name [Host/Receiver] [📶][🔋] [Trackpad] [⚙]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    if (showBackButton) {
                        IconButton(
                            onClick = onBackClick,
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("workspace_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to Devices"
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(
                                if (isPeerConnected) semanticColors.statusOnline
                                else MaterialTheme.colorScheme.outline
                            )
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (showDeviceSettings) "$displayName · Settings" else displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (!showDeviceSettings) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (isPeerConnected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            modifier = Modifier.testTag("workspace_header_role_badge")
                        ) {
                            Text(
                                text = peerRoleLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isPeerConnected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (peer != null && peer.hasLiveTelemetry && !showDeviceSettings) {
                        val signalIcon = when (peer.activeTransport) {
                            TransportType.BLUETOOTH_RFCOMM -> painterResource(R.drawable.ic_bluetooth)
                            TransportType.HOTSPOT_AP -> painterResource(R.drawable.ic_wifi_tethering)
                            else -> painterResource(R.drawable.ic_wifi)
                        }
                        Icon(
                            painter = signalIcon,
                            contentDescription = "Signal",
                            tint = semanticColors.statusOnline,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            painter = painterResource(R.drawable.ic_battery_std),
                            contentDescription = "Battery",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "${peer.batteryPct}%",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }

                    AnimatedVisibility(
                        visible = peer != null && !showDeviceSettings,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally()
                    ) {
                        FilledTonalIconButton(
                            onClick = onOpenTrackpadClick,
                            modifier = Modifier
                                .sizeIn(minWidth = 40.dp, minHeight = 40.dp)
                                .testTag("workspace_trackpad_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_touch_app),
                                contentDescription = "Trackpad",
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    IconButton(
                        onClick = onToggleSettingsClick,
                        modifier = Modifier
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .testTag("workspace_device_settings_button")
                    ) {
                        Icon(
                            imageVector = if (showDeviceSettings) Icons.Default.Close else Icons.Default.Settings,
                            contentDescription = "Device Settings",
                            tint = if (showDeviceSettings) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            AnimatedVisibility(visible = isWalkieActiveHere || isPeerTalkingHere || !walkieTalkieState.lastError.isNullOrBlank()) {
                val mins = walkieTalkieState.elapsedSeconds / 60L
                val secs = walkieTalkieState.elapsedSeconds % 60L
                val timerStr = String.format(Locale.US, "%02d:%02d", mins, secs)
                val bannerText = when {
                    !walkieTalkieState.lastError.isNullOrBlank() && !isWalkieActiveHere -> walkieTalkieState.lastError
                    isWalkieActiveHere && isPeerTalkingHere -> "Duplex Voice · ${walkieTalkieState.transportLabel} · $timerStr"
                    isWalkieActiveHere -> "Walkie-Talkie Live · ${walkieTalkieState.transportLabel} · $timerStr"
                    else -> "Peer Talking · ${walkieTalkieState.transportLabel} · $timerStr"
                }
                Surface(
                    color = if (isWalkieActiveHere) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.tertiaryContainer
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .testTag("walkie_talkie_status_banner"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_record_voice_over),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = bannerText,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        val isShowingErrorOnly = !walkieTalkieState.lastError.isNullOrBlank() &&
                            !isWalkieActiveHere &&
                            !isPeerTalkingHere
                        FilledTonalButton(
                            onClick = onToggleWalkieTalkie,
                            enabled = isPeerConnected || isWalkieActiveHere || isShowingErrorOnly,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .testTag("walkie_talkie_banner_action_button")
                        ) {
                            Text(
                                text = when {
                                    isWalkieActiveHere -> "End"
                                    isShowingErrorOnly -> "Dismiss"
                                    else -> "Talk Back"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Scrollable Connection Overview & Device Details Card shown at the top of the Device Page scroll view.
 * Combines live device telemetry pills, merged Connection Health & Link Speed, and quick action pills
 * so the pinned top bar stays strictly 1 compact line.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceConnectionOverviewCard(
    peerId: String,
    peer: PeerDeviceState?,
    savedPeer: SavedPeerRecord?,
    isPeerConnected: Boolean,
    hasSimCard: Boolean,
    isHotspotActive: Boolean,
    walkieTalkieState: com.omni.bridge.audio.WalkieTalkieUiState,
    onToggleWalkieTalkie: () -> Unit,
    onQuickToggleHotspot: () -> Unit,
    isPeerSecurityVerified: Boolean,
    onOpenSecurityVerification: () -> Unit,
    onOpenAppFilter: () -> Unit,
    telemetry: NetworkTelemetryDashboardState,
    showInlineLatencyChart: Boolean,
    onToggleLatencyChart: () -> Unit,
    onPulseConnectionNow: () -> Unit = {}
) {
    val activeTransport = peer?.activeTransport ?: TransportType.NONE
    val peerRole = peer?.topologyMode ?: savedPeer?.topologyMode ?: if (hasSimCard) TopologyMode.HOST else TopologyMode.RECEIVER
    val peerRoleLabel = if (peerRole == TopologyMode.RECEIVER) "Receiver" else "Host"
    val isWalkieActiveHere = walkieTalkieState.isActive &&
        (walkieTalkieState.activePeerId.isNullOrBlank() || walkieTalkieState.activePeerId == peerId)

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("device_connection_overview_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Row 1: Telemetry & Link Status Pills
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TelemetryBadge(peerRoleLabel)

                if (peer == null) {
                    TelemetryBadge("Saved Offline")
                } else {
                    val linkLabel = when (activeTransport) {
                        TransportType.WIFI_DIRECT -> if (peer.hasLiveTelemetry && peer.wifiSignalPercent > 0) "Wi-Fi Direct ${peer.wifiSignalPercent}%" else "Wi-Fi Direct"
                        TransportType.HOTSPOT_AP -> if (peer.hasLiveTelemetry && peer.wifiSignalPercent > 0) "Hotspot AP ${peer.wifiSignalPercent}%" else "Hotspot AP"
                        TransportType.LAN_MDNS -> if (peer.hasLiveTelemetry && peer.wifiSignalPercent > 0) "Wi-Fi ${peer.wifiSignalPercent}%" else "Wi-Fi"
                        TransportType.BLUETOOTH_RFCOMM -> if (peer.hasLiveTelemetry && peer.btSignalPercent > 0) "BT ${peer.btSignalPercent}%" else "Bluetooth"
                        else -> "Connected"
                    }
                    TelemetryBadge(linkLabel)

                    if (peer.hasLiveTelemetry) {
                        if (peer.isWifiConnected) {
                            val wifiText = if (peer.wifiSignalPercent > 0) "Wi-Fi ${peer.wifiSignalPercent}%" else "Wi-Fi"
                            TelemetryBadge(wifiText)
                        }
                        if (peer.isMobileDataActive || (hasSimCard && peer.cellularSignalBars > 0)) {
                            val cellType = peer.cellularNetworkType.ifBlank { "Cellular" }
                            val cellText = if (peer.cellularSignalBars > 0) "$cellType ${peer.cellularSignalBars}/4" else cellType
                            TelemetryBadge(cellText)
                        }
                        if (peer.isBluetoothActive) {
                            TelemetryBadge("BT")
                        }
                        if (peer.batteryPct > 0) {
                            TelemetryBadge(
                                if (peer.isCharging) "${peer.batteryPct}% Charging" else "${peer.batteryPct}%"
                            )
                        }
                        if (peer.tempCelsius > 0f) {
                            val thermalPrefix = when (peer.thermalStatus) {
                                com.omni.bridge.ThermalStatusLevel.CRITICAL -> "Overheating "
                                com.omni.bridge.ThermalStatusLevel.HOT -> "Hot "
                                com.omni.bridge.ThermalStatusLevel.WARM -> "Warm "
                                com.omni.bridge.ThermalStatusLevel.NORMAL -> ""
                            }
                            TelemetryBadge(String.format(Locale.US, "%s%.0f°C", thermalPrefix, peer.tempCelsius))
                        }
                    }
                    EncryptedEngineBadge(capabilities = peer.capabilities)
                }
            }

            // Row 2: Merged Connection Health & Link Speed Strip
            if (peer != null) {
                DeviceLatencyTelemetryStrip(
                    telemetry = telemetry,
                    expanded = showInlineLatencyChart,
                    onToggleExpand = onToggleLatencyChart,
                    onPulseNow = onPulseConnectionNow,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // Row 3: Quick Action Pills (peer-only pills hide cleanly when offline and smoothly reveal online)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AnimatedVisibility(
                    visible = isPeerConnected || isWalkieActiveHere,
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    OverviewActionPill(
                        icon = if (isWalkieActiveHere) painterResource(R.drawable.ic_mic) else painterResource(R.drawable.ic_record_voice_over),
                        label = if (isWalkieActiveHere) "Walkie Live" else "Walkie-Talkie",
                        active = isWalkieActiveHere,
                        enabled = true,
                        onClick = onToggleWalkieTalkie,
                        testTag = "walkie_talkie_toggle_button"
                    )
                }
                AnimatedVisibility(
                    visible = isPeerConnected || isHotspotActive,
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    OverviewActionPill(
                        icon = painterResource(R.drawable.ic_wifi_tethering),
                        label = if (isHotspotActive) "Hotspot On" else "Hotspot",
                        active = isHotspotActive,
                        enabled = true,
                        onClick = onQuickToggleHotspot,
                        testTag = "workspace_top_bar_hotspot_button"
                    )
                }
                OverviewActionPill(
                    icon = painterResource(R.drawable.ic_verified_user),
                    label = if (isPeerSecurityVerified) "Verified" else "Safety Number",
                    active = isPeerSecurityVerified,
                    enabled = true,
                    onClick = onOpenSecurityVerification,
                    testTag = "workspace_verify_security_button"
                )
                OverviewActionPill(
                    icon = painterResource(R.drawable.ic_filter_list),
                    label = "App Filter",
                    active = false,
                    enabled = true,
                    onClick = onOpenAppFilter,
                    testTag = "overview_app_filter_button"
                )
            }
        }
    }
}

@Composable
private fun OverviewActionPill(
    icon: androidx.compose.ui.graphics.painter.Painter,
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = when {
            active -> MaterialTheme.colorScheme.primaryContainer
            enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                painter = icon,
                contentDescription = label,
                tint = when {
                    active -> MaterialTheme.colorScheme.onPrimaryContainer
                    enabled -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                },
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    active -> MaterialTheme.colorScheme.onPrimaryContainer
                    enabled -> MaterialTheme.colorScheme.onSurface
                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                },
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun TelemetryBadge(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(999.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun DeviceLatencyTelemetryStrip(
    telemetry: NetworkTelemetryDashboardState,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onPulseNow: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val semanticColors = LocalBridgeSemanticColors.current
    val qualityColor = when {
        telemetry.currentLatencyMs <= 0 -> MaterialTheme.colorScheme.outline
        telemetry.currentLatencyMs < 30 -> semanticColors.statusOnline
        telemetry.currentLatencyMs < 85 -> semanticColors.statusWarning
        else -> MaterialTheme.colorScheme.error
    }
    val speedLabel = if (telemetry.currentThroughputMbps >= 1f) {
        String.format(Locale.US, "%.2f Mbps", telemetry.currentThroughputMbps)
    } else {
        "${(telemetry.currentThroughputMbps * 1000f).roundToInt()} kbps"
    }

    Column(
        modifier = modifier.testTag("device_latency_telemetry_strip"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onToggleExpand)
                .testTag("device_latency_strip_toggle")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(qualityColor)
                    )
                    Text(
                        text = "${telemetry.currentLatencyMs} ms",
                        style = MaterialTheme.typography.labelLarge,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = "· ±${telemetry.currentJitterMs} ms · $speedLabel",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onPulseNow)
                            .testTag("device_overview_pulse_now_button")
                    ) {
                        Text(
                            text = "Pulse",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                    Icon(
                        painter = if (expanded) painterResource(R.drawable.ic_expand_less) else painterResource(R.drawable.ic_expand_more),
                        contentDescription = if (expanded) "Hide Chart" else "Show Chart",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        AnimatedVisibility(visible = expanded) {
            TelemetryChartDashboardCard(
                telemetry = telemetry,
                compactMode = true,
                title = "Link Latency & Speed",
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun GatheredDeviceNotificationsView(
    notifications: List<ControlPacket.MirroredNotificationPacket>,
    isPeerConnected: Boolean = true,
    hostFilterMode: NotificationFilterMode,
    onDismiss: (String) -> Unit,
    onReply: (String, String) -> Unit,
    onClearAll: () -> Unit,
    onOpenSettingsForNotifApps: () -> Unit,
    onSyncNotificationsNow: () -> Unit = {},
    topOverviewHeader: (@Composable () -> Unit)? = null
) {
    var replyingKey by remember { mutableStateOf<String?>(null) }
    var replyDraft by remember { mutableStateOf("") }
    var selectedAppFilter by remember { mutableStateOf<String?>(null) }
    var notifSearchQuery by remember { mutableStateOf("") }
    val timeFormatter = remember { SimpleDateFormat("hh:mm a", Locale.getDefault()) }

    val appGroups = remember(notifications) {
        notifications.groupBy { it.appName.ifBlank { it.packageName } }
            .entries
            .sortedByDescending { it.value.size }
    }

    val filteredNotifications = remember(notifications, selectedAppFilter, notifSearchQuery) {
        val q = notifSearchQuery.trim()
        notifications.filter { notif ->
            val appMatch = selectedAppFilter == null || notif.appName.ifBlank { notif.packageName } == selectedAppFilter
            val queryMatch = q.isEmpty() ||
                notif.title.contains(q, ignoreCase = true) ||
                notif.text.contains(q, ignoreCase = true) ||
                notif.appName.contains(q, ignoreCase = true)
            appMatch && queryMatch
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("workspace_notifications_view")
    ) {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (topOverviewHeader != null) {
                item(key = "device_top_overview_header") {
                    topOverviewHeader()
                }
            }

            if (notifications.isNotEmpty()) {
                item(key = "notif_search_and_filter_bar") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("notifications_summary_bar"),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        com.omni.bridge.ui.components.CompactSearchBar(
                            query = notifSearchQuery,
                            onQueryChange = { notifSearchQuery = it },
                            placeholder = "Search alerts...",
                            testTag = "notifications_search_input"
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterChip(
                                selected = selectedAppFilter == null,
                                onClick = { selectedAppFilter = null },
                                label = {
                                    Text(
                                        text = "All (${notifications.size})",
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                },
                                modifier = Modifier.testTag("notif_filter_all")
                            )
                            appGroups.forEach { (appLabel, items) ->
                                FilterChip(
                                    selected = selectedAppFilter == appLabel,
                                    onClick = {
                                        selectedAppFilter = if (selectedAppFilter == appLabel) null else appLabel
                                    },
                                    label = {
                                        Text(
                                            text = "$appLabel (${items.size})",
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                )
                            }
                            AnimatedVisibility(
                                visible = isPeerConnected,
                                enter = fadeIn() + expandHorizontally(),
                                exit = fadeOut() + shrinkHorizontally()
                            ) {
                                AssistChip(
                                    onClick = onSyncNotificationsNow,
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_sync),
                                            contentDescription = null,
                                            modifier = Modifier.size(15.dp)
                                        )
                                    },
                                    label = { Text("Sync", maxLines = 1, softWrap = false) },
                                    modifier = Modifier.testTag("sync_notifications_now_button")
                                )
                            }
                            AssistChip(
                                onClick = onOpenSettingsForNotifApps,
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_filter_list),
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                },
                                label = { Text("Filter", maxLines = 1, softWrap = false) },
                                modifier = Modifier.testTag("summary_bar_app_filter_button")
                            )
                            AssistChip(
                                onClick = onClearAll,
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_clear_all),
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                },
                                label = { Text("Clear", maxLines = 1, softWrap = false) },
                                modifier = Modifier.testTag("clear_all_notifications_button")
                            )
                        }
                    }
                }
            }

            if (filteredNotifications.isEmpty()) {
                item(key = "notif_empty_state") {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_notifications_none),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = if (notifications.isEmpty()) "No alerts" else "No matching alerts",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                AnimatedVisibility(
                                    visible = isPeerConnected,
                                    enter = fadeIn() + expandHorizontally(),
                                    exit = fadeOut() + shrinkHorizontally()
                                ) {
                                    FilledTonalButton(
                                        onClick = onSyncNotificationsNow,
                                        shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        modifier = Modifier
                                            .height(34.dp)
                                            .testTag("sync_notifications_now_button")
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_sync),
                                            contentDescription = null,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Sync", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                                    }
                                }
                                OutlinedButton(
                                    onClick = onOpenSettingsForNotifApps,
                                    shape = RoundedCornerShape(999.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    modifier = Modifier
                                        .height(34.dp)
                                        .testTag("configure_host_notif_apps_button")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_filter_list),
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Filter", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            } else {
                items(filteredNotifications, key = { it.notifKey }) { notif ->
                    val formattedTime = remember(notif.timestamp) {
                        timeFormatter.format(Date(notif.timestamp))
                    }
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("mirrored_notif_${notif.notifKey}"),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Text(
                                            text = notif.appName.ifBlank { notif.packageName.substringAfterLast('.') },
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                    Text(
                                        text = notif.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Text(
                                        text = formattedTime,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (notif.canReply) {
                                        FilledTonalButton(
                                            onClick = {
                                                replyingKey = if (replyingKey == notif.notifKey) null else notif.notifKey
                                                replyDraft = ""
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                            modifier = Modifier
                                                .height(28.dp)
                                                .testTag("notif_reply_toggle_${notif.notifKey}")
                                        ) {
                                            Text("Reply", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                                        }
                                    }
                                    IconButton(
                                        onClick = { onDismiss(notif.notifKey) },
                                        modifier = Modifier
                                            .size(28.dp)
                                            .testTag("notif_dismiss_${notif.notifKey}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Dismiss",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }

                            if (notif.text.isNotBlank()) {
                                Text(
                                    text = notif.text,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (notif.actionLabels.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    notif.actionLabels.forEach { actionLabel ->
                                        AssistChip(
                                            onClick = {
                                                onReply(notif.notifKey, "__ACTION__:$actionLabel")
                                            },
                                            label = {
                                                Text(
                                                    text = actionLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            },
                                            modifier = Modifier.testTag("notif_action_${notif.notifKey}_$actionLabel")
                                        )
                                    }
                                }
                            }

                            AnimatedVisibility(visible = replyingKey == notif.notifKey) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    OutlinedTextField(
                                        value = replyDraft,
                                        onValueChange = { replyDraft = it },
                                        placeholder = { Text("Reply...") },
                                        singleLine = true,
                                        shape = RoundedCornerShape(18.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("notif_reply_input_${notif.notifKey}")
                                    )
                                    FilledIconButton(
                                        onClick = {
                                            if (replyDraft.isNotBlank()) {
                                                onReply(notif.notifKey, replyDraft.trim())
                                                replyDraft = ""
                                                replyingKey = null
                                            }
                                        },
                                        modifier = Modifier.testTag("notif_reply_send_${notif.notifKey}")
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send Reply")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Rearranged into 4 logical workflow cards:
 * 1. Connection Speed & Link Mode (Bluetooth / Wi-Fi Direct / Hotspot AP + Keep BT Standby Awake)
 * 2. Remote Hotspot & Internet Sharing (1-Tap Toggle + Band Popup gated by 5GHz support + Auto-Password)
 * 3. Per-Device OS Compatibility & Studio Permission (Android 8 vs 10+ feature gating + Host Studio permission)
 * 4. Device Identity & Saved Memory (Default / Rename / Disconnect Keep Saved / Remove)
 */
@Composable
private fun PerDeviceSettingsPage(
    displayName: String,
    peer: PeerDeviceState?,
    savedPeer: SavedPeerRecord?,
    isHubRole: Boolean,
    topologyMode: TopologyMode,
    peerSdkVersion: Int?,
    health: TransportHealthState,
    hotspotState: HotspotWakeState,
    allowHotspotPasswordSharing: Boolean,
    allowReceiverStudioBroadcast: Boolean,
    showDeviceLatencyTelemetry: Boolean = false,
    peerTelemetry: NetworkTelemetryDashboardState = NetworkTelemetryDashboardState(),
    onConnectBluetooth: () -> Unit,
    onEscalateWifiDirect: () -> Unit,
    onEscalateHotspot: (HotspotBand) -> Unit,
    onAskHostHotspotPassword: () -> Unit,
    onToggleBtOnHotspot: (Boolean) -> Unit,
    onToggleRemoteBackpackMode: (Boolean) -> Unit,
    onSetAllowHotspotPasswordSharing: (Boolean) -> Unit,
    onSetAllowReceiverStudioBroadcast: (Boolean) -> Unit,
    onRenamePeer: (String) -> Unit,
    onDisconnectKeepSaved: () -> Unit,
    onRemovePeerPermanently: () -> Unit,
    onSetTopologyMode: (TopologyMode) -> Unit = {},
    onSendRemoteInputJson: (String) -> Unit = {}
) {
    var btEnabledWhileWifi by remember(health.isBluetoothPausedOnHotspot) {
        mutableStateOf(!health.isBluetoothPausedOnHotspot)
    }
    var remoteBackpackLocked by remember(peer?.isBackpackMode) { mutableStateOf(peer?.isBackpackMode == true) }
    var renameText by remember(displayName) { mutableStateOf(displayName) }
    var showRenameInput by remember { mutableStateOf(false) }

    val activeTransport = peer?.activeTransport ?: TransportType.NONE
    val supports5Ghz = peer?.capabilities?.supports5Ghz ?: true
    val isAndroid8Or9 = peerSdkVersion != null && peerSdkVersion in 24..28
    val peerRole = peer?.topologyMode ?: savedPeer?.topologyMode ?: if (peer?.hasSimCard != false) TopologyMode.HOST else TopologyMode.RECEIVER
    val peerRoleText = if (peerRole == TopologyMode.RECEIVER) "Receiver" else "Host"
    val localEffectiveRole = if (topologyMode == TopologyMode.SIMULTANEOUS) {
        if (isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
    } else {
        topologyMode
    }

    val missingSavedPassword = savedPeer?.savedHotspotPassword.isNullOrBlank() ||
        hotspotState.needsHotspotPasswordFromHost

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(16.dp)
            .testTag("per_device_settings_screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Per-Device Link Latency & Throughput Dashboard (only when enabled in Settings)
        if (showDeviceLatencyTelemetry && peer != null) {
            TelemetryChartDashboardCard(
                telemetry = peerTelemetry,
                compactMode = true,
                title = "Link Latency & Speed",
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Connection & Link Mode (Pixel-style rounded surface container)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Connection & Link Mode",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (peer == null) {
                        "Status: Offline · Role: $peerRoleText"
                    } else {
                        "Active Link: ${activeTransport.name} · Role: $peerRoleText"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = localEffectiveRole == TopologyMode.HOST,
                        onClick = { onSetTopologyMode(TopologyMode.HOST) },
                        label = { Text("Host", maxLines = 1, softWrap = false) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("workspace_role_host_chip")
                    )
                    FilterChip(
                        selected = localEffectiveRole == TopologyMode.RECEIVER,
                        onClick = { onSetTopologyMode(TopologyMode.RECEIVER) },
                        label = { Text("Receiver", maxLines = 1, softWrap = false) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("workspace_role_receiver_chip")
                    )
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = activeTransport == TransportType.BLUETOOTH_RFCOMM,
                        onClick = onConnectBluetooth,
                        label = { Text("Bluetooth", maxLines = 1, softWrap = false) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("tier_bt_button")
                    )
                    if (peer != null) {
                        FilterChip(
                            selected = activeTransport == TransportType.WIFI_DIRECT || activeTransport == TransportType.LAN_MDNS,
                            onClick = onEscalateWifiDirect,
                            label = { Text("Wi-Fi", maxLines = 1, softWrap = false) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("tier_wifidirect_button")
                        )
                        FilterChip(
                            selected = activeTransport == TransportType.HOTSPOT_AP,
                            onClick = {
                                onEscalateHotspot(if (supports5Ghz) HotspotBand.BAND_5GHZ else HotspotBand.BAND_2_4GHZ)
                            },
                            label = { Text("Hotspot AP", maxLines = 1, softWrap = false) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("tier_hotspot_button")
                        )
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Keep Bluetooth Standby on Wi-Fi",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = btEnabledWhileWifi,
                        onCheckedChange = { enabled ->
                            btEnabledWhileWifi = enabled
                            onToggleBtOnHotspot(enabled)
                        },
                        modifier = Modifier.testTag("toggle_bt_on_hotspot")
                    )
                }
            }
        }

        // Remote Hotspot & Internet Sharing (Pixel-style rounded surface container)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            var bandMenuExpanded by remember { mutableStateOf(false) }
            var chosenBand by remember(hotspotState.activeBand, supports5Ghz) {
                mutableStateOf(if (!supports5Ghz) HotspotBand.BAND_2_4GHZ else hotspotState.activeBand)
            }
            val availableBands = remember(supports5Ghz) {
                if (supports5Ghz) HotspotBand.entries else listOf(HotspotBand.BAND_2_4GHZ)
            }

            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Remote Hotspot & Internet",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                if (supports5Ghz) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Hotspot Band",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Box {
                            FilledTonalButton(
                                onClick = { bandMenuExpanded = true },
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier.testTag("hotspot_band_popup_button")
                            ) {
                                Text(chosenBand.label, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                            }
                            DropdownMenu(
                                expanded = bandMenuExpanded,
                                onDismissRequest = { bandMenuExpanded = false }
                            ) {
                                availableBands.forEach { band ->
                                    DropdownMenuItem(
                                        text = { Text(band.label) },
                                        onClick = {
                                            chosenBand = band
                                            bandMenuExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                AnimatedVisibility(
                    visible = peer != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { onEscalateHotspot(chosenBand) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("turn_on_host_hotspot_button"),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Icon(painterResource(R.drawable.ic_wifi_tethering), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Turn On Hotspot", maxLines = 1, softWrap = false)
                        }

                        if (missingSavedPassword) {
                            FilledTonalButton(
                                onClick = onAskHostHotspotPassword,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("ask_hotspot_password_button"),
                                shape = RoundedCornerShape(999.dp)
                            ) {
                                Icon(painterResource(R.drawable.ic_key), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Request Password", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }

                if (isHubRole) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Share Hotspot Password",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = allowHotspotPasswordSharing,
                            onCheckedChange = onSetAllowHotspotPasswordSharing,
                            modifier = Modifier.testTag("workspace_allow_hotspot_pwd_switch")
                        )
                    }
                }
            }
        }

        // Feature Controls (Pixel-style rounded surface container)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Feature Controls",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (peer != null && peerSdkVersion != null) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (isAndroid8Or9) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = if (isAndroid8Or9) "Android 8/9" else "Android 10+",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isAndroid8Or9) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                if (topologyMode == TopologyMode.HOST || isHubRole) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Allow Receiver Broadcasts",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = allowReceiverStudioBroadcast,
                            onCheckedChange = onSetAllowReceiverStudioBroadcast,
                            modifier = Modifier.testTag("toggle_allow_receiver_studio_broadcast")
                        )
                    }
                }

                AnimatedVisibility(
                    visible = peer != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Backpack Silent Lock",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = remoteBackpackLocked,
                            onCheckedChange = { enabled ->
                                remoteBackpackLocked = enabled
                                onToggleRemoteBackpackMode(enabled)
                            },
                            modifier = Modifier.testTag("toggle_remote_backpack_mode")
                        )
                    }
                }
            }
        }

        // Device Identity & Actions (Pixel-style rounded surface container)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Device Identity",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { showRenameInput = !showRenameInput },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("device_action_rename")
                    ) {
                        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Rename", maxLines = 1, softWrap = false)
                    }
                }

                AnimatedVisibility(visible = showRenameInput) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = renameText,
                            onValueChange = { renameText = it },
                            label = { Text("Device Alias") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("device_rename_input")
                        )
                        Button(
                            onClick = {
                                if (renameText.isNotBlank()) {
                                    onRenamePeer(renameText.trim())
                                    showRenameInput = false
                                }
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag("device_rename_save_button")
                        ) {
                            Text("Save", maxLines = 1, softWrap = false)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (peer != null) {
                        OutlinedButton(
                            onClick = onDisconnectKeepSaved,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("device_action_disconnect_keep_saved")
                        ) {
                            Icon(painterResource(R.drawable.ic_link_off), contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Disconnect", maxLines = 1, softWrap = false)
                        }
                    }

                    Button(
                        onClick = onRemovePeerPermanently,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("device_action_remove_permanently")
                    ) {
                        Icon(painterResource(R.drawable.ic_delete_forever), contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Remove", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

/**
 * Dedicated full-screen edge-to-edge Dialog hosting [MultiTouchTrackpadSurface]
 * with a compact top bar for inline Dark/Light theme switching, Back/Home/Recents/Keyboard, and Exit.
 */
@Composable
private fun DedicatedTrackpadDialog(
    displayName: String,
    engineMode: RemoteEngineMode,
    isHostAccessibilityReady: Boolean = true,
    appThemeMode: com.omni.bridge.ui.theme.AppThemeMode = com.omni.bridge.ui.theme.AppThemeMode.NIGHT,
    appFontPreset: com.omni.bridge.ui.theme.AppFontPreset = com.omni.bridge.ui.theme.AppFontPreset.PREMIUM,
    dynamicColor: Boolean = true,
    materialPalette: com.omni.bridge.ui.theme.MaterialThemePalette = com.omni.bridge.ui.theme.MaterialThemePalette.COBALT_BRIDGE,
    onSendRemoteInputJson: (String) -> Unit,
    onRequestHostAccessibility: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val initialDark = com.omni.bridge.ui.theme.resolveUseDarkTheme(appThemeMode)
    var isPadDark by remember(initialDark) { mutableStateOf(initialDark) }
    var showKeyboardRow by remember { mutableStateOf(false) }
    var keyboardDraft by remember { mutableStateOf("") }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        com.omni.bridge.ui.theme.BridgeTheme(
            themeMode = if (isPadDark) com.omni.bridge.ui.theme.AppThemeMode.NIGHT else com.omni.bridge.ui.theme.AppThemeMode.DAY,
            fontPreset = appFontPreset,
            dynamicColor = dynamicColor,
            materialPalette = materialPalette
        ) {
            val semantic = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("dedicated_trackpad_dialog"),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .systemBarsPadding()
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        tonalElevation = 2.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isHostAccessibilityReady) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                semantic.statusWarning
                                            }
                                        )
                                        .testTag("dedicated_trackpad_accessibility_dot")
                                )
                                Text(
                                    text = displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { onSendRemoteInputJson("""{"type":"key","key":"back"}""") },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_back")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Back",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { onSendRemoteInputJson("""{"type":"key","key":"home"}""") },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_home")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Home,
                                        contentDescription = "Home",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { onSendRemoteInputJson("""{"type":"key","key":"recents"}""") },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_recents")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_view_carousel),
                                        contentDescription = "Recents",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { showKeyboardRow = !showKeyboardRow },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_keyboard")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_keyboard),
                                        contentDescription = "Remote Keyboard",
                                        tint = if (showKeyboardRow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { isPadDark = !isPadDark },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_theme_toggle")
                                ) {
                                    Icon(
                                        painter = painterResource(
                                            if (isPadDark) R.drawable.ic_light_mode else R.drawable.ic_dark_mode
                                        ),
                                        contentDescription = if (isPadDark) "Switch Trackpad to Light Mode" else "Switch Trackpad to Dark Mode",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = onDismiss,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_close_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Exit Trackpad",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    AnimatedVisibility(visible = showKeyboardRow) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = keyboardDraft,
                                    onValueChange = { keyboardDraft = it },
                                    placeholder = { Text("Type text to send...", maxLines = 1) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("dedicated_trackpad_keyboard_input")
                                )
                                Button(
                                    onClick = {
                                        val clean = keyboardDraft
                                        if (clean.isNotEmpty()) {
                                            val escaped = org.json.JSONObject.quote(clean)
                                            onSendRemoteInputJson("""{"type":"text","value":$escaped}""")
                                            keyboardDraft = ""
                                        }
                                    },
                                    enabled = keyboardDraft.isNotEmpty(),
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("dedicated_trackpad_keyboard_send")
                                ) {
                                    Text("Send", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }

                    if (!isHostAccessibilityReady) {
                        Surface(
                            onClick = onRequestHostAccessibility,
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("dedicated_trackpad_accessibility_notice")
                        ) {
                            Text(
                                text = "Tap to request Accessibility Control on $displayName",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    MultiTouchTrackpadSurface(
                        engineMode = engineMode,
                        onSendRemoteInputJson = onSendRemoteInputJson,
                        fullScreenMode = true,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                }
            }
        }
    }
}
