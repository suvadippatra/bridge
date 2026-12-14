package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.ControlPacket
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportType
import com.omni.bridge.ui.components.ResizableSplitPane
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import java.util.Locale

private enum class TabletTopSection(
    val label: String,
    val icon: ImageVector? = null,
    val iconRes: Int? = null,
    val targetTab: PrimaryTab,
    val testTag: String
) {
    CALLS("Calls", icon = Icons.Default.Call, targetTab = PrimaryTab.COMMS, testTag = "ltw_tab_calls"),
    MESSAGES("Messages", iconRes = R.drawable.ic_sms, targetTab = PrimaryTab.COMMS, testTag = "ltw_tab_messages"),
    FILES("Files", iconRes = R.drawable.ic_folder, targetTab = PrimaryTab.FILES, testTag = PrimaryTab.FILES.tag),
    CHAT("Chat", iconRes = R.drawable.ic_chat, targetTab = PrimaryTab.DEVICES, testTag = PrimaryTab.DEVICES.tag),
    STUDIO("Studio", iconRes = R.drawable.ic_graphic_eq, targetTab = PrimaryTab.STUDIO, testTag = PrimaryTab.STUDIO.tag);

    @Composable
    fun iconPainter(): Painter = icon?.let { rememberVectorPainter(it) } ?: painterResource(iconRes!!)
}

/**
 * Adaptive Split-Pane Tablet & DeX Shell.
 *
 * - **Left Resizable Sidebar (`ResizableSplitPane`, ~28-32%)**:
 *   1. Permanently visible connected Device Status Card (one-line icon telemetry + Trackpad / Hotspot / Walkie / Mute quick icon buttons)
 *   2. Mirrored Notifications Feed directly underneath
 *
 * - **Right Workspace Pane (~68-72%)**:
 *   1. Clean top tab strip (`Calls`, `Messages`, `Files`, `Chat`, `Studio`) + Settings
 *   2. Full-height active workspace content with inner 2-pane master-detail splits enabled
 */
@Composable
fun AdaptiveTabletWorkspaceShell(
    uiState: BridgeUiState,
    connectedPeers: List<PeerDeviceState>,
    visibleTabs: List<PrimaryTab>,
    currentTab: PrimaryTab,
    onSelectTab: (PrimaryTab) -> Unit,
    onSelectPeerWorkspace: (String) -> Unit,
    onReconnectSavedPeer: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER")
    onMakeDefaultPeer: (String) -> Unit,
    onStartBluetoothScan: () -> Unit,
    @Suppress("UNUSED_PARAMETER")
    onInitiateStandaloneWifiDirect: () -> Unit,
    onWakeRemoteHotspot: () -> Unit,
    @Suppress("UNUSED_PARAMETER")
    onOpenQrPairing: () -> Unit,
    @Suppress("UNUSED_PARAMETER")
    onOpenQuickShare: () -> Unit,
    @Suppress("UNUSED_PARAMETER")
    onSyncClipboardNow: () -> Unit,
    @Suppress("UNUSED_PARAMETER")
    onOpenBackpackSheet: () -> Unit,
    onRefreshDataSync: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenTrackpad: () -> Unit = { onSelectTab(PrimaryTab.STUDIO) },
    onToggleWalkieTalkie: () -> Unit = {},
    onToggleMute: (Boolean) -> Unit = {},
    onDismissMirroredNotification: (String) -> Unit = {},
    workspaceContent: @Composable () -> Unit
) {
    val activePeer = remember(connectedPeers, uiState.selectedWorkspacePeerId, uiState.defaultPeerId) {
        connectedPeers.firstOrNull { it.deviceId == uiState.selectedWorkspacePeerId }
            ?: connectedPeers.firstOrNull { it.deviceId == uiState.defaultPeerId || it.isDefaultPeer }
            ?: connectedPeers.firstOrNull()
    }
    val savedDefaultPeer = remember(uiState.savedPeers, uiState.defaultPeerId) {
        uiState.savedPeers.firstOrNull { it.isDefault || it.deviceId == uiState.defaultPeerId }
            ?: uiState.savedPeers.firstOrNull()
    }
    val activeTransport = activePeer?.activeTransport ?: uiState.localNode.activeTransport
    val hasConnectedPhone = connectedPeers.isNotEmpty()
    var isMuted by rememberSaveable { mutableStateOf(false) }
    var activeTopSection by rememberSaveable { mutableStateOf(TabletTopSection.CHAT) }

    val activeNotifications = remember(uiState.mirroredNotifications, activePeer?.deviceId) {
        uiState.mirroredNotifications
            .filter { !it.isRemoved }
            .filter { notif ->
                activePeer == null ||
                    notif.sourceDeviceId.isBlank() ||
                    notif.sourceDeviceId == activePeer.deviceId
            }
            .sortedByDescending { it.timestamp }
    }

    var isLeftSidebarCollapsed by rememberSaveable { mutableStateOf(false) }

    val leftPanelComposable: @Composable () -> Unit = {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier
                .fillMaxSize()
                .testTag("link_to_windows_left_device_panel")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 1. Permanently visible Device Status Card (one-line icon telemetry + Trackpad / Hotspot / Walkie / Mute)
                LinkToWindowsDeviceHeaderCard(
                    activePeer = activePeer,
                    savedDefaultPeer = savedDefaultPeer,
                    activeTransport = activeTransport,
                    isConnecting = !uiState.isConnectingPeerId.isNullOrBlank(),
                    isWalkieActive = uiState.walkieTalkie.isActive,
                    isMuted = isMuted,
                    onReconnectDefault = {
                        val targetId = activePeer?.deviceId
                            ?: savedDefaultPeer?.deviceId
                        if (!targetId.isNullOrBlank()) {
                            onReconnectSavedPeer(targetId)
                        } else {
                            onStartBluetoothScan()
                        }
                    },
                    onRefreshDataSync = onRefreshDataSync,
                    onOpenTrackpad = onOpenTrackpad,
                    onWakeRemoteHotspot = onWakeRemoteHotspot,
                    onToggleWalkieTalkie = onToggleWalkieTalkie,
                    onToggleMute = {
                        isMuted = !isMuted
                        onToggleMute(isMuted)
                    }
                )

                // 2. Mirrored Notifications Feed directly underneath
                MirroredNotificationsFeed(
                    notifications = activeNotifications,
                    isConnected = hasConnectedPhone,
                    onRefresh = onRefreshDataSync,
                    onDismiss = onDismissMirroredNotification,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            }
        }
    }

    val rightWorkspaceComposable: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Horizontal Workspace Bar: Calls, Messages, Files, Chat, Studio
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("link_to_windows_top_tab_bar")
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterChip(
                                selected = !isLeftSidebarCollapsed,
                                onClick = { isLeftSidebarCollapsed = !isLeftSidebarCollapsed },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_phone_android),
                                        contentDescription = "Toggle Device Panel",
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                label = {
                                    Text(
                                        text = if (isLeftSidebarCollapsed) "Show Phone" else "Phone",
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                },
                                modifier = Modifier.testTag("ltw_toggle_sidebar_chip")
                            )

                            val hasAnySimAvailable = uiState.localNode.hasSimCard || (activePeer?.hasSimCard == true)
                            TabletTopSection.entries.forEach { section ->
                                if ((section == TabletTopSection.CALLS || section == TabletTopSection.MESSAGES) && !hasAnySimAvailable) {
                                    return@forEach
                                }
                                val isAvailable = visibleTabs.contains(section.targetTab)
                                val selected = when {
                                    currentTab == PrimaryTab.SETTINGS -> false
                                    currentTab == PrimaryTab.COMMS &&
                                        (section == TabletTopSection.CALLS || section == TabletTopSection.MESSAGES) ->
                                        activeTopSection == section
                                    else -> currentTab == section.targetTab
                                }
                                FilterChip(
                                    selected = selected,
                                    enabled = isAvailable,
                                    onClick = {
                                        activeTopSection = section
                                        if (section == TabletTopSection.CHAT && activePeer != null) {
                                            onSelectPeerWorkspace(activePeer.deviceId)
                                        }
                                        onSelectTab(section.targetTab)
                                    },
                                    leadingIcon = {
                                        Icon(
                                            painter = section.iconPainter(),
                                            contentDescription = null,
                                            modifier = Modifier.size(17.dp)
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = section.label,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    },
                                    modifier = Modifier.testTag(section.testTag)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            AnimatedVisibility(
                                visible = hasConnectedPhone,
                                enter = fadeIn() + expandHorizontally(),
                                exit = fadeOut() + shrinkHorizontally()
                            ) {
                                FilledTonalButton(
                                    onClick = onRefreshDataSync,
                                    shape = RoundedCornerShape(999.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.testTag("ltw_top_sync_all_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = "Sync All",
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = "Sync",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            if (visibleTabs.contains(PrimaryTab.SETTINGS)) {
                                IconButton(
                                    onClick = { onSelectTab(PrimaryTab.SETTINGS) },
                                    modifier = Modifier
                                        .size(36.dp)
                                        .testTag(PrimaryTab.SETTINGS.tag)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Settings,
                                        contentDescription = "Settings",
                                        tint = if (currentTab == PrimaryTab.SETTINGS) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                workspaceContent()
            }
        }
    }

    if (isLeftSidebarCollapsed) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .testTag("link_to_windows_tablet_shell")
        ) {
            rightWorkspaceComposable()
        }
    } else {
        ResizableSplitPane(
            initialSplitFraction = 0.30f,
            minSplitFraction = 0.28f,
            maxSplitFraction = 0.34f,
            splitKey = "link_to_windows_tablet_shell",
            modifier = modifier
                .fillMaxSize()
                .testTag("link_to_windows_tablet_shell"),
            leftPane = { leftPanelComposable() },
            rightPane = { rightWorkspaceComposable() }
        )
    }
}

@Composable
private fun LinkToWindowsDeviceHeaderCard(
    activePeer: PeerDeviceState?,
    savedDefaultPeer: SavedPeerRecord?,
    activeTransport: TransportType,
    isConnecting: Boolean,
    isWalkieActive: Boolean,
    isMuted: Boolean,
    onReconnectDefault: () -> Unit,
    onRefreshDataSync: () -> Unit,
    onOpenTrackpad: () -> Unit,
    onWakeRemoteHotspot: () -> Unit,
    onToggleWalkieTalkie: () -> Unit,
    onToggleMute: () -> Unit
) {
    val deviceTitle = activePeer?.customAliasName?.takeIf { it.isNotBlank() }
        ?: activePeer?.deviceName
        ?: savedDefaultPeer?.customName?.takeIf { it.isNotBlank() }
        ?: savedDefaultPeer?.deviceId
        ?: "No Phone Linked"

    val semanticColors = LocalBridgeSemanticColors.current
    val isConnected = activePeer != null
    val statusBadgeColor = when {
        isConnected && (
            activeTransport == TransportType.WIFI_DIRECT ||
                activeTransport == TransportType.HOTSPOT_AP ||
                activeTransport == TransportType.LAN_MDNS
            ) -> semanticColors.statusOnline
        isConnected -> semanticColors.statusBluetooth
        isConnecting -> semanticColors.statusWarning
        else -> MaterialTheme.colorScheme.outline
    }

    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ltw_device_header_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(R.drawable.ic_phone_android),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = deviceTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        val roleLabel = when (activePeer?.topologyMode ?: savedDefaultPeer?.topologyMode) {
                            TopologyMode.RECEIVER -> "Receiver"
                            TopologyMode.HOST -> "Host"
                            else -> if (activePeer?.hasSimCard == false || savedDefaultPeer?.hasSimCard == false) "Receiver" else "Host"
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(statusBadgeColor)
                            )
                            Text(
                                text = when {
                                    isConnected -> "$roleLabel · ${shortTransportLabel(activeTransport)}"
                                    isConnecting -> "Connecting..."
                                    savedDefaultPeer != null -> "$roleLabel · Offline"
                                    else -> "Unpaired"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                AnimatedVisibility(
                    visible = isConnected,
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    IconButton(
                        onClick = onRefreshDataSync,
                        modifier = Modifier
                            .size(34.dp)
                            .testTag("ltw_refresh_sync_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Sync Data",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            if (!isConnected && savedDefaultPeer != null) {
                Button(
                    onClick = onReconnectDefault,
                    shape = RoundedCornerShape(999.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ltw_instant_reconnect_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_bolt),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Connect", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
                }
            }

            // One-line icon telemetry strip
            if (activePeer != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ltw_one_line_telemetry"),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_battery_charging_full),
                            contentDescription = "Battery",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "${activePeer.batteryPct}%",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_thermostat),
                            contentDescription = "Temperature",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = String.format(Locale.US, "%.1f°C", activePeer.tempCelsius),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    if (activePeer.hasSimCard) {
                        Icon(
                            painter = painterResource(R.drawable.ic_signal_cellular_alt),
                            contentDescription = "SIM Signal",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    val linkIcon = when (activeTransport) {
                        TransportType.BLUETOOTH_RFCOMM,
                        TransportType.BLE_GATT -> painterResource(R.drawable.ic_bluetooth)
                        TransportType.WIFI_DIRECT,
                        TransportType.HOTSPOT_AP,
                        TransportType.LAN_MDNS -> painterResource(R.drawable.ic_wifi)
                        TransportType.NONE -> painterResource(R.drawable.ic_link)
                    }
                    Icon(
                        painter = linkIcon,
                        contentDescription = shortTransportLabel(activeTransport),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            // Quick Trackpad / Hotspot / Walkie / Mute icon buttons (only when connected or walkie active)
            AnimatedVisibility(
                visible = isConnected || isWalkieActive,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ltw_quick_control_icons"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    QuickDeviceIconButton(
                        icon = painterResource(R.drawable.ic_touch_app),
                        contentDescription = "Trackpad",
                        active = false,
                        enabled = isConnected,
                        onClick = onOpenTrackpad,
                        testTag = "ltw_quick_trackpad_button"
                    )
                    QuickDeviceIconButton(
                        icon = painterResource(R.drawable.ic_wifi_tethering),
                        contentDescription = "Hotspot",
                        active = activeTransport == TransportType.HOTSPOT_AP,
                        enabled = isConnected,
                        onClick = onWakeRemoteHotspot,
                        testTag = "ltw_quick_hotspot_button"
                    )
                    QuickDeviceIconButton(
                        icon = if (isWalkieActive) painterResource(R.drawable.ic_mic) else painterResource(R.drawable.ic_record_voice_over),
                        contentDescription = "Walkie",
                        active = isWalkieActive,
                        enabled = isConnected || isWalkieActive,
                        onClick = onToggleWalkieTalkie,
                        testTag = "ltw_quick_walkie_button"
                    )
                    QuickDeviceIconButton(
                        icon = if (isMuted) painterResource(R.drawable.ic_volume_off) else painterResource(R.drawable.ic_volume_up),
                        contentDescription = if (isMuted) "Unmute" else "Mute",
                        active = isMuted,
                        enabled = true,
                        onClick = onToggleMute,
                        testTag = "ltw_quick_mute_button"
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickDeviceIconButton(
    icon: Painter,
    contentDescription: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    FilledTonalIconButton(
        onClick = onClick,
        enabled = enabled,
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = if (active) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceContainerLowest
            },
            contentColor = if (active) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurface
            }
        ),
        modifier = Modifier
            .size(40.dp)
            .testTag(testTag)
    ) {
        Icon(
            painter = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun MirroredNotificationsFeed(
    notifications: List<ControlPacket.MirroredNotificationPacket>,
    isConnected: Boolean = true,
    onRefresh: () -> Unit,
    onDismiss: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = modifier
            .alpha(if (isConnected) 1f else 0.55f)
            .testTag("ltw_mirrored_notifications_feed")
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Notifications,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Notifications",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                    if (isConnected && notifications.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = "${notifications.size}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                AnimatedVisibility(
                    visible = isConnected,
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh Notifications",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            if (!isConnected || notifications.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_notifications_none),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp)
                        )
                        Text(
                            text = if (!isConnected) "Device disconnected" else "No notifications",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(notifications, key = { it.notifKey }) { notif ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("ltw_notif_item_${notif.notifKey}")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = notif.appName.ifBlank { notif.packageName },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (notif.title.isNotBlank()) {
                                        Text(
                                            text = notif.title,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (notif.text.isNotBlank()) {
                                        Text(
                                            text = notif.text,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { onDismiss(notif.notifKey) },
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Dismiss Notification",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun shortTransportLabel(transport: TransportType): String = when (transport) {
    TransportType.WIFI_DIRECT -> "Wi-Fi Direct"
    TransportType.HOTSPOT_AP -> "5GHz Hotspot"
    TransportType.LAN_MDNS -> "Wi-Fi"
    TransportType.BLUETOOTH_RFCOMM -> "Bluetooth"
    TransportType.BLE_GATT -> "Bluetooth LE"
    TransportType.NONE -> "Connected"
}
