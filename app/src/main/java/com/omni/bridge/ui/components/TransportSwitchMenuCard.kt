package com.omni.bridge.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.TransportType
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors

/**
 * Minimalist Material 3 instant transport switcher card placed in the Menu / Settings page
 * and top-bar quick menu. Allows ANY connected device (Host or Receiver) to switch instantly
 * between high-speed Wi-Fi (Same-Wi-Fi LAN or Wi-Fi Direct) and low-power Bluetooth without
 * dropping the session, plus a 1-tap toggle for automatic Same-Wi-Fi switching.
 */
@Composable
fun TransportSwitchMenuCard(
    peers: List<PeerDeviceState>,
    activeTransport: TransportType,
    autoSwitchSameWifiEnabled: Boolean,
    onSwitchToWifi: (peerId: String?) -> Unit,
    onSwitchToBluetooth: (peerId: String?) -> Unit,
    onAutoSwitchSameWifiChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val primaryPeer = peers.firstOrNull()
    val effectiveTransport = primaryPeer?.activeTransport ?: activeTransport
    val isWifiActive = effectiveTransport == TransportType.LAN_MDNS ||
        effectiveTransport == TransportType.WIFI_DIRECT ||
        effectiveTransport == TransportType.HOTSPOT_AP ||
        !primaryPeer?.ipAddress.isNullOrBlank()
    val isBluetoothActive = !isWifiActive && (
        effectiveTransport == TransportType.BLUETOOTH_RFCOMM ||
            effectiveTransport == TransportType.BLE_GATT ||
            primaryPeer != null
        )

    val semanticColors = LocalBridgeSemanticColors.current
    val statusDotColor by animateColorAsState(
        targetValue = when {
            isWifiActive -> semanticColors.statusOnline
            isBluetoothActive -> semanticColors.statusBluetooth
            else -> MaterialTheme.colorScheme.outline
        },
        label = "transport_menu_status_dot"
    )
    val badgeLabel = when {
        effectiveTransport == TransportType.LAN_MDNS -> "Same Wi-Fi"
        effectiveTransport == TransportType.WIFI_DIRECT -> "Wi-Fi Direct"
        effectiveTransport == TransportType.HOTSPOT_AP -> "Hotspot"
        isWifiActive -> "Wi-Fi"
        isBluetoothActive -> "Bluetooth"
        else -> "Idle"
    }
    val peerDisplayName = primaryPeer?.let {
        it.customAliasName?.takeIf { alias -> alias.isNotBlank() } ?: it.deviceName
    }

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier
            .fillMaxWidth()
            .testTag("menu_transport_switch_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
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
                    Surface(
                        shape = CircleShape,
                        color = if (isWifiActive) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(
                                    if (isWifiActive) R.drawable.ic_wifi else R.drawable.ic_bluetooth
                                ),
                                contentDescription = badgeLabel,
                                tint = if (isWifiActive) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                },
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Text(
                        text = peerDisplayName ?: "Connection Mode",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (isWifiActive) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else if (isBluetoothActive) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier.testTag("menu_transport_live_badge")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusDotColor)
                        )
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (isWifiActive) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else if (isBluetoothActive) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            // Two-way high-contrast Material 3 switch controls (48dp touch targets)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val targetPeerId = primaryPeer?.deviceId
                if (isWifiActive) {
                    FilledTonalButton(
                        onClick = { onSwitchToWifi(targetPeerId) },
                        shape = RoundedCornerShape(999.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("menu_switch_to_wifi_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_wifi),
                            contentDescription = "Wi-Fi Active",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Wi-Fi Active",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Button(
                        onClick = { onSwitchToWifi(targetPeerId) },
                        enabled = primaryPeer != null,
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("menu_switch_to_wifi_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_wifi),
                            contentDescription = "Switch to Wi-Fi",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Switch to Wi-Fi",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                FilledTonalButton(
                    onClick = { onSwitchToBluetooth(targetPeerId) },
                    enabled = primaryPeer != null,
                    shape = RoundedCornerShape(999.dp),
                    colors = if (isBluetoothActive) {
                        ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    } else {
                        ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("menu_switch_to_bluetooth_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_bluetooth),
                        contentDescription = "Bluetooth",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (isBluetoothActive) "BT Active" else "Bluetooth",
                        fontWeight = if (isBluetoothActive) FontWeight.Bold else FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_autorenew),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Auto-Switch Same Wi-Fi",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(
                    checked = autoSwitchSameWifiEnabled,
                    onCheckedChange = onAutoSwitchSameWifiChange,
                    modifier = Modifier.testTag("menu_auto_switch_same_wifi_switch")
                )
            }
        }
    }
}
