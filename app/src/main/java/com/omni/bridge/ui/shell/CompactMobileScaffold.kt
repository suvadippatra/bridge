package com.omni.bridge.ui.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.AudioEngineState
import com.omni.bridge.HotspotBand
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.TransportType
import com.omni.bridge.transport.NetworkTelemetryDashboardState
import com.omni.bridge.ui.BackpackScopeMode
import com.omni.bridge.ui.PrimaryTab
import com.omni.bridge.ui.components.TelemetryChartDashboardCard
import com.omni.bridge.ui.components.TransportSwitchMenuCard
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UltraSlimTopAppBar(
    currentTabTitle: String,
    activeTransport: TransportType,
    peers: List<PeerDeviceState>,
    savedPeers: List<SavedPeerRecord>,
    onOpenPeerQuickSheet: () -> Unit,
    onOpenQuickShare: () -> Unit
) {
    val singleOrPrimaryPeer: PeerDeviceState? = remember(peers) { peers.singleOrNull() }
    val primarySavedPeer: SavedPeerRecord? = remember(savedPeers) { savedPeers.firstOrNull() }
    val semanticColors = LocalBridgeSemanticColors.current
    val statusDotColor = when {
        peers.isNotEmpty() && (
            activeTransport == TransportType.HOTSPOT_AP ||
                activeTransport == TransportType.WIFI_DIRECT ||
                activeTransport == TransportType.LAN_MDNS
            ) -> semanticColors.statusOnline
        peers.isNotEmpty() ||
            activeTransport == TransportType.BLUETOOTH_RFCOMM ||
            activeTransport == TransportType.BLE_GATT -> semanticColors.statusBluetooth
        primarySavedPeer != null -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.outline
    }

    TopAppBar(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("persistent_status_bar"),
        expandedHeight = 56.dp,
        windowInsets = WindowInsets.safeDrawing
            .union(WindowInsets.captionBar)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusDotColor)
                        .testTag("top_bar_status_dot")
                )
                Text(
                    text = currentTabTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        actions = {
            val showPeerStatusChip = singleOrPrimaryPeer != null || peers.size > 1 || primarySavedPeer != null
            AnimatedVisibility(
                visible = showPeerStatusChip,
                enter = fadeIn() + expandHorizontally(),
                exit = fadeOut() + shrinkHorizontally()
            ) {
                if (singleOrPrimaryPeer != null) {
                    val isTablet = singleOrPrimaryPeer.isTablet
                    val displayName = singleOrPrimaryPeer.customAliasName?.takeIf { it.isNotBlank() }
                        ?: singleOrPrimaryPeer.deviceName
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .widthIn(max = 148.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onOpenPeerQuickSheet() }
                            .testTag("connected_peer_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                painter = if (isTablet) painterResource(R.drawable.ic_tablet_mac) else painterResource(R.drawable.ic_phone_android),
                                contentDescription = if (isTablet) "Tablet" else "Phone",
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = displayName,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else if (peers.size > 1) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .widthIn(max = 148.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onOpenPeerQuickSheet() }
                            .testTag("connected_peer_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_hub),
                                contentDescription = "Multiple Devices",
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = "${peers.size} Linked",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else if (primarySavedPeer != null) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .widthIn(max = 148.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onOpenPeerQuickSheet() }
                            .testTag("standby_peer_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_bolt),
                                contentDescription = "Reconnect Saved Device",
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            val savedPeerLabel = primarySavedPeer.customName?.takeIf { it.isNotBlank() }
                                ?: primarySavedPeer.deviceId
                            Text(
                                text = savedPeerLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            IconButton(
                onClick = onOpenQuickShare,
                modifier = Modifier.testTag("top_bar_quick_share_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Share,
                    contentDescription = "Quick Share & Clipboard Sync",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    )
}

@Composable
fun MiniPlayerBar(
    audioState: AudioEngineState,
    onTogglePlayPause: () -> Unit,
    onStop: () -> Unit,
    onOpenStudio: () -> Unit
) {
    val title = when {
        audioState.isCapturing -> "Live App Audio (${audioState.activeAudioTransportLabel})"
        audioState.isReceiving -> "Receiving Multi-Speaker Stream"
        !audioState.currentMediaTitle.isNullOrBlank() -> audioState.currentMediaTitle
        else -> "Multi-Speaker Audio Active"
    }

    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        tonalElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clickable { onOpenStudio() }
            .testTag("floating_mini_player_bar")
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_graphic_eq),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Offset ${audioState.syncedClockOffsetMs}ms · Tap to open Studio",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.75f),
                        maxLines = 1
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (!audioState.isCapturing && !audioState.isReceiving) {
                    IconButton(
                        onClick = onTogglePlayPause,
                        modifier = Modifier.testTag("mini_player_play_pause_button")
                    ) {
                        Icon(
                            painter = if (audioState.isPlayingLocalMedia) painterResource(R.drawable.ic_pause) else rememberVectorPainter(Icons.Default.PlayArrow),
                            contentDescription = if (audioState.isPlayingLocalMedia) "Pause" else "Play"
                        )
                    }
                }
                IconButton(
                    onClick = onStop,
                    modifier = Modifier.testTag("mini_player_stop_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_stop),
                        contentDescription = "Stop"
                    )
                }
            }
        }
    }
}

@Composable
fun PeerAndBackpackQuickSheet(
    localNode: PeerDeviceState,
    peers: List<PeerDeviceState>,
    savedPeers: List<SavedPeerRecord>,
    activeTransport: TransportType,
    autoSwitchSameWifiEnabled: Boolean = true,
    backpackScopeMode: BackpackScopeMode,
    selectedHotspotBand: HotspotBand,
    networkTelemetry: NetworkTelemetryDashboardState = NetworkTelemetryDashboardState(),
    onClose: () -> Unit,
    onSwitchToWifi: (String?) -> Unit = {},
    onSwitchToBluetooth: (String?) -> Unit = {},
    onAutoSwitchSameWifiChange: (Boolean) -> Unit = {},
    onWakeOrReconnectPeer: (String?) -> Unit,
    onOpenQuickShare: () -> Unit,
    onOpenQrPairing: () -> Unit = {},
    onScanNearbyDevices: () -> Unit = {},
    onSelectHotspotBand: (HotspotBand) -> Unit,
    onSelectBackpackScope: (BackpackScopeMode) -> Unit,
    onWakeHotspot: () -> Unit,
    onStopHotspot: () -> Unit
) {
    val primaryPeer = peers.firstOrNull()
    val primarySavedPeer = savedPeers.firstOrNull()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .testTag("peer_and_backpack_quick_sheet"),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = primaryPeer?.customAliasName?.takeIf { it.isNotBlank() }
                        ?: primaryPeer?.deviceName
                        ?: primarySavedPeer?.customName?.takeIf { it.isNotBlank() }
                        ?: primarySavedPeer?.deviceId
                        ?: localNode.deviceName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        primaryPeer != null -> "Connected · ${transportLabel(activeTransport)}"
                        primarySavedPeer != null -> "Offline · Saved"
                        else -> "Standby · Ready to Pair"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (primaryPeer != null && primaryPeer.hasLiveTelemetry) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.testTag("quick_sheet_live_telemetry")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_battery_charging_full),
                            contentDescription = "Peer Battery",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "${primaryPeer.batteryPct}%",
                            style = MaterialTheme.typography.labelLarge,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_thermostat),
                            contentDescription = "Peer Temperature",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.secondary
                        )
                        Text(
                            text = String.format(Locale.US, "%.1f°C", primaryPeer.tempCelsius),
                            style = MaterialTheme.typography.labelLarge,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.testTag("quick_sheet_close_button")
            ) {
                Icon(imageVector = Icons.Default.Close, contentDescription = "Close")
            }
        }

        TransportSwitchMenuCard(
            peers = peers,
            activeTransport = activeTransport,
            autoSwitchSameWifiEnabled = autoSwitchSameWifiEnabled,
            onSwitchToWifi = onSwitchToWifi,
            onSwitchToBluetooth = onSwitchToBluetooth,
            onAutoSwitchSameWifiChange = onAutoSwitchSameWifiChange
        )

        if (peers.isNotEmpty() || networkTelemetry.isWebSocketSessionActive) {
            TelemetryChartDashboardCard(
                telemetry = networkTelemetry,
                compactMode = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledTonalButton(
                onClick = { onWakeOrReconnectPeer(primarySavedPeer?.deviceId) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("quick_sheet_wake_default_peer_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(painterResource(R.drawable.ic_bolt), contentDescription = null, modifier = Modifier.size(17.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (primaryPeer != null) "Refresh Link" else "Reconnect",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            FilledTonalButton(
                onClick = onOpenQuickShare,
                modifier = Modifier
                    .weight(1f)
                    .testTag("quick_sheet_open_quick_share_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(17.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Quick Share", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        if (peers.isEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onOpenQrPairing,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_sheet_pair_qr_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(painterResource(R.drawable.ic_qr_code_2), contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Pair via QR", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onScanNearbyDevices,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_sheet_scan_nearby_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(painterResource(R.drawable.ic_hub), contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Scan Nearby", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        if (savedPeers.isNotEmpty()) {
            HorizontalDivider()
            Text(
                text = "Saved Devices",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                savedPeers.forEach { saved ->
                    val isConnected = peers.any { it.deviceId == saved.deviceId }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isConnected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable {
                                if (!isConnected) {
                                    onWakeOrReconnectPeer(saved.deviceId)
                                }
                            }
                            .testTag("quick_sheet_saved_peer_${saved.deviceId}")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_phone_android),
                                    contentDescription = null,
                                    tint = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = saved.customName?.takeIf { it.isNotBlank() } ?: saved.deviceId,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isConnected) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = if (isConnected) "Active" else "Connect",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        if (peers.isNotEmpty()) {
            HorizontalDivider()

            Text(
                text = "Remote Hotspot Control & Network Band (via Bluetooth)",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HotspotBand.entries.forEach { band ->
                    val selected = selectedHotspotBand == band
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectHotspotBand(band) },
                        label = {
                            Text(
                                text = band.label,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1
                            )
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("quick_sheet_band_${band.name.lowercase()}")
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onWakeHotspot,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_sheet_wake_hotspot_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(painterResource(R.drawable.ic_wifi_tethering), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Turn On (${selectedHotspotBand.label})",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = onStopHotspot,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_sheet_stop_hotspot_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Turn Off Hotspot", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
fun BackpackModeQuickSheet(
    peers: List<PeerDeviceState>,
    backpackScopeMode: BackpackScopeMode,
    speakerFirewallEnabled: Boolean,
    onSelectBackpackScope: (BackpackScopeMode) -> Unit,
    onToggleSpeakerFirewall: (Boolean) -> Unit,
    onClose: () -> Unit
) {
    val primaryPeer = peers.firstOrNull()
    val peerDisplayName = primaryPeer?.customAliasName?.takeIf { it.isNotBlank() }
        ?: primaryPeer?.deviceName
        ?: "Connected Peer"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_backpack),
                    contentDescription = "Backpack Mode",
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Backpack & Thermal Guard",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.testTag("backpack_sheet_close_button")
            ) {
                Icon(imageVector = Icons.Default.Close, contentDescription = "Close Backpack Sheet")
            }
        }

        if (primaryPeer != null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = peerDisplayName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_battery_charging_full),
                                contentDescription = "Battery",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "${primaryPeer.batteryPct}%",
                                style = MaterialTheme.typography.labelLarge,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_thermostat),
                                contentDescription = "Thermal",
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = String.format(Locale.US, "%.1f°C", primaryPeer.tempCelsius),
                                style = MaterialTheme.typography.labelLarge,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            BackpackScopeMode.entries.forEach { mode ->
                val selected = backpackScopeMode == mode
                val label = when (mode) {
                    BackpackScopeMode.LOCAL -> "Local Bag Lock"
                    BackpackScopeMode.REMOTE -> "Remote Bag"
                    BackpackScopeMode.OFF -> "Off"
                }
                FilledTonalButton(
                    onClick = { onSelectBackpackScope(mode) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("backpack_scope_${mode.name.lowercase()}"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    if (selected) {
                        Icon(imageVector = Icons.Default.Check, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_shield),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Silent Speaker Firewall",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(
                    checked = speakerFirewallEnabled,
                    onCheckedChange = onToggleSpeakerFirewall,
                    modifier = Modifier.testTag("backpack_firewall_switch")
                )
            }
        }
    }
}

fun transportLabel(transport: TransportType): String = when (transport) {
    TransportType.HOTSPOT_AP -> "Wi-Fi Hotspot 5GHz"
    TransportType.WIFI_DIRECT -> "Wi-Fi Direct P2P"
    TransportType.LAN_MDNS -> "Wi-Fi LAN"
    TransportType.BLUETOOTH_RFCOMM -> "Bluetooth RFCOMM"
    TransportType.BLE_GATT -> "Bluetooth LE"
    TransportType.NONE -> "Standby"
}

@Composable
fun tabIcon(tab: PrimaryTab): Painter = when (tab) {
    PrimaryTab.DEVICES -> painterResource(R.drawable.ic_hub)
    PrimaryTab.STUDIO -> painterResource(R.drawable.ic_graphic_eq)
    PrimaryTab.COMMS -> rememberVectorPainter(Icons.Default.Call)
    PrimaryTab.FILES -> painterResource(R.drawable.ic_folder)
    PrimaryTab.SETTINGS -> rememberVectorPainter(Icons.Default.Settings)
}
