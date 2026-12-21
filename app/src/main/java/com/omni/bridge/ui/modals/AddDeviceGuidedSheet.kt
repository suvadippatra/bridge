package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.rotate
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import kotlinx.coroutines.delay
import com.omni.bridge.BtDeviceClassIcon
import com.omni.bridge.ConnectAttemptState
import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.DiscoveredBtDevice
import com.omni.bridge.DiscoveredLanPeer
import com.omni.bridge.DiscoveryHealthStatus
import com.omni.bridge.PacketCodec
import com.omni.bridge.PeerAccessPermission
import com.omni.bridge.PeerAccessPermissions
import com.omni.bridge.PendingPairingSession
import com.omni.bridge.QrTransportMode
import com.omni.bridge.TopologyMode
import com.omni.bridge.WifiDirectPeerInfo
import com.omni.bridge.data.ConnectionPriority
import com.omni.bridge.ui.modals.ConnectAttemptProgressBanner
import com.omni.bridge.ui.modals.DiscoveryDiagnosticChips
import com.omni.bridge.ui.modals.PeerAccessToggleChips
import com.omni.bridge.ui.modals.RoleFilterStrip

/**
 * Compact active verification banner shown ONLY when a 6-digit pairing verification handshake
 * is actively waiting for confirmation (never shown when idle).
 */
@Composable
fun ConnectionLifecycleStatusBanner(
    lifecycleState: ConnectionLifecycleState,
    connectedCount: Int,
    pendingPairing: PendingPairingSession?,
    onOpenVerificationDialog: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (lifecycleState != ConnectionLifecycleState.VERIFYING || pendingPairing == null) {
        return
    }

    val badgeColor = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current.statusWarning
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("connection_lifecycle_status_banner"),
        shape = RoundedCornerShape(18.dp),
        color = badgeColor.copy(alpha = 0.14f)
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
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(badgeColor)
                )
                Text(
                    text = "Verify ${pendingPairing.peerDeviceName}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("connection_lifecycle_state_label")
                )
            }
            FilledTonalButton(
                onClick = onOpenVerificationDialog,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("open_verification_code_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    text = PacketCodec.formatSixDigitCode(pendingPairing.verificationCode),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

/**
 * Simplified 2-tab "Add a Device" Sheet:
 * - [Scan / Show QR] | [Nearby Devices]
 * - Expandable "Pro Tools -> Connect by IP" toggle for manual IP entry.
 */
@Composable
fun AddDeviceGuidedSheet(
    topologyMode: TopologyMode,
    lifecycleState: ConnectionLifecycleState,
    connectedCount: Int,
    pendingPairing: PendingPairingSession?,
    discoveredBtDevices: List<DiscoveredBtDevice>,
    discoveredLanPeers: List<DiscoveredLanPeer>,
    discoveredWifiDirectPeers: List<WifiDirectPeerInfo> = emptyList(),
    onSelectTopologyMode: (TopologyMode) -> Unit,
    onStartScan: () -> Unit = {},
    onStartBluetoothScan: () -> Unit = onStartScan,
    onStartWifiScan: () -> Unit = onStartScan,
    connectingPeerId: String? = null,
    onConnectBtPeer: (DiscoveredBtDevice) -> Unit,
    onConnectLanPeer: (DiscoveredLanPeer) -> Unit,
    onConnectWifiDirectPeer: (WifiDirectPeerInfo) -> Unit = {},
    onOpenQrModal: (QrTransportMode) -> Unit,
    onDismiss: () -> Unit,
    detectedAudioCandidates: List<com.omni.bridge.audioaccessory.BluetoothAudioCandidate> = emptyList(),
    isAudioScanning: Boolean = false,
    onStartAudioScan: () -> Unit = {},
    onAddAudioAccessory: (com.omni.bridge.audioaccessory.BluetoothAudioCandidate) -> Unit = {},
    connectionStatusNote: String = "",
    isBluetoothDiscoverable: Boolean = true,
    onRequestBtDiscoverable: () -> Unit = {},
    onConnectByIp: ((String) -> Unit)? = null,
    connectionPriority: ConnectionPriority = ConnectionPriority.WIFI_HOTSPOT_FIRST,
    onSelectConnectionPriority: (ConnectionPriority) -> Unit = {},
    onOpenTempConnect: (() -> Unit)? = null,
    showAllDiscoveryRoles: Boolean = true,
    discoveryHealth: DiscoveryHealthStatus = DiscoveryHealthStatus(),
    connectAttempt: ConnectAttemptState? = null,
    onToggleShowAllRoles: (Boolean) -> Unit = {},
    onRefreshDevices: (QrTransportMode?) -> Unit = { mode ->
        if (mode == QrTransportMode.BLUETOOTH) onStartBluetoothScan() else onStartWifiScan()
    },
    onCancelConnect: () -> Unit = {},
    onRetryConnect: (() -> Unit)? = null,
    onDismissConnectBanner: () -> Unit = {},
    defaultAccessPermissions: PeerAccessPermissions = PeerAccessPermissions(),
    onToggleDefaultAccess: (PeerAccessPermission, Boolean) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var activeTabIndex by remember { mutableStateOf(0) } // 0 = Scan / Show QR, 1 = Nearby Devices
    var selectedRole by remember(topologyMode) { mutableStateOf(topologyMode) }
    var selectedTransport by remember(connectionPriority) {
        mutableStateOf(
            if (connectionPriority == ConnectionPriority.BLUETOOTH_LOW_POWER) {
                QrTransportMode.BLUETOOTH
            } else {
                QrTransportMode.WIFI
            }
        )
    }
    var isAudioModeSelected by remember { mutableStateOf(false) }
    var promptedBtDiscoverable by remember { mutableStateOf(false) }
    var btPermissionHint by remember { mutableStateOf("") }
    var lastRefreshMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var manualRefreshing by remember { mutableStateOf(false) }
    var lastConnectAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(activeTabIndex) {
        while (activeTabIndex == 1) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    LaunchedEffect(manualRefreshing) {
        if (manualRefreshing) {
            delay(1_200L)
            manualRefreshing = false
        }
    }

    val requiredBtScanPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    fun hasBtDiscoveryPermissions(): Boolean {
        return requiredBtScanPermissions.all { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    val btPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results.values.all { it } || hasBtDiscoveryPermissions()
        if (granted) {
            btPermissionHint = ""
            onStartBluetoothScan()
        } else {
            btPermissionHint = "Bluetooth discovery permission is required to search Bluetooth devices."
        }
    }

    fun requestBluetoothScanWithPermission() {
        if (hasBtDiscoveryPermissions()) {
            btPermissionHint = ""
            onStartBluetoothScan()
        } else {
            btPermissionLauncher.launch(requiredBtScanPermissions)
        }
    }

    val isBluetoothAdapterEnabled = remember(context, activeTabIndex, selectedTransport, discoveredBtDevices.size) {
        runCatching {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            mgr?.adapter?.isEnabled == true
        }.getOrDefault(false)
    }

    androidx.compose.runtime.LaunchedEffect(selectedTransport, isBluetoothDiscoverable, activeTabIndex) {
        if (selectedTransport == QrTransportMode.BLUETOOTH &&
            !isBluetoothDiscoverable &&
            !promptedBtDiscoverable
        ) {
            promptedBtDiscoverable = true
            onRequestBtDiscoverable()
        }
    }

    val effectiveRole = selectedRole
    val targetOppositeRole = when (effectiveRole) {
        TopologyMode.HOST -> TopologyMode.RECEIVER
        TopologyMode.RECEIVER -> TopologyMode.HOST
        TopologyMode.SIMULTANEOUS -> TopologyMode.SIMULTANEOUS
    }

    fun matchesRoleFilter(peerRole: TopologyMode?): Boolean {
        if (showAllDiscoveryRoles || effectiveRole == TopologyMode.SIMULTANEOUS) return true
        return peerRole == null || peerRole == TopologyMode.SIMULTANEOUS || peerRole != effectiveRole
    }

    val eligibleBtPeers = remember(discoveredBtDevices) {
        discoveredBtDevices.filter { dev ->
            if (dev.deviceClass == BtDeviceClassIcon.AUDIO) return@filter false
            if (dev.connectionStatus == com.omni.bridge.BtConnectionStatus.CONNECTED) return@filter false
            dev.hasLiveRssi || dev.isBleVerifiedBridge || dev.supportsBridgeUuid
        }
    }
    val roleFilteredBtPeers = remember(eligibleBtPeers, effectiveRole, targetOppositeRole, showAllDiscoveryRoles) {
        eligibleBtPeers
            .filter { dev -> matchesRoleFilter(dev.advertisedRole) }
            .sortedWith(
                compareByDescending<com.omni.bridge.DiscoveredBtDevice> {
                    targetOppositeRole != TopologyMode.SIMULTANEOUS && it.advertisedRole == targetOppositeRole
                }.thenByDescending {
                    it.isBleVerifiedBridge || it.supportsBridgeUuid
                }.thenByDescending { it.rssi }
            )
    }

    val roleFilteredWifiPeers = remember(discoveredLanPeers, effectiveRole, targetOppositeRole, showAllDiscoveryRoles) {
        discoveredLanPeers
            .filter { peer -> matchesRoleFilter(peer.topologyMode) }
            .sortedWith(
                compareByDescending<com.omni.bridge.DiscoveredLanPeer> {
                    targetOppositeRole != TopologyMode.SIMULTANEOUS && it.topologyMode == targetOppositeRole
                }.thenBy { it.deviceName.lowercase() }
            )
    }

    val roleFilteredP2pPeers = remember(discoveredWifiDirectPeers, roleFilteredWifiPeers, effectiveRole, targetOppositeRole, showAllDiscoveryRoles) {
        val lanIds = roleFilteredWifiPeers.map { it.deviceId.lowercase() }.toSet()
        val lanNames = roleFilteredWifiPeers.map { it.deviceName.trim().lowercase() }.toSet()
        discoveredWifiDirectPeers
            .filter { p2p ->
                matchesRoleFilter(p2p.role) &&
                    (p2p.peerDeviceId.isBlank() || !lanIds.contains(p2p.peerDeviceId.lowercase())) &&
                    !lanNames.contains(p2p.deviceName.trim().lowercase())
            }
            .sortedWith(
                compareByDescending<com.omni.bridge.WifiDirectPeerInfo> {
                    targetOppositeRole != TopologyMode.SIMULTANEOUS && it.role == targetOppositeRole
                }.thenByDescending { it.isBridgeVerified }
                    .thenBy { it.deviceName.lowercase() }
            )
    }

    val hiddenBtCount = (eligibleBtPeers.size - roleFilteredBtPeers.size).coerceAtLeast(0)
    val hiddenWifiCount = (discoveredLanPeers.size - roleFilteredWifiPeers.size).coerceAtLeast(0)
    val hiddenP2pCount = (discoveredWifiDirectPeers.count { p2p -> !matchesRoleFilter(p2p.role) }).coerceAtLeast(0)
    val hiddenByRoleCount = if (selectedTransport == QrTransportMode.BLUETOOTH) hiddenBtCount else hiddenWifiCount + hiddenP2pCount

    fun triggerCleanRefresh() {
        manualRefreshing = true
        lastRefreshMs = System.currentTimeMillis()
        nowMs = lastRefreshMs
        when {
            isAudioModeSelected -> onStartAudioScan()
            selectedTransport == QrTransportMode.BLUETOOTH && !hasBtDiscoveryPermissions() ->
                btPermissionLauncher.launch(requiredBtScanPermissions)
            else -> onRefreshDevices(selectedTransport)
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("add_device_guided_sheet"),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Sheet Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_radar),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Add a Device",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val isScanningSpin = manualRefreshing || isAudioScanning || lifecycleState == ConnectionLifecycleState.SEARCHING
                    val spinTransition = rememberInfiniteTransition(label = "refresh_spin")
                    val refreshRotation by spinTransition.animateFloat(
                        initialValue = 0f,
                        targetValue = 360f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(durationMillis = 900, easing = LinearEasing),
                            repeatMode = RepeatMode.Restart
                        ),
                        label = "refresh_angle"
                    )
                    if (activeTabIndex == 1) {
                        val ageSec = ((nowMs - lastRefreshMs) / 1000L).coerceAtLeast(0L)
                        Text(
                            text = if (isScanningSpin) "Scanning" else if (ageSec < 3L) "Live" else "${ageSec}s ago",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.testTag("guided_freshness_label")
                        )
                        IconButton(
                            onClick = { triggerCleanRefresh() },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("guided_sheet_rescan_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Refresh nearby devices",
                                modifier = if (isScanningSpin) Modifier.rotate(refreshRotation) else Modifier
                            )
                        }
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("guided_sheet_close_button")
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Close Add a Device sheet")
                    }
                }
            }

            // 2 Clear Tabs: [Scan / Show QR] | [Nearby Devices]
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    GuidedTabPill(
                        title = "Scan / Show QR",
                        selected = activeTabIndex == 0,
                        onClick = { activeTabIndex = 0 },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("guided_tab_qr")
                    )
                    GuidedTabPill(
                        title = "Nearby Devices",
                        selected = activeTabIndex == 1,
                        onClick = {
                            activeTabIndex = 1
                            when {
                                isAudioModeSelected -> onStartAudioScan()
                                selectedTransport == QrTransportMode.WIFI -> onStartWifiScan()
                                else -> requestBluetoothScanWithPermission()
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("guided_tab_nearby")
                    )
                }
            }

            if (activeTabIndex == 0) {
                // TAB 1: Scan / Show QR
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ProgressiveSelectionTile(
                                title = "Both",
                                icon = painterResource(R.drawable.ic_hub),
                                selected = selectedRole == TopologyMode.SIMULTANEOUS,
                                onClick = {
                                    isAudioModeSelected = false
                                    selectedRole = TopologyMode.SIMULTANEOUS
                                    onSelectTopologyMode(TopologyMode.SIMULTANEOUS)
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("guided_role_both")
                            )
                            ProgressiveSelectionTile(
                                title = "Host",
                                icon = painterResource(R.drawable.ic_phone_android),
                                selected = selectedRole == TopologyMode.HOST,
                                onClick = {
                                    isAudioModeSelected = false
                                    selectedRole = TopologyMode.HOST
                                    onSelectTopologyMode(TopologyMode.HOST)
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("guided_role_host")
                            )
                            ProgressiveSelectionTile(
                                title = "Receiver",
                                icon = painterResource(R.drawable.ic_tablet_android),
                                selected = selectedRole == TopologyMode.RECEIVER,
                                onClick = {
                                    isAudioModeSelected = false
                                    selectedRole = TopologyMode.RECEIVER
                                    onSelectTopologyMode(TopologyMode.RECEIVER)
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("guided_role_receiver")
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            ProgressiveSelectionTile(
                                title = "Wi-Fi",
                                icon = painterResource(R.drawable.ic_wifi),
                                selected = selectedTransport == QrTransportMode.WIFI,
                                onClick = {
                                    isAudioModeSelected = false
                                    selectedTransport = QrTransportMode.WIFI
                                    onSelectConnectionPriority(ConnectionPriority.WIFI_HOTSPOT_FIRST)
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("guided_tab_wifi")
                            )
                            ProgressiveSelectionTile(
                                title = "Bluetooth",
                                icon = painterResource(R.drawable.ic_bluetooth),
                                selected = selectedTransport == QrTransportMode.BLUETOOTH,
                                onClick = {
                                    isAudioModeSelected = false
                                    selectedTransport = QrTransportMode.BLUETOOTH
                                    onSelectConnectionPriority(ConnectionPriority.BLUETOOTH_LOW_POWER)
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("guided_tab_bluetooth")
                            )
                        }

                        Button(
                            onClick = { onOpenQrModal(selectedTransport) },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag(
                                    if (selectedTransport == QrTransportMode.BLUETOOTH) {
                                        "guided_bt_qr_button"
                                    } else {
                                        "guided_wifi_qr_button"
                                    }
                                )
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_qr_code_scanner),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (effectiveRole == TopologyMode.RECEIVER) "Scan Host QR" else "Show Host QR",
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        if (selectedTransport == QrTransportMode.BLUETOOTH &&
                            !isBluetoothDiscoverable
                        ) {
                            FilledTonalButton(
                                onClick = onRequestBtDiscoverable,
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("guided_bt_make_visible_button")
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_bluetooth),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Make Bluetooth Visible",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            } else {
                // TAB 2: Nearby Devices
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            GuidedTabPill(
                                title = "Wi-Fi",
                                selected = !isAudioModeSelected && selectedTransport == QrTransportMode.WIFI,
                                onClick = {
                                    isAudioModeSelected = false
                                    selectedTransport = QrTransportMode.WIFI
                                    onSelectConnectionPriority(ConnectionPriority.WIFI_HOTSPOT_FIRST)
                                    onStartWifiScan()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("guided_tab_wifi")
                            )
                            GuidedTabPill(
                                title = "Bluetooth",
                                selected = !isAudioModeSelected && selectedTransport == QrTransportMode.BLUETOOTH,
                                onClick = {
                                    isAudioModeSelected = false
                                    selectedTransport = QrTransportMode.BLUETOOTH
                                    onSelectConnectionPriority(ConnectionPriority.BLUETOOTH_LOW_POWER)
                                    requestBluetoothScanWithPermission()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("guided_tab_bluetooth")
                            )
                            GuidedTabPill(
                                title = "BT Audio",
                                selected = isAudioModeSelected,
                                onClick = {
                                    isAudioModeSelected = true
                                    onStartAudioScan()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("guided_role_bt_audio")
                            )
                        }

                        if (!isAudioModeSelected) {
                            RoleFilterStrip(
                                currentMode = effectiveRole,
                                showAllRoles = showAllDiscoveryRoles,
                                hiddenByRoleCount = hiddenByRoleCount,
                                onSelectMode = { mode ->
                                    selectedRole = mode
                                    onSelectTopologyMode(mode)
                                },
                                onToggleShowAllRoles = onToggleShowAllRoles
                            )
                            DiscoveryDiagnosticChips(health = discoveryHealth)
                            PeerAccessToggleChips(
                                permissions = defaultAccessPermissions,
                                onToggle = onToggleDefaultAccess,
                                testTagPrefix = "nearby_default_access"
                            )
                            ConnectAttemptProgressBanner(
                                attempt = connectAttempt,
                                onCancel = onCancelConnect,
                                onRetry = onRetryConnect ?: lastConnectAction,
                                onDismiss = onDismissConnectBanner
                            )
                        }

                        if (isAudioModeSelected) {
                            if (isAudioScanning) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = "Scanning Bluetooth Audio...",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            if (detectedAudioCandidates.isEmpty()) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                                ) {
                                    Text(
                                        text = "No Bluetooth headphones, neckbands, or earbuds detected",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(14.dp)
                                    )
                                }
                            } else {
                                val displayCandidates = remember(detectedAudioCandidates) {
                                    detectedAudioCandidates.sortedWith(
                                        compareByDescending<com.omni.bridge.audioaccessory.BluetoothAudioCandidate> {
                                            it.isAudioConnected
                                        }.thenBy { it.name.lowercase() }
                                    )
                                }
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    displayCandidates.forEach { candidate ->
                                        Surface(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("guided_audio_candidate_${candidate.macAddress}"),
                                            shape = RoundedCornerShape(16.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHigh
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Icon(
                                                        painter = if (candidate.formFactor == com.omni.bridge.audioaccessory.AudioFormFactor.TWS_EARBUDS) {
                                                            painterResource(R.drawable.ic_earbuds)
                                                        } else {
                                                            painterResource(R.drawable.ic_headphones)
                                                        },
                                                        contentDescription = candidate.formFactor.label,
                                                        tint = MaterialTheme.colorScheme.primary
                                                    )
                                                    Text(
                                                        text = candidate.name,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                }
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Button(
                                                    onClick = {
                                                        onAddAudioAccessory(candidate)
                                                        onDismiss()
                                                    },
                                                    modifier = Modifier
                                                        .heightIn(min = 48.dp)
                                                        .testTag("guided_add_audio_${candidate.macAddress}"),
                                                    shape = RoundedCornerShape(999.dp)
                                                ) {
                                                    Text(
                                                        text = if (candidate.isAlreadyAdded) "Open" else "Connect",
                                                        maxLines = 1,
                                                        softWrap = false
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            val activeTransport = selectedTransport
                            val showLegacyNote = connectAttempt == null || connectAttempt.stage == com.omni.bridge.ConnectAttemptStage.IDLE
                            val lowerNote = connectionStatusNote.lowercase()
                            val isFailureNote = showLegacyNote && (lowerNote.contains("failed") ||
                                lowerNote.contains("not found") ||
                                lowerNote.contains("not visible") ||
                                lowerNote.contains("timed out") ||
                                lowerNote.contains("no address"))
                            val isActiveProgressNote = showLegacyNote && connectingPeerId != null && (
                                lowerNote.contains("connecting") ||
                                    lowerNote.contains("joining") ||
                                    lowerNote.contains("searching") ||
                                    lowerNote.contains("resolving")
                                )
                            if (isFailureNote || isActiveProgressNote) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (isFailureNote) {
                                        MaterialTheme.colorScheme.errorContainer
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("guided_connection_status_pill")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (!isFailureNote) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                strokeWidth = 2.dp,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer
                                            )
                                        }
                                        Text(
                                            text = connectionStatusNote,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (isFailureNote) {
                                                MaterialTheme.colorScheme.onErrorContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSecondaryContainer
                                            },
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }

                            if (activeTransport == QrTransportMode.BLUETOOTH) {
                                if (btPermissionHint.isNotBlank()) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(14.dp),
                                        color = MaterialTheme.colorScheme.errorContainer
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = btPermissionHint,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onErrorContainer,
                                                modifier = Modifier.weight(1f)
                                            )
                                            TextButton(
                                                onClick = { requestBluetoothScanWithPermission() },
                                                modifier = Modifier.heightIn(min = 48.dp)
                                            ) {
                                                Text("Allow")
                                            }
                                        }
                                    }
                                }
                                if (!isBluetoothDiscoverable) {
                                    FilledTonalButton(
                                        onClick = onRequestBtDiscoverable,
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 48.dp)
                                            .testTag("guided_nearby_bt_make_visible_button")
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_bluetooth),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Make Bluetooth Visible", maxLines = 1, softWrap = false)
                                    }
                                }
                                if (roleFilteredBtPeers.isEmpty()) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                                    ) {
                                        Text(
                                            text = if (showAllDiscoveryRoles || targetOppositeRole == TopologyMode.SIMULTANEOUS) {
                                                "Scanning Bluetooth nearby..."
                                            } else {
                                                "Scanning Bluetooth for ${targetOppositeRole.label}..."
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(16.dp)
                                        )
                                    }
                                } else {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        roleFilteredBtPeers.forEach { btPeer ->
                                            val isConnecting = btPeer.connectionStatus == com.omni.bridge.BtConnectionStatus.CONNECTING ||
                                                (connectingPeerId != null && (
                                                    connectingPeerId.equals(btPeer.macAddress, ignoreCase = true) ||
                                                        connectingPeerId == btPeer.peerDeviceId
                                                    ))
                                            val friendlyName = btPeer.name.trim()
                                                .takeIf { it.isNotEmpty() && !it.equals(btPeer.macAddress, ignoreCase = true) }
                                                ?: "Bluetooth Device"
                                            val roleBadge = when (btPeer.advertisedRole) {
                                                TopologyMode.HOST -> "Host"
                                                TopologyMode.RECEIVER -> "Receiver"
                                                else -> targetOppositeRole.label
                                            }
                                            Surface(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .testTag("guided_bt_peer_${btPeer.macAddress}"),
                                                shape = RoundedCornerShape(16.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerHigh
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                        modifier = Modifier.weight(1f)
                                                    ) {
                                                        Icon(
                                                            painter = if (btPeer.deviceClass == BtDeviceClassIcon.TABLET) {
                                                                painterResource(R.drawable.ic_tablet_android)
                                                            } else {
                                                                painterResource(R.drawable.ic_phone_android)
                                                            },
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary
                                                        )
                                                        Column(modifier = Modifier.weight(1f)) {
                                                            Text(
                                                                text = friendlyName,
                                                                style = MaterialTheme.typography.bodyMedium,
                                                                fontWeight = FontWeight.SemiBold,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                            val btSubtitle = when {
                                                                btPeer.hasLiveRssi && btPeer.btSignalPercent > 0 ->
                                                                    "$roleBadge · Signal ${btPeer.btSignalPercent}%"
                                                                btPeer.connectionStatus == com.omni.bridge.BtConnectionStatus.CONNECTED ->
                                                                    "$roleBadge · Connected"
                                                                else -> roleBadge
                                                            }
                                                            Text(
                                                                text = btSubtitle,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = MaterialTheme.colorScheme.primary,
                                                                maxLines = 1
                                                            )
                                                        }
                                                    }
                                                    Spacer(modifier = Modifier.width(8.dp))
                                                    Button(
                                                        onClick = {
                                                            lastConnectAction = { onConnectBtPeer(btPeer) }
                                                            onConnectBtPeer(btPeer)
                                                        },
                                                        enabled = !isConnecting,
                                                        modifier = Modifier
                                                            .heightIn(min = 48.dp)
                                                            .testTag("guided_connect_bt_${btPeer.macAddress}"),
                                                        shape = RoundedCornerShape(999.dp)
                                                    ) {
                                                        if (isConnecting) {
                                                            CircularProgressIndicator(
                                                                modifier = Modifier.size(14.dp),
                                                                strokeWidth = 2.dp
                                                            )
                                                            Spacer(modifier = Modifier.width(6.dp))
                                                            Text("Connecting...", maxLines = 1, softWrap = false)
                                                        } else {
                                                            Text("Connect", maxLines = 1, softWrap = false)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                if (roleFilteredWifiPeers.isEmpty() && roleFilteredP2pPeers.isEmpty()) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                                    ) {
                                        Text(
                                            text = "Scanning Wi-Fi & Wi-Fi Direct for ${targetOppositeRole.label} devices...",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(16.dp)
                                        )
                                    }
                                } else {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        roleFilteredWifiPeers.forEach { wifiPeer ->
                                            val isDirect = wifiPeer.host.startsWith("192.168.49.")
                                            val isHotspot = wifiPeer.host.startsWith("192.168.43.") || wifiPeer.host.startsWith("192.168.137.")
                                            val isConnecting = connectingPeerId != null && (
                                                connectingPeerId == wifiPeer.deviceId ||
                                                    connectingPeerId == wifiPeer.host
                                                )
                                            val friendlyName = wifiPeer.deviceName.trim()
                                                .takeIf { it.isNotEmpty() && !it.equals(wifiPeer.host, ignoreCase = true) }
                                                ?: "Wi-Fi Device"
                                            Surface(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .testTag("guided_wifi_peer_${wifiPeer.deviceId}"),
                                                shape = RoundedCornerShape(16.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerHigh
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                        modifier = Modifier.weight(1f)
                                                    ) {
                                                        Icon(
                                                            painter = painterResource(R.drawable.ic_wifi),
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary
                                                        )
                                                        Column(modifier = Modifier.weight(1f)) {
                                                            Text(
                                                                text = friendlyName,
                                                                style = MaterialTheme.typography.bodyMedium,
                                                                fontWeight = FontWeight.SemiBold,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                            val wifiRoleLabel = when (wifiPeer.topologyMode) {
                                                                TopologyMode.HOST -> "Host"
                                                                TopologyMode.RECEIVER -> "Receiver"
                                                                else -> targetOppositeRole.label
                                                            }
                                                            Text(
                                                                text = "$wifiRoleLabel · ${
                                                                    when {
                                                                        isDirect -> "Wi-Fi Direct"
                                                                        isHotspot -> "Hotspot"
                                                                        else -> "Same Wi-Fi"
                                                                    }
                                                                }",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = MaterialTheme.colorScheme.primary,
                                                                maxLines = 1
                                                            )
                                                        }
                                                    }
                                                    Spacer(modifier = Modifier.width(8.dp))
                                                    Button(
                                                        onClick = {
                                                            lastConnectAction = { onConnectLanPeer(wifiPeer) }
                                                            onConnectLanPeer(wifiPeer)
                                                        },
                                                        enabled = !isConnecting,
                                                        modifier = Modifier
                                                            .heightIn(min = 48.dp)
                                                            .testTag("guided_connect_wifi_${wifiPeer.deviceId}"),
                                                        shape = RoundedCornerShape(999.dp)
                                                    ) {
                                                        if (isConnecting) {
                                                            CircularProgressIndicator(
                                                                modifier = Modifier.size(14.dp),
                                                                strokeWidth = 2.dp
                                                            )
                                                            Spacer(modifier = Modifier.width(6.dp))
                                                            Text("Connecting...", maxLines = 1, softWrap = false)
                                                        } else {
                                                            Text("Connect", maxLines = 1, softWrap = false)
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        roleFilteredP2pPeers.forEach { p2pPeer ->
                                            val isConnecting = connectingPeerId != null && (
                                                connectingPeerId.equals(p2pPeer.deviceAddress, ignoreCase = true) ||
                                                    (p2pPeer.peerDeviceId.isNotBlank() && connectingPeerId == p2pPeer.peerDeviceId)
                                                )
                                            val friendlyName = p2pPeer.deviceName.trim()
                                                .takeIf { it.isNotEmpty() && !it.equals(p2pPeer.deviceAddress, ignoreCase = true) }
                                                ?: "Wi-Fi Direct Device"
                                            val p2pRoleLabel = when (p2pPeer.role) {
                                                TopologyMode.HOST -> "Host"
                                                TopologyMode.RECEIVER -> "Receiver"
                                                else -> targetOppositeRole.label
                                            }
                                            Surface(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .testTag("guided_p2p_peer_${p2pPeer.deviceAddress}"),
                                                shape = RoundedCornerShape(16.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerHigh
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                        modifier = Modifier.weight(1f)
                                                    ) {
                                                        Icon(
                                                            painter = painterResource(R.drawable.ic_wifi),
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary
                                                        )
                                                        Column(modifier = Modifier.weight(1f)) {
                                                            Text(
                                                                text = friendlyName,
                                                                style = MaterialTheme.typography.bodyMedium,
                                                                fontWeight = FontWeight.SemiBold,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                            Text(
                                                                text = "$p2pRoleLabel · Wi-Fi Direct",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = MaterialTheme.colorScheme.primary,
                                                                maxLines = 1
                                                            )
                                                        }
                                                    }
                                                    Spacer(modifier = Modifier.width(8.dp))
                                                    Button(
                                                        onClick = {
                                                            lastConnectAction = { onConnectWifiDirectPeer(p2pPeer) }
                                                            onConnectWifiDirectPeer(p2pPeer)
                                                        },
                                                        enabled = !isConnecting,
                                                        modifier = Modifier
                                                            .heightIn(min = 48.dp)
                                                            .testTag("guided_connect_p2p_${p2pPeer.deviceAddress}"),
                                                        shape = RoundedCornerShape(999.dp)
                                                    ) {
                                                        if (isConnecting) {
                                                            CircularProgressIndicator(
                                                                modifier = Modifier.size(14.dp),
                                                                strokeWidth = 2.dp
                                                            )
                                                            Spacer(modifier = Modifier.width(6.dp))
                                                            Text("Connecting...", maxLines = 1, softWrap = false)
                                                        } else {
                                                            Text("Connect", maxLines = 1, softWrap = false)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                // Optional subtle Bluetooth peer suggestion ONLY when Bluetooth is already ON
                                val suggestedBtPeer = remember(isBluetoothAdapterEnabled, roleFilteredBtPeers, targetOppositeRole) {
                                    if (!isBluetoothAdapterEnabled) null
                                    else roleFilteredBtPeers.firstOrNull {
                                        it.advertisedRole == targetOppositeRole ||
                                            (it.advertisedRole == null && (it.isBleVerifiedBridge || it.supportsBridgeUuid))
                                    }
                                }
                                if (suggestedBtPeer != null) {
                                    val btSuggestedRole = suggestedBtPeer.advertisedRole?.label ?: targetOppositeRole.label
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("guided_wifi_bt_suggestion")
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
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_bluetooth),
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Text(
                                                    text = "Bluetooth available: ${suggestedBtPeer.name} ($btSuggestedRole)",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            TextButton(
                                                onClick = {
                                                    lastConnectAction = { onConnectBtPeer(suggestedBtPeer) }
                                                    onConnectBtPeer(suggestedBtPeer)
                                                },
                                                modifier = Modifier.heightIn(min = 48.dp)
                                            ) {
                                                Text("Connect", maxLines = 1, softWrap = false)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (onOpenTempConnect != null) {
                FilledTonalButton(
                    onClick = {
                        onDismiss()
                        onOpenTempConnect()
                    },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("guided_temp_connect_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_graphic_eq),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Temp Connect · Studio & Quick Share",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun GuidedTabPill(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        modifier = modifier.heightIn(min = 48.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun ProgressiveSelectionTile(
    title: String,
    icon: Painter,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .height(54.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                painter = icon,
                contentDescription = title,
                tint = if (selected) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1
            )
        }
    }
}

/**
 * Mutual 6-Digit Verification Code Dialog shown on both devices during first-time pairing.
 */
@Composable
fun PairingVerificationDialog(
    session: PendingPairingSession,
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDecline,
        modifier = Modifier
            .widthIn(max = 420.dp)
            .testTag("pairing_verification_dialog"),
        icon = {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = "Verify 6-Digit Pairing Code",
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(
                text = if (session.isIncoming) {
                    "Connect with ${session.peerDeviceName}?"
                } else {
                    "Verify Code on ${session.peerDeviceName}"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.testTag("pairing_verification_code_box")
                ) {
                    Text(
                        text = PacketCodec.formatSixDigitCode(session.verificationCode),
                        style = MaterialTheme.typography.headlineMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                    )
                }
                Text(
                    text = "${session.peerRole.label} • ${session.transport.name.replace('_', ' ')}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onAccept,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("pairing_accept_button")
            ) {
                Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Accept & Connect")
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDecline,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("pairing_decline_button")
            ) {
                Text("Decline")
            }
        }
    )
}
