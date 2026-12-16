package com.omni.bridge.ui.device

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.ControlPacket
import com.omni.bridge.HotspotBand
import com.omni.bridge.HotspotWakeState
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportHealthState
import com.omni.bridge.TransportType
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.transport.NetworkTelemetryDashboardState
import com.omni.bridge.ui.components.CompactSearchBar
import com.omni.bridge.ui.components.TelemetryChartDashboardCard
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun GatheredDeviceNotificationsView(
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
                        CompactSearchBar(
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
                                label = { Text("All (${notifications.size})", maxLines = 1, softWrap = false) },
                                modifier = Modifier.testTag("notif_filter_all")
                            )
                            appGroups.forEach { (appLabel, items) ->
                                FilterChip(
                                    selected = selectedAppFilter == appLabel,
                                    onClick = {
                                        selectedAppFilter = if (selectedAppFilter == appLabel) null else appLabel
                                    },
                                    label = { Text("$appLabel (${items.size})", maxLines = 1, softWrap = false) }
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
                                        Icon(painterResource(R.drawable.ic_sync), contentDescription = null, modifier = Modifier.size(15.dp))
                                    },
                                    label = { Text("Sync", maxLines = 1, softWrap = false) },
                                    modifier = Modifier.testTag("sync_notifications_now_button")
                                )
                            }
                            AssistChip(
                                onClick = onOpenSettingsForNotifApps,
                                leadingIcon = {
                                    Icon(painterResource(R.drawable.ic_filter_list), contentDescription = null, modifier = Modifier.size(15.dp))
                                },
                                label = { Text("Filter", maxLines = 1, softWrap = false) },
                                modifier = Modifier.testTag("summary_bar_app_filter_button")
                            )
                            AssistChip(
                                onClick = onClearAll,
                                leadingIcon = {
                                    Icon(painterResource(R.drawable.ic_clear_all), contentDescription = null, modifier = Modifier.size(15.dp))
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
                                        Icon(painterResource(R.drawable.ic_sync), contentDescription = null, modifier = Modifier.size(15.dp))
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
                                    Icon(painterResource(R.drawable.ic_filter_list), contentDescription = null, modifier = Modifier.size(15.dp))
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
                                            onClick = { onReply(notif.notifKey, "__ACTION__:$actionLabel") },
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

@Composable
fun PerDeviceSettingsPage(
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
        if (showDeviceLatencyTelemetry && peer != null) {
            TelemetryChartDashboardCard(
                telemetry = peerTelemetry,
                compactMode = true,
                title = "Link Latency & Speed",
                modifier = Modifier.fillMaxWidth()
            )
        }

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
