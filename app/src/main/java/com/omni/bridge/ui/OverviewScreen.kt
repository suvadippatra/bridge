package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import com.omni.bridge.PeerAccessPermission
import com.omni.bridge.PeerAccessPermissions
import com.omni.bridge.QrTransportMode
import com.omni.bridge.ui.modals.ConnectAttemptProgressBanner
import com.omni.bridge.ui.modals.PeerAccessToggleChips
import kotlinx.coroutines.delay
import androidx.compose.runtime.LaunchedEffect
import com.omni.bridge.BtConnectionStatus
import com.omni.bridge.ConnectAttemptStage
import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.DiscoveredBtDevice
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportType
import com.omni.bridge.data.ActivityLogEntry
import com.omni.bridge.ui.components.TelemetryChartDashboardCard
import java.util.Locale

private data class MergedPeerDevice(
    val deviceId: String,
    val displayName: String,
    val livePeer: PeerDeviceState?,
    val savedPeer: SavedPeerRecord?
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun OverviewScreen(
    uiState: BridgeUiState,
    connectedPeers: List<PeerDeviceState>,
    onTriggerPeerScan: () -> Unit,
    onTriggerWifiScan: () -> Unit = onTriggerPeerScan,
    onConnectBluetoothDevice: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER")
    onDisconnectBluetoothDevice: (String) -> Unit = {},
    onConnectLanPeer: (com.omni.bridge.DiscoveredLanPeer) -> Unit = {},
    onTriggerHotspotWake: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER")
    onDismissPreFlightBanner: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER")
    onOpenBatteryOptimizationSettings: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER")
    onOpenHotspotSettings: () -> Unit = {},
    onSetTopologyMode: (TopologyMode) -> Unit = {},
    onOpenQrPairing: () -> Unit = {},
    onOpenDeviceWorkspace: (String) -> Unit = {},
    onRenamePeer: (String, String) -> Unit = { _, _ -> },
    onDisconnectPeerKeepSaved: (String) -> Unit = {},
    onRemoveSavedPeer: (String) -> Unit = {},
    onReconnectSavedPeer: (String) -> Unit = {},
    onInitiateBtPairing: (DiscoveredBtDevice) -> Unit = { onConnectBluetoothDevice(it.macAddress) },
    onInitiateLanPairing: (com.omni.bridge.DiscoveredLanPeer) -> Unit = { onConnectLanPeer(it) },
    onConnectWifiDirectPeer: (com.omni.bridge.WifiDirectPeerInfo) -> Unit = {},
    onAcceptPairing: () -> Unit = {},
    onDeclinePairing: () -> Unit = {},
    onOpenQrWithMode: (com.omni.bridge.QrTransportMode) -> Unit = { onOpenQrPairing() },
    activityLogEntries: List<ActivityLogEntry> = emptyList(),
    onClearActivityLog: () -> Unit = {},
    onStartAudioAccessoryScan: () -> Unit = {},
    onAddAudioAccessory: (com.omni.bridge.audioaccessory.BluetoothAudioCandidate) -> Unit = {},
    onOpenAudioAccessoryWorkspace: (String) -> Unit = {},
    onRemoveAudioAccessory: (String) -> Unit = {},
    onEnableQuickDropWebAndFtp: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER")
    onRefreshRemoteApps: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER")
    onLaunchRemoteApp: (com.omni.bridge.RemoteAppEntry) -> Unit = {},
    isBluetoothDiscoverable: Boolean = true,
    onRequestBtDiscoverable: () -> Unit = {},
    onSwitchPeerTransport: (peerId: String, transport: TransportType) -> Unit = { _, _ -> },
    onSendToDesk: () -> Unit = {
        onEnableQuickDropWebAndFtp()
        onTriggerHotspotWake()
    },
    onOpenLectureAudio: () -> Unit = {},
    onOpenListenTogether: () -> Unit = {},
    onOpenDocsAndPdfs: () -> Unit = {
        onEnableQuickDropWebAndFtp()
        onTriggerHotspotWake()
    },
    onSetConnectionPriority: (com.omni.bridge.data.ConnectionPriority) -> Unit = {},
    onOpenTempConnect: (() -> Unit)? = null,
    onRefreshDevices: (QrTransportMode?) -> Unit = { mode ->
        if (mode == QrTransportMode.BLUETOOTH) onTriggerPeerScan() else onTriggerWifiScan()
    },
    onCancelConnect: () -> Unit = {},
    onDismissConnectBanner: () -> Unit = {},
    onToggleShowAllRoles: (Boolean) -> Unit = {},
    onSetDefaultAccessPermissions: (PeerAccessPermissions) -> Unit = {},
    onSetPeerAccessPermissions: (String, PeerAccessPermissions) -> Unit = { _, _ -> }
) {
    var showAddDeviceSheet by remember { mutableStateOf(false) }
    var isPullRefreshing by remember { mutableStateOf(false) }
    LaunchedEffect(isPullRefreshing) {
        if (isPullRefreshing) {
            delay(1_100L)
            isPullRefreshing = false
        }
    }
    var showActivityLog by remember { mutableStateOf(false) }
    var sheetTargetDevice by remember { mutableStateOf<MergedPeerDevice?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var isRenamingInSheet by remember { mutableStateOf(false) }
    var dismissedNoteText by remember { mutableStateOf<String?>(null) }

    if (showActivityLog) {
        ActivityLogSubPage(
            entries = activityLogEntries,
            onClearAll = onClearActivityLog,
            onBack = { showActivityLog = false }
        )
        return
    }

    val mergedDevices = remember(connectedPeers, uiState.savedPeers) {
        val byId = LinkedHashMap<String, MergedPeerDevice>()
        connectedPeers.forEach { live ->
            val saved = uiState.savedPeers.firstOrNull { it.deviceId == live.deviceId }
            val display = live.customAliasName?.takeIf { it.isNotBlank() }
                ?: saved?.customName?.takeIf { it.isNotBlank() }
                ?: live.deviceName
            byId[live.deviceId] = MergedPeerDevice(
                deviceId = live.deviceId,
                displayName = display,
                livePeer = live,
                savedPeer = saved
            )
        }
        uiState.savedPeers.forEach { saved ->
            if (!byId.containsKey(saved.deviceId)) {
                byId[saved.deviceId] = MergedPeerDevice(
                    deviceId = saved.deviceId,
                    displayName = saved.customName?.takeIf { it.isNotBlank() } ?: saved.deviceId,
                    livePeer = null,
                    savedPeer = saved
                )
            }
        }
        byId.values.sortedWith(
            compareByDescending<MergedPeerDevice> { it.livePeer != null }
                .thenBy { it.displayName.lowercase() }
        )
    }

    val connectedMergedDevices = remember(mergedDevices) {
        mergedDevices.filter { it.livePeer != null }
    }
    val savedOfflineDevices = remember(mergedDevices) {
        mergedDevices.filter { it.livePeer == null }
    }

    var prevConnectedMergedCount by remember { androidx.compose.runtime.mutableIntStateOf(connectedMergedDevices.size) }
    androidx.compose.runtime.LaunchedEffect(connectedMergedDevices.size) {
        if (showAddDeviceSheet && connectedMergedDevices.size > prevConnectedMergedCount) {
            showAddDeviceSheet = false
        }
        prevConnectedMergedCount = connectedMergedDevices.size
    }

    val isAnyConnecting = uiState.discoveredBtDevices.any { it.connectionStatus == BtConnectionStatus.CONNECTING }

    val effectiveLifecycleState = when {
        uiState.transportHealth.pendingPairingSession != null -> ConnectionLifecycleState.VERIFYING
        connectedPeers.isNotEmpty() -> ConnectionLifecycleState.CONNECTED
        isAnyConnecting || uiState.transportHealth.connectionLifecycleState == ConnectionLifecycleState.SEARCHING ->
            ConnectionLifecycleState.SEARCHING
        else -> ConnectionLifecycleState.IDLE
    }

    PullToRefreshBox(
        isRefreshing = isPullRefreshing,
        onRefresh = {
            isPullRefreshing = true
            onRefreshDevices(null)
        },
        modifier = Modifier.fillMaxSize()
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 680.dp)
                    .testTag("overview_screen_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
            // Clean Pixel-style Header Row with relocated "+ Add a Device" pill button + Active Verification Banner
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "My Devices",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Button(
                            onClick = { showAddDeviceSheet = !showAddDeviceSheet },
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                            modifier = Modifier.testTag("add_a_device_cta_button")
                        ) {
                            Icon(
                                imageVector = if (showAddDeviceSheet) Icons.Default.Close else Icons.Default.Add,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (showAddDeviceSheet) "Close" else "Add a Device",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    ConnectionLifecycleStatusBanner(
                        lifecycleState = effectiveLifecycleState,
                        connectedCount = connectedPeers.size,
                        pendingPairing = uiState.transportHealth.pendingPairingSession
                    )

                    AnimatedVisibility(
                        visible = showAddDeviceSheet,
                        enter = expandVertically(
                            expandFrom = Alignment.Top,
                            animationSpec = tween(durationMillis = 260)
                        ) + fadeIn(animationSpec = tween(durationMillis = 220)),
                        exit = shrinkVertically(
                            shrinkTowards = Alignment.Top,
                            animationSpec = tween(durationMillis = 200)
                        ) + fadeOut()
                    ) {
                        val connectedDeviceIdSet = remember(connectedMergedDevices) {
                            connectedMergedDevices.map { it.deviceId.lowercase() }.toSet()
                        }
                        val connectedMacSet = remember(connectedMergedDevices) {
                            connectedMergedDevices.mapNotNull { dev ->
                                dev.savedPeer?.btMac?.takeIf { m -> m.isNotBlank() }?.uppercase()
                            }.toSet()
                        }
                        AddDeviceGuidedSheet(
                            topologyMode = uiState.topologyMode,
                            lifecycleState = effectiveLifecycleState,
                            connectedCount = connectedPeers.size,
                            pendingPairing = uiState.transportHealth.pendingPairingSession,
                            discoveredBtDevices = uiState.discoveredBtDevices.filterNot { bt ->
                                connectedMacSet.contains(bt.macAddress.uppercase()) ||
                                    (bt.peerDeviceId.isNotBlank() && connectedDeviceIdSet.contains(bt.peerDeviceId.lowercase()))
                            },
                            discoveredLanPeers = uiState.discoveredLanPeers.filterNot { lan ->
                                connectedDeviceIdSet.contains(lan.deviceId.lowercase())
                            },
                            discoveredWifiDirectPeers = uiState.discoveredWifiDirectPeers.filterNot { p2p ->
                                p2p.peerDeviceId.isNotBlank() && connectedDeviceIdSet.contains(p2p.peerDeviceId.lowercase())
                            },
                            onSelectTopologyMode = { mode -> onSetTopologyMode(mode) },
                            onStartBluetoothScan = { onTriggerPeerScan() },
                            onStartWifiScan = { onTriggerWifiScan() },
                            connectingPeerId = uiState.isConnectingPeerId,
                            onConnectBtPeer = { btDev -> onInitiateBtPairing(btDev) },
                            onConnectLanPeer = { lanPeer -> onInitiateLanPairing(lanPeer) },
                            onConnectWifiDirectPeer = { p2pPeer -> onConnectWifiDirectPeer(p2pPeer) },
                            onOpenQrModal = { qrMode ->
                                showAddDeviceSheet = false
                                onOpenQrWithMode(qrMode)
                            },
                            onDismiss = { showAddDeviceSheet = false },
                            detectedAudioCandidates = uiState.audioAccessoryHub.detectedCandidates,
                            isAudioScanning = uiState.audioAccessoryHub.isScanning,
                            onStartAudioScan = onStartAudioAccessoryScan,
                            onAddAudioAccessory = { candidate ->
                                onAddAudioAccessory(candidate)
                                onOpenAudioAccessoryWorkspace(candidate.macAddress)
                            },
                            connectionStatusNote = uiState.transportHealth.lastWatchdogNote,
                            isBluetoothDiscoverable = isBluetoothDiscoverable,
                            onRequestBtDiscoverable = onRequestBtDiscoverable,
                            connectionPriority = uiState.connectionPriority,
                            onSelectConnectionPriority = onSetConnectionPriority,
                            onOpenTempConnect = onOpenTempConnect,
                            showAllDiscoveryRoles = uiState.showAllDiscoveryRoles,
                            discoveryHealth = uiState.discoveryHealth,
                            connectAttempt = uiState.connectAttempt,
                            onToggleShowAllRoles = onToggleShowAllRoles,
                            onRefreshDevices = onRefreshDevices,
                            onCancelConnect = onCancelConnect,
                            onDismissConnectBanner = onDismissConnectBanner,
                            defaultAccessPermissions = uiState.defaultAccessPermissions,
                            onToggleDefaultAccess = { perm, enabled ->
                                val cur = uiState.defaultAccessPermissions
                                val updated = when (perm) {
                                    PeerAccessPermission.CALLS -> cur.copy(allowCalls = enabled)
                                    PeerAccessPermission.CONTACTS -> cur.copy(allowContacts = enabled)
                                    PeerAccessPermission.SMS -> cur.copy(allowSms = enabled)
                                    PeerAccessPermission.FILES -> cur.copy(allowFiles = enabled)
                                }
                                onSetDefaultAccessPermissions(updated)
                            }
                        )
                    }

                    val health = uiState.transportHealth
                    if (!showAddDeviceSheet) {
                        val hasTypedAttempt = uiState.connectAttempt != null && uiState.connectAttempt.stage != ConnectAttemptStage.IDLE
                        if (hasTypedAttempt) {
                            ConnectAttemptProgressBanner(
                                attempt = uiState.connectAttempt,
                                onCancel = onCancelConnect,
                                onDismiss = onDismissConnectBanner,
                                onRetry = { showAddDeviceSheet = true }
                            )
                        } else {
                            val note = health.lastWatchdogNote
                            val lowerNote = note.lowercase()
                            val isFailureNote = connectedPeers.isEmpty() && (
                                lowerNote.contains("failed") ||
                                    lowerNote.contains("not found") ||
                                    lowerNote.contains("not visible") ||
                                    lowerNote.contains("timed out") ||
                                    lowerNote.contains("no address")
                                )
                            val isActiveProgress = uiState.isConnectingPeerId != null
                            if ((isActiveProgress || isFailureNote) && dismissedNoteText != note) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = if (isFailureNote) {
                                        MaterialTheme.colorScheme.errorContainer
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("overview_live_connection_status_pill")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (!isFailureNote) {
                                            androidx.compose.material3.CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                strokeWidth = 2.dp,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer
                                            )
                                        }
                                        Text(
                                            text = note.ifBlank { "Connecting to peer..." },
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (isFailureNote) {
                                                MaterialTheme.colorScheme.onErrorContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSecondaryContainer
                                            },
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        IconButton(
                                            onClick = { dismissedNoteText = note },
                                            modifier = Modifier.size(48.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Close,
                                                contentDescription = "Dismiss connection notice",
                                                tint = if (isFailureNote) {
                                                    MaterialTheme.colorScheme.onErrorContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSecondaryContainer
                                                },
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val showHealOrQueue = health.isAutoHealing || health.pendingWakeCommandCount > 0
                    val showActivityLogButton = activityLogEntries.isNotEmpty() || uiState.hasConnectedInSession
                    AnimatedVisibility(
                        visible = showHealOrQueue || showActivityLogButton,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (showHealOrQueue) {
                                val pillLabel = buildString {
                                    if (health.isAutoHealing) {
                                        append(health.autoHealReason.ifBlank { "Auto-Heal Active" })
                                    }
                                    if (health.pendingWakeCommandCount > 0) {
                                        if (isNotEmpty()) append(" · ")
                                        append("Queue Active (${health.pendingWakeCommandCount})")
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .testTag("auto_heal_queue_status_pill")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_autorenew),
                                            contentDescription = "Background Auto-Heal Status",
                                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Text(
                                            text = pillLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            } else {
                                Spacer(modifier = Modifier.width(4.dp))
                            }

                            AnimatedVisibility(
                                visible = showActivityLogButton,
                                enter = fadeIn() + expandHorizontally(),
                                exit = fadeOut() + shrinkHorizontally()
                            ) {
                                FilledTonalButton(
                                    onClick = { showActivityLog = true },
                                    shape = RoundedCornerShape(999.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    modifier = Modifier.testTag("open_activity_log_button")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_history),
                                        contentDescription = "Activity Log",
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (activityLogEntries.isEmpty()) "Activity Log" else "Activity Log (${activityLogEntries.size})",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Session Throughput & Latency card: NEVER shown when disconnected; respects Settings toggle
            if (connectedMergedDevices.isNotEmpty() && uiState.showDeviceLatencyTelemetry) {
                item {
                    TelemetryChartDashboardCard(
                        telemetry = uiState.networkTelemetry,
                        compactMode = false,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Section 1: Connected Devices (Emerges from top to bottom ONLY when at least 1 device is connected)
            item {
                AnimatedVisibility(
                    visible = connectedMergedDevices.isNotEmpty(),
                    enter = expandVertically(
                        expandFrom = Alignment.Top,
                        animationSpec = tween(durationMillis = 280)
                    ) + fadeIn(animationSpec = tween(durationMillis = 240)),
                    exit = shrinkVertically(
                        shrinkTowards = Alignment.Top,
                        animationSpec = tween(durationMillis = 200)
                    ) + fadeOut()
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Connected Devices",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Text(
                                    text = "${connectedMergedDevices.size} Active",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                        .testTag("connected_limit_badge")
                                )
                            }
                        }

                        connectedMergedDevices.forEach { item ->
                            val perms = item.savedPeer?.accessPermissions()
                                ?: item.livePeer?.accessPermissions
                                ?: uiState.defaultAccessPermissions
                            MergedPeerDeviceCard(
                                item = item,
                                permissions = perms,
                                onTogglePermission = { perm, enabled ->
                                    val updated = when (perm) {
                                        PeerAccessPermission.CALLS -> perms.copy(allowCalls = enabled)
                                        PeerAccessPermission.CONTACTS -> perms.copy(allowContacts = enabled)
                                        PeerAccessPermission.SMS -> perms.copy(allowSms = enabled)
                                        PeerAccessPermission.FILES -> perms.copy(allowFiles = enabled)
                                    }
                                    onSetPeerAccessPermissions(item.deviceId, updated)
                                },
                                onTapOpenWorkspace = {
                                    onOpenDeviceWorkspace(item.deviceId)
                                },
                                onLongPressManage = {
                                    renameDraft = item.displayName
                                    isRenamingInSheet = false
                                    sheetTargetDevice = item
                                }
                            )
                        }
                    }
                }
            }

            // Section 2: Saved Devices (Unified list gathering saved mobile/tablet peers and neckband/audio accessories)
            item {
                val savedAccessories = uiState.audioAccessoryHub.savedAccessories
                AnimatedVisibility(
                    visible = savedOfflineDevices.isNotEmpty() || savedAccessories.isNotEmpty(),
                    enter = expandVertically(
                        expandFrom = Alignment.Top,
                        animationSpec = tween(durationMillis = 280)
                    ) + fadeIn(animationSpec = tween(durationMillis = 240)),
                    exit = shrinkVertically(
                        shrinkTowards = Alignment.Top,
                        animationSpec = tween(durationMillis = 200)
                    ) + fadeOut()
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "Saved Devices",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )

                        savedOfflineDevices.forEach { item ->
                            val perms = item.savedPeer?.accessPermissions()
                                ?: uiState.defaultAccessPermissions
                            MergedPeerDeviceCard(
                                item = item,
                                permissions = perms,
                                onTogglePermission = { perm, enabled ->
                                    val updated = when (perm) {
                                        PeerAccessPermission.CALLS -> perms.copy(allowCalls = enabled)
                                        PeerAccessPermission.CONTACTS -> perms.copy(allowContacts = enabled)
                                        PeerAccessPermission.SMS -> perms.copy(allowSms = enabled)
                                        PeerAccessPermission.FILES -> perms.copy(allowFiles = enabled)
                                    }
                                    onSetPeerAccessPermissions(item.deviceId, updated)
                                },
                                onTapOpenWorkspace = {
                                    onOpenDeviceWorkspace(item.deviceId)
                                },
                                onLongPressManage = {
                                    renameDraft = item.displayName
                                    isRenamingInSheet = false
                                    sheetTargetDevice = item
                                },
                                onReconnectSavedPeer = {
                                    val btMac = item.savedPeer?.btMac.orEmpty()
                                    if (btMac.isNotBlank()) {
                                        onConnectBluetoothDevice(btMac)
                                    } else {
                                        onReconnectSavedPeer(item.deviceId)
                                    }
                                }
                            )
                        }

                        savedAccessories.forEach { saved ->
                            val live = uiState.audioAccessoryHub.liveStatesByMac[saved.macAddress.uppercase()]
                            BluetoothAudioAccessoryCard(
                                saved = saved,
                                liveState = live,
                                onOpen = { onOpenAudioAccessoryWorkspace(saved.macAddress) },
                                onRemove = { onRemoveAudioAccessory(saved.macAddress) }
                            )
                        }
                    }
                }
            }

            // Connectionless Quick Drop (Web Portal + FTP — No App Required)
            item {
                val webDropUrl = uiState.fileExplorer.webDropUrl
                val ftpState = uiState.clipboardQuickShare.ftpServerState
                val hasActiveSharedFiles = uiState.clipboardQuickShare.hostedQuickShareItems.isNotEmpty()
                val isDropReady = (hasActiveSharedFiles && !webDropUrl.isNullOrBlank()) || ftpState.isRunning
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("connectionless_quick_drop_card")
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_wifi),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = "Quick Drop",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            FilledTonalButton(
                                onClick = {
                                    onEnableQuickDropWebAndFtp()
                                    onTriggerHotspotWake()
                                },
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("quick_drop_open_button")
                            ) {
                                Text(
                                    text = if (isDropReady) "Share / QR" else "Select Files",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        if (isDropReady) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (hasActiveSharedFiles && !webDropUrl.isNullOrBlank()) {
                                        Text(
                                            text = "Web Browser Drop: $webDropUrl",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (ftpState.isRunning && ftpState.ftpUrl.isNotBlank()) {
                                        Text(
                                            text = "FTP Explorer: ${ftpState.ftpUrl}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Minimalist Empty State when neither Connected, Saved, nor Bluetooth Audio devices exist
            if (connectedMergedDevices.isEmpty() && savedOfflineDevices.isEmpty() && uiState.audioAccessoryHub.savedAccessories.isEmpty()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 22.dp, horizontal = 18.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "No paired devices yet",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
    }

    val pendingPairingSession = uiState.transportHealth.pendingPairingSession
    if (pendingPairingSession != null) {
        PairingVerificationDialog(
            session = pendingPairingSession,
            onAccept = onAcceptPairing,
            onDecline = onDeclinePairing
        )
    }

    val activeSheetDevice = sheetTargetDevice
    if (activeSheetDevice != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { sheetTargetDevice = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.testTag("device_manage_sheet")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = activeSheetDevice.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (activeSheetDevice.livePeer != null) {
                                val roleLabel = when (activeSheetDevice.livePeer.topologyMode) {
                                    TopologyMode.RECEIVER -> "Receiver"
                                    TopologyMode.HOST -> "Host"
                                    else -> if (activeSheetDevice.livePeer.hasSimCard) "Host" else "Receiver"
                                }
                                val transportLabel = when (activeSheetDevice.livePeer.activeTransport) {
                                    TransportType.BLUETOOTH_RFCOMM -> "Bluetooth"
                                    TransportType.BLE_GATT -> "Bluetooth LE"
                                    TransportType.WIFI_DIRECT -> "Wi-Fi Direct"
                                    TransportType.HOTSPOT_AP -> "Wi-Fi Hotspot"
                                    TransportType.LAN_MDNS -> "Wi-Fi LAN"
                                    TransportType.NONE -> "Connecting"
                                }
                                "Connected as $roleLabel · $transportLabel"
                            } else {
                                "Saved Offline"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    IconButton(
                        onClick = { sheetTargetDevice = null },
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close Device Menu"
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                if (isRenamingInSheet) {
                    OutlinedTextField(
                        value = renameDraft,
                        onValueChange = { renameDraft = it },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        label = { Text("Device Name") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("sheet_rename_input")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { isRenamingInSheet = false },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Cancel", maxLines = 1, softWrap = false)
                        }
                        Button(
                            onClick = {
                                val clean = renameDraft.trim()
                                if (clean.isNotEmpty()) {
                                    onRenamePeer(activeSheetDevice.deviceId, clean)
                                    sheetTargetDevice = null
                                }
                            },
                            enabled = renameDraft.isNotBlank(),
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("sheet_rename_save")
                        ) {
                            Text("Save", maxLines = 1, softWrap = false)
                        }
                    }
                } else {
                    Button(
                        onClick = {
                            val targetId = activeSheetDevice.deviceId
                            sheetTargetDevice = null
                            onOpenDeviceWorkspace(targetId)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("sheet_open_workspace"),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Icon(painterResource(R.drawable.ic_link), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Open Device Page & Chat Hub", maxLines = 1, softWrap = false)
                    }

                    FilledTonalButton(
                        onClick = {
                            renameDraft = activeSheetDevice.displayName
                            isRenamingInSheet = true
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("sheet_rename_device"),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Rename Device", maxLines = 1, softWrap = false)
                    }

                    val sheetPerms = uiState.savedPeers.firstOrNull { it.deviceId == activeSheetDevice.deviceId }?.accessPermissions()
                        ?: activeSheetDevice.livePeer?.accessPermissions
                        ?: uiState.defaultAccessPermissions
                    PeerAccessToggleChips(
                        permissions = sheetPerms,
                        onToggle = { perm, enabled ->
                            val updated = when (perm) {
                                PeerAccessPermission.CALLS -> sheetPerms.copy(allowCalls = enabled)
                                PeerAccessPermission.CONTACTS -> sheetPerms.copy(allowContacts = enabled)
                                PeerAccessPermission.SMS -> sheetPerms.copy(allowSms = enabled)
                                PeerAccessPermission.FILES -> sheetPerms.copy(allowFiles = enabled)
                            }
                            onSetPeerAccessPermissions(activeSheetDevice.deviceId, updated)
                        },
                        testTagPrefix = "sheet_access_${activeSheetDevice.deviceId}"
                    )

                    if (activeSheetDevice.livePeer != null) {
                        val currentTransport = activeSheetDevice.livePeer.activeTransport
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("sheet_switch_transport_group")
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "Switch Transport Link",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    val transportOptions = listOf(
                                        TransportType.LAN_MDNS to "Wi-Fi",
                                        TransportType.WIFI_DIRECT to "Wi-Fi Direct",
                                        TransportType.BLUETOOTH_RFCOMM to "Bluetooth"
                                    )
                                    transportOptions.forEach { (transport, label) ->
                                        val isSelected = when (transport) {
                                            TransportType.LAN_MDNS -> currentTransport == TransportType.LAN_MDNS || currentTransport == TransportType.HOTSPOT_AP
                                            else -> currentTransport == transport
                                        }
                                        FilledTonalButton(
                                            onClick = {
                                                onSwitchPeerTransport(activeSheetDevice.deviceId, transport)
                                                sheetTargetDevice = null
                                            },
                                            shape = RoundedCornerShape(999.dp),
                                            colors = if (isSelected) {
                                                ButtonDefaults.filledTonalButtonColors(
                                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                                )
                                            } else {
                                                ButtonDefaults.filledTonalButtonColors(
                                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                                    contentColor = MaterialTheme.colorScheme.onSurface
                                                )
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(44.dp)
                                                .testTag("sheet_transport_${transport.name.lowercase()}")
                                        ) {
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                onDisconnectPeerKeepSaved(activeSheetDevice.deviceId)
                                sheetTargetDevice = null
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("sheet_disconnect_keep_saved"),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Icon(painterResource(R.drawable.ic_link_off), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Disconnect (Keep in Saved)", maxLines = 1, softWrap = false)
                        }
                    } else {
                        FilledTonalButton(
                            onClick = {
                                onReconnectSavedPeer(activeSheetDevice.deviceId)
                                sheetTargetDevice = null
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("sheet_reconnect_saved"),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Icon(painterResource(R.drawable.ic_autorenew), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Reconnect Now", maxLines = 1, softWrap = false)
                        }
                    }

                    Button(
                        onClick = {
                            onRemoveSavedPeer(activeSheetDevice.deviceId)
                            sheetTargetDevice = null
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("sheet_remove_device"),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Icon(painterResource(R.drawable.ic_delete_outline), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Remove Permanently", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MergedPeerDeviceCard(
    item: MergedPeerDevice,
    permissions: PeerAccessPermissions,
    onTogglePermission: (PeerAccessPermission, Boolean) -> Unit,
    onTapOpenWorkspace: () -> Unit,
    onLongPressManage: () -> Unit,
    onReconnectSavedPeer: () -> Unit = {}
) {
    val live = item.livePeer
    val isConnected = live != null
    val isTablet = live?.isTablet == true
    val roleLabel = when (live?.topologyMode ?: item.savedPeer?.topologyMode) {
        TopologyMode.RECEIVER -> "Receiver"
        TopologyMode.HOST -> "Host"
        else -> if (live?.hasSimCard == false || item.savedPeer?.hasSimCard == false) "Receiver" else "Host"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (isConnected) 1f else 0.68f)
            .clip(RoundedCornerShape(24.dp))
            .combinedClickable(
                onClick = onTapOpenWorkspace,
                onLongClick = onLongPressManage
            )
            .testTag("peer_card_${item.deviceId}"),
        shape = RoundedCornerShape(24.dp),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        color = if (isConnected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Row 1: Form-factor icon + Full-width device name + Overflow menu
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (isConnected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = if (isTablet) painterResource(R.drawable.ic_tablet_mac) else painterResource(R.drawable.ic_phone_android),
                            contentDescription = if (isTablet) "Tablet" else "Phone",
                            tint = if (isConnected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                IconButton(
                    onClick = onLongPressManage,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("peer_menu_${item.deviceId}")
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Manage Device"
                    )
                }
            }

            // Row 2: Single-line icon-only status strip ([SIM] + [Link] + [Battery %]) + Open/Connect pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("peer_status_strip_${item.deviceId}")
                ) {
                    val statusTint = if (isConnected) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }

                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (isConnected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        modifier = Modifier.testTag("peer_role_badge_${item.deviceId}")
                    ) {
                        Text(
                            text = roleLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (isConnected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }

                    if (live?.isMobileDataActive == true || (live?.hasSimCard == true && live.cellularSignalBars > 0)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_signal_cellular_alt),
                            contentDescription = live.cellularNetworkType.ifBlank { "Cellular" },
                            tint = statusTint,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    if (live?.isWifiConnected == true) {
                        Icon(
                            painter = painterResource(R.drawable.ic_wifi),
                            contentDescription = "Wi-Fi",
                            tint = statusTint,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    val linkIcon = when (live?.activeTransport) {
                        TransportType.BLUETOOTH_RFCOMM,
                        TransportType.BLE_GATT -> painterResource(R.drawable.ic_bluetooth_connected)
                        TransportType.WIFI_DIRECT,
                        TransportType.HOTSPOT_AP,
                        TransportType.LAN_MDNS -> painterResource(R.drawable.ic_wifi)
                        TransportType.NONE -> painterResource(R.drawable.ic_link)
                        null -> painterResource(R.drawable.ic_link_off)
                    }
                    if (live?.isWifiConnected != true || live.activeTransport == TransportType.BLUETOOTH_RFCOMM) {
                        Icon(
                            painter = linkIcon,
                            contentDescription = if (isConnected) "Active Link" else "Offline",
                            tint = statusTint,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    if (live != null && live.batteryPct > 0) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            if (live.isCharging) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_battery_charging_full),
                                    contentDescription = "Charging",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                            Text(
                                text = if (live.isCharging) "${live.batteryPct}%⚡" else "${live.batteryPct}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                color = statusTint,
                                maxLines = 1,
                                softWrap = false
                            )
                            if (live.thermalStatus == com.omni.bridge.ThermalStatusLevel.HOT ||
                                live.thermalStatus == com.omni.bridge.ThermalStatusLevel.CRITICAL
                            ) {
                                Text(
                                    text = "${live.tempCelsius.toInt()}°C",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                if (!isConnected) {
                    FilledTonalButton(
                        onClick = onReconnectSavedPeer,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.testTag("reconnect_saved_peer_${item.deviceId}")
                    ) {
                        Text(
                            text = "Connect",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                } else {
                    Button(
                        onClick = onTapOpenWorkspace,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.testTag("open_connected_peer_${item.deviceId}")
                    ) {
                        Text(
                            text = "Open",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            PeerAccessToggleChips(
                permissions = permissions,
                onToggle = onTogglePermission,
                testTagPrefix = "peer_access_${item.deviceId}"
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BluetoothAudioAccessoryCard(
    saved: com.omni.bridge.audioaccessory.SavedAudioAccessory,
    liveState: com.omni.bridge.audioaccessory.AudioAccessoryLiveState?,
    onOpen: () -> Unit,
    onRemove: () -> Unit
) {
    val isConnected = liveState?.connectionState == com.omni.bridge.audioaccessory.AudioAccessoryConnectionState.CONNECTED
    val batteryLabel = if (!isConnected) null else when (val b = liveState?.battery) {
        is com.omni.bridge.audioaccessory.BatteryTelemetry.SingleUnit -> "${b.levelPercent}%"
        is com.omni.bridge.audioaccessory.BatteryTelemetry.TriUnit ->
            listOfNotNull(
                b.leftPercent?.let { "L $it%" },
                b.rightPercent?.let { "R $it%" },
                b.casePercent?.let { "C $it%" }
            ).joinToString(" · ").ifBlank { null }
        else -> null
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (isConnected) 1f else 0.56f)
            .clip(RoundedCornerShape(24.dp))
            .combinedClickable(
                onClick = { if (isConnected) onOpen() },
                onLongClick = onRemove
            )
            .testTag("audio_accessory_card_${saved.macAddress}"),
        shape = RoundedCornerShape(24.dp),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        color = if (isConnected) {
            MaterialTheme.colorScheme.tertiaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = if (isConnected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(42.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = if (saved.formFactor == com.omni.bridge.audioaccessory.AudioFormFactor.TWS_EARBUDS) {
                            painterResource(R.drawable.ic_earbuds)
                        } else {
                            painterResource(R.drawable.ic_headphones)
                        },
                        contentDescription = saved.formFactor.label,
                        tint = if (isConnected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = saved.effectiveName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isConnected) "Connected" else "Disconnected",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (batteryLabel != null) {
                        Text(
                            text = "· $batteryLabel",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            FilledTonalButton(
                onClick = onOpen,
                enabled = isConnected,
                shape = RoundedCornerShape(999.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier
                    .height(44.dp)
                    .testTag("open_audio_accessory_${saved.macAddress}")
            ) {
                Text(if (isConnected) "Control" else "Offline", maxLines = 1, softWrap = false)
            }
        }
    }
}
