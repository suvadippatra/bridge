package com.omni.bridge.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.ui.theme.JetBrainsMonoFamily

/**
 * Inline Developer Diagnostics & Protocol Packet Inspector.
 * Designed to expand smoothly inside the collapsed bottom Diagnostics row without
 * nested infinite-height LazyColumn conflicts or redundant horizontal padding.
 */
@Composable
fun ProtocolScreen(
    uiState: BridgeUiState,
    isExpanded: Boolean,
    onSelectKind: (PacketSampleKind) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("protocol_inspector_section"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        RawTelemetryCountersCard(uiState = uiState)

        Text(
            text = "CONTROL PACKET SCHEMA",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PacketSampleKind.entries.forEach { kind ->
                FilterChip(
                    selected = kind == uiState.selectedPacketKind,
                    onClick = { onSelectKind(kind) },
                    label = { Text(kind.label, maxLines = 1) },
                    modifier = Modifier.testTag("packet_chip_${kind.name.lowercase()}")
                )
            }
        }

        if (isExpanded) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                PacketWirePayloadCard(
                    kind = uiState.selectedPacketKind,
                    jsonPayload = uiState.serializedPacketJson,
                    verified = uiState.roundTripVerified,
                    modifier = Modifier.weight(0.55f)
                )
                LivePacketTrafficCard(
                    traffic = uiState.recentTraffic,
                    modifier = Modifier.weight(0.45f)
                )
            }
        } else {
            PacketWirePayloadCard(
                kind = uiState.selectedPacketKind,
                jsonPayload = uiState.serializedPacketJson,
                verified = uiState.roundTripVerified,
                modifier = Modifier.fillMaxWidth()
            )
            LivePacketTrafficCard(
                traffic = uiState.recentTraffic,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun RawTelemetryCountersCard(uiState: BridgeUiState) {
    val health = uiState.transportHealth
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("raw_tx_rx_counters_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "RAW TX / RX FRAME COUNTERS",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TelemetryMetricChip(
                    label = "TX FRAMES",
                    value = health.txPacketCount.toString(),
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricChip(
                    label = "RX FRAMES",
                    value = health.rxPacketCount.toString(),
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricChip(
                    label = "TCP / BT",
                    value = "${health.tcpConnectedCount} / ${health.bluetoothConnectedCount}",
                    modifier = Modifier.weight(1f)
                )
            }
            Text(
                text = "Node ${uiState.localNode.deviceId} · IP ${health.localIpv4 ?: "—"} · ${health.lastWatchdogNote}",
                fontFamily = JetBrainsMonoFamily,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TelemetryMetricChip(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                fontFamily = JetBrainsMonoFamily,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun PacketWirePayloadCard(
    kind: PacketSampleKind,
    jsonPayload: String,
    verified: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer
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
                Text(
                    text = kind.label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (verified) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = "Serialization verification status",
                            tint = if (verified) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            },
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = if (verified) "JSON Round-Trip OK" else "Decode mismatch",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (verified) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            }
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 240.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = jsonPayload,
                    fontFamily = JetBrainsMonoFamily,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun LivePacketTrafficCard(
    traffic: List<PacketTrafficEntry>,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.testTag("live_packet_traffic_card"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "LIVE INCOMING PACKET STREAM (${traffic.size})",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (traffic.isEmpty()) {
                Text(
                    text = "No incoming ControlPackets received yet. Connect a peer or start HybridTransportService to inspect frames.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    traffic.forEach { entry ->
                        Text(
                            text = "${entry.summary}: ${entry.json}",
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
