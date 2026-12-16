package com.omni.bridge.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.omni.bridge.R
import com.omni.bridge.TransportType

/**
 * Compact Radio Lease status indicator pill for Desktop/Tablet headers and Device headers.
 * Shows the active physical link (`Wi-Fi`, `Wi-Fi Direct`, `Bluetooth`, or `Standby`) and
 * reveals active transport & lease details on tap.
 */
@Composable
fun RadioLeaseStatusPill(
    activeTransport: TransportType,
    activePeerCount: Int,
    activeLeaseSummary: String? = null,
    modifier: Modifier = Modifier
) {
    var showDetailDialog by remember { mutableStateOf(false) }

    val (label, iconRes, containerColor, contentColor) = when {
        activePeerCount == 0 || activeTransport == TransportType.NONE -> Quadruple(
            "Standby",
            R.drawable.ic_hub,
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
        activeTransport == TransportType.LAN_MDNS -> Quadruple(
            "Wi-Fi LAN",
            R.drawable.ic_wifi,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        activeTransport == TransportType.WIFI_DIRECT || activeTransport == TransportType.HOTSPOT_AP -> Quadruple(
            if (activeTransport == TransportType.HOTSPOT_AP) "Hotspot" else "Wi-Fi Direct",
            R.drawable.ic_wifi_tethering,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        activeTransport == TransportType.BLUETOOTH_RFCOMM || activeTransport == TransportType.BLE_GATT -> Quadruple(
            "Bluetooth",
            R.drawable.ic_bluetooth_audio,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        else -> Quadruple(
            activeTransport.name.replace('_', ' '),
            R.drawable.ic_hub,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
    }

    Surface(
        onClick = { showDetailDialog = true },
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        modifier = modifier.testTag("radio_lease_status_pill")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = "Active radio transport",
                tint = contentColor,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    if (showDetailDialog) {
        AlertDialog(
            onDismissRequest = { showDetailDialog = false },
            title = { Text("Radio Link & Leases", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = buildString {
                        append("Transport: ").append(label)
                        append("\nConnected Devices: ").append(activePeerCount)
                        if (!activeLeaseSummary.isNullOrBlank()) {
                            append("\nActive Leases: ").append(activeLeaseSummary)
                        } else {
                            append("\nRadio Coordinator: Automatic Wi-Fi / BT sharing active")
                        }
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { showDetailDialog = false },
                    modifier = Modifier.testTag("radio_lease_dialog_close")
                ) {
                    Text("Close")
                }
            }
        )
    }
}

private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
