package com.omni.bridge.ui.device

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.ThermalStatusLevel
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportType
import com.omni.bridge.audio.WalkieTalkieUiState
import com.omni.bridge.transport.NetworkTelemetryDashboardState
import com.omni.bridge.ui.EncryptedEngineBadge
import com.omni.bridge.ui.components.TelemetryChartDashboardCard
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun PersistentDeviceTopHeader(
    displayName: String,
    peerRoleLabel: String = "Host",
    peer: PeerDeviceState?,
    showBackButton: Boolean,
    showDeviceSettings: Boolean,
    onBackClick: () -> Unit,
    onToggleSettingsClick: () -> Unit,
    onOpenTrackpadClick: () -> Unit = {},
    peerId: String = "",
    walkieTalkieState: WalkieTalkieUiState = WalkieTalkieUiState(),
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
        Column(modifier = Modifier.fillMaxWidth()) {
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DeviceConnectionOverviewCard(
    peerId: String,
    peer: PeerDeviceState?,
    savedPeer: SavedPeerRecord?,
    isPeerConnected: Boolean,
    hasSimCard: Boolean,
    isHotspotActive: Boolean,
    walkieTalkieState: WalkieTalkieUiState,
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
                                ThermalStatusLevel.CRITICAL -> "Overheating "
                                ThermalStatusLevel.HOT -> "Hot "
                                ThermalStatusLevel.WARM -> "Warm "
                                ThermalStatusLevel.NORMAL -> ""
                            }
                            TelemetryBadge(String.format(Locale.US, "%s%.0f°C", thermalPrefix, peer.tempCelsius))
                        }
                    }
                    EncryptedEngineBadge(capabilities = peer.capabilities)
                }
            }

            if (peer != null) {
                DeviceLatencyTelemetryStrip(
                    telemetry = telemetry,
                    expanded = showInlineLatencyChart,
                    onToggleExpand = onToggleLatencyChart,
                    onPulseNow = onPulseConnectionNow,
                    modifier = Modifier.fillMaxWidth()
                )
            }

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
    icon: Painter,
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
