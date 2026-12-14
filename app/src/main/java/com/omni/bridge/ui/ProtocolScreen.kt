package com.omni.bridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.R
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
    onSelectKind: (PacketSampleKind) -> Unit,
    onConnectByIp: ((String) -> Unit)? = null
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("protocol_inspector_section"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (onConnectByIp != null) {
            DeveloperConnectByIpCard(
                localIpv4 = uiState.transportHealth.localIpv4,
                onConnectByIp = onConnectByIp
            )
        }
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
private fun DeveloperConnectByIpCard(
    localIpv4: String?,
    onConnectByIp: (String) -> Unit
) {
    val context = LocalContext.current
    var manualIpInput by remember { mutableStateOf("") }
    val displayIp = localIpv4?.takeIf { it.isNotBlank() } ?: "Unavailable (connect to Wi-Fi)"

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dev_connect_by_ip_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "DIRECT IP CONNECTION (DEVELOPER TOOL)",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "This Device IPv4",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = displayIp,
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("dev_local_ipv4_text")
                        )
                    }
                    if (!localIpv4.isNullOrBlank()) {
                        FilledTonalButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("Bridge IPv4", localIpv4))
                                Toast.makeText(context, "Copied $localIpv4", Toast.LENGTH_SHORT).show()
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .height(40.dp)
                                .testTag("dev_copy_local_ip_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_content_copy),
                                contentDescription = "Copy Local IPv4",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Copy", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = manualIpInput,
                    onValueChange = { manualIpInput = it },
                    placeholder = { Text("Peer IPv4 (e.g. 192.168.1.42)") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("dev_manual_ip_input")
                )
                Button(
                    onClick = {
                        val ip = manualIpInput.trim()
                        if (ip.isNotEmpty()) {
                            onConnectByIp(ip)
                        }
                    },
                    enabled = manualIpInput.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("dev_manual_ip_connect_button")
                ) {
                    Text("Connect", maxLines = 1, softWrap = false)
                }
            }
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
