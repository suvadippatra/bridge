package com.omni.bridge.ui.cast

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.omni.bridge.cast.CastContentMode
import com.omni.bridge.cast.CastOperatingMode
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.cast.DiscoveredCastSink
import com.omni.bridge.cast.UniversalCastUiState

private enum class CastCardView {
    MAIN,
    SETTINGS
}

/**
 * Minimalist Cast Panel:
 * - Single header ("Cast") + Settings gear + optional Close button
 * - Mode selector: Screen | Audio | Cam & Mic
 * - Two clear choices: Cast Device (shows real available receivers) or Receive Device (full-screen minimal receiver)
 * - Advanced / ADB-assisted desktop & remote screen tools are hidden inside Cast Settings and shown ONLY when
 *   Developer Diagnostics is enabled in app Settings.
 */
@Composable
fun UniversalCastStudioCard(
    castState: UniversalCastUiState,
    connectedPeers: List<PeerDeviceState>,
    developerDiagnosticsEnabled: Boolean = false,
    isTempBroadcasting: Boolean = false,
    onSelectProtocol: (CastProtocolType) -> Unit,
    onSelectContentMode: (CastContentMode) -> Unit = {},
    onToggleReceiverMode: (Boolean) -> Unit,
    onOpenCastReceiverFullScreen: () -> Unit = { onToggleReceiverMode(true) },
    @Suppress("UNUSED_PARAMETER")
    onAttachReceiverSurface: (android.view.Surface?) -> Unit = {},
    onStartDiscovery: () -> Unit,
    onStartCastSender: (targetIp: String, enableDesktopMode: Boolean) -> Unit,
    onStartAudioCast: () -> Unit = {},
    onStartCameraMicCast: (targetIp: String) -> Unit = {},
    onStopCastSender: () -> Unit,
    @Suppress("UNUSED_PARAMETER")
    onRequestPeerScreen: (targetIp: String) -> Unit = {},
    onRespondCastConsent: (sessionId: String, accepted: Boolean) -> Unit = { _, _ -> },
    onOpenRemoteScreenDialog: () -> Unit = {},
    onClose: (() -> Unit)? = null
) {
    var currentView by remember { mutableStateOf(CastCardView.MAIN) }
    var castModeSelected by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        onStartDiscovery()
    }

    val isSenderActive = castState.mode == CastOperatingMode.SENDER_CAST ||
        castState.mode == CastOperatingMode.SENDER_MIRACAST ||
        castState.mode == CastOperatingMode.SENDER_VIRTUAL_DESKTOP

    // Deduplicated real receivers: connected Wi-Fi Bridge peers first, then real mDNS receivers.
    val availableReceivers = remember(connectedPeers, castState.discoveredSinks) {
        val byIp = LinkedHashMap<String, DiscoveredCastSink>()
        connectedPeers.forEach { peer ->
            val ip = peer.ipAddress?.trim().orEmpty()
            if (ip.isNotBlank() && !ip.startsWith("127.")) {
                val displayName = peer.customAliasName?.takeIf { it.isNotBlank() } ?: peer.deviceName
                byIp[ip] = DiscoveredCastSink(
                    id = "peer-$ip",
                    friendlyName = displayName,
                    ipAddress = ip,
                    controlPort = 8009,
                    rtpPort = 23456,
                    protocol = CastProtocolType.BRIDGE_DIRECT,
                    supportsDesktopMode = true
                )
            }
        }
        castState.discoveredSinks.forEach { sink ->
            val ip = sink.ipAddress.trim()
            if (ip.isNotBlank() && !ip.startsWith("127.") && !byIp.containsKey(ip)) {
                byIp[ip] = sink
            }
        }
        byIp.values.toList()
    }

    val primaryTargetIp = availableReceivers.firstOrNull()?.ipAddress.orEmpty()

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("universal_cast_studio_card"),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Single clean header row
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
                    if (currentView == CastCardView.SETTINGS) {
                        IconButton(
                            onClick = { currentView = CastCardView.MAIN },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("cast_settings_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back"
                            )
                        }
                    } else {
                        Icon(
                            painter = if (castState.mode == CastOperatingMode.IDLE) {
                                painterResource(R.drawable.ic_cast)
                            } else {
                                painterResource(R.drawable.ic_cast_connected)
                            },
                            contentDescription = "Cast",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    Text(
                        text = if (currentView == CastCardView.SETTINGS) "Cast Settings" else "Cast",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (currentView == CastCardView.MAIN) {
                        IconButton(
                            onClick = { currentView = CastCardView.SETTINGS },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("cast_settings_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = "Cast Settings"
                            )
                        }
                    }
                    if (onClose != null) {
                        IconButton(
                            onClick = onClose,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("cast_close_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close Cast"
                            )
                        }
                    }
                }
            }

            AnimatedContent(
                targetState = currentView,
                label = "cast_view_transition"
            ) { view ->
                when (view) {
                    CastCardView.MAIN -> {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            // Content Mode Row: Screen | Audio | Cam & Mic
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("cast_content_mode_row"),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf(
                                    CastContentMode.SCREEN_CAST to "Screen",
                                    CastContentMode.AUDIO_CAST to "Audio",
                                    CastContentMode.CAMERA_MIC_CAST to "Cam & Mic"
                                ).forEach { (mode, label) ->
                                    FilterChip(
                                        selected = castState.selectedContentMode == mode,
                                        onClick = { onSelectContentMode(mode) },
                                        label = {
                                            Box(
                                                modifier = Modifier.fillMaxWidth(),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = label,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        },
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                            .testTag("cast_content_mode_${mode.name.lowercase()}")
                                    )
                                }
                            }

                            // Active Stop Casting Button
                            AnimatedVisibility(
                                visible = isSenderActive,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically()
                            ) {
                                Button(
                                    onClick = onStopCastSender,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("stop_cast_sender_button"),
                                    shape = RoundedCornerShape(16.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_stop_circle),
                                        contentDescription = "Stop Cast",
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("Stop Casting", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                }
                            }

                            // Two simple primary actions: Cast Device | Receive Device
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                if (castModeSelected) {
                                    Button(
                                        onClick = {
                                            castModeSelected = true
                                            onStartDiscovery()
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("cast_mode_send_button")
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_cast),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = "Cast Device",
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                } else {
                                    FilledTonalButton(
                                        onClick = {
                                            castModeSelected = true
                                            onStartDiscovery()
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("cast_mode_send_button")
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_cast),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = "Cast Device",
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                FilledTonalButton(
                                    onClick = {
                                        castModeSelected = false
                                        onToggleReceiverMode(true)
                                        onOpenCastReceiverFullScreen()
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("open_cast_receiver_fullscreen_button")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_fullscreen),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = "Receive Device",
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            // Optional webcam preview when Cam & Mic is selected
                            if (castState.selectedContentMode == CastContentMode.CAMERA_MIC_CAST) {
                                com.omni.bridge.ui.desktop.SmartWebcamPreviewCard(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("cast_smart_webcam_preview_card")
                                )
                            }

                            // Direct 1-tap Broadcast Audio button when Audio mode is selected & peers or Temp Broadcast active
                            if (castState.selectedContentMode == CastContentMode.AUDIO_CAST && !isSenderActive && (connectedPeers.isNotEmpty() || isTempBroadcasting)) {
                                Button(
                                    onClick = onStartAudioCast,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("start_audio_cast_button")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_graphic_eq),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "Broadcast Audio",
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }

                            // Available Receivers List
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Available Receivers",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                IconButton(
                                    onClick = onStartDiscovery,
                                    modifier = Modifier
                                        .size(40.dp)
                                        .testTag("cast_refresh_receivers_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = "Refresh Receivers",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            if (availableReceivers.isEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "No receivers found on Wi-Fi",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        TextButton(onClick = onStartDiscovery) {
                                            Text("Scan", maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    availableReceivers.take(6).forEach { sink ->
                                        CastReceiverRowItem(
                                            sink = sink,
                                            onClick = {
                                                onSelectProtocol(sink.protocol)
                                                when (castState.selectedContentMode) {
                                                    CastContentMode.AUDIO_CAST -> onStartAudioCast()
                                                    CastContentMode.CAMERA_MIC_CAST -> onStartCameraMicCast(sink.ipAddress)
                                                    CastContentMode.SCREEN_CAST -> onStartCastSender(sink.ipAddress, false)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    CastCardView.SETTINGS -> {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                text = "Protocol",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf(
                                    CastProtocolType.BRIDGE_DIRECT to "Bridge",
                                    CastProtocolType.GOOGLE_CAST to "Google Cast",
                                    CastProtocolType.MIRACAST_WFD to "Miracast"
                                ).forEach { (proto, label) ->
                                    FilterChip(
                                        selected = castState.selectedProtocol == proto,
                                        onClick = { onSelectProtocol(proto) },
                                        label = {
                                            Box(
                                                modifier = Modifier.fillMaxWidth(),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = label,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        },
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                            .testTag("cast_protocol_${proto.name.lowercase()}")
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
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
                                        text = "Discoverable as Receiver",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Switch(
                                        checked = castState.receiverEnabled,
                                        onCheckedChange = onToggleReceiverMode,
                                        modifier = Modifier.testTag("cast_receiver_mode_switch")
                                    )
                                }
                            }

                            // Developer-only ADB / Desktop & Remote Screen tools (hidden unless enabled in Settings)
                            if (developerDiagnosticsEnabled) {
                                Text(
                                    text = "Developer Tools",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(
                                    onClick = {
                                        if (primaryTargetIp.isNotBlank()) {
                                            onStartCastSender(primaryTargetIp, true)
                                        }
                                    },
                                    enabled = primaryTargetIp.isNotBlank(),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("start_desktop_cast_button")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_desktop_windows),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("PC 1080p Wireless Desktop", maxLines = 1, softWrap = false)
                                }
                                OutlinedButton(
                                    onClick = onOpenRemoteScreenDialog,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("cast_option_remote_screen_anyscreen")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_cast),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("Remote Screen & AnyScreen", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    castState.pendingConsent?.let { consent ->
        AlertDialog(
            onDismissRequest = { onRespondCastConsent(consent.sessionId, false) },
            title = {
                Text(
                    text = if (consent.isPullRequest) "Allow Screen View?" else "Accept Incoming Cast?",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text("${consent.peerName} (${consent.peerIp})")
            },
            confirmButton = {
                Button(
                    onClick = { onRespondCastConsent(consent.sessionId, true) },
                    modifier = Modifier.testTag("cast_studio_consent_accept_button")
                ) {
                    Text("Accept")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { onRespondCastConsent(consent.sessionId, false) },
                    modifier = Modifier.testTag("cast_studio_consent_deny_button")
                ) {
                    Text("Deny")
                }
            }
        )
    }
}

@Composable
private fun CastReceiverRowItem(
    sink: DiscoveredCastSink,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .testTag("cast_receiver_item_${sink.id}"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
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
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(36.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(
                                if (sink.protocol == CastProtocolType.BRIDGE_DIRECT) R.drawable.ic_devices else R.drawable.ic_tv
                            ),
                            contentDescription = sink.friendlyName,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Text(
                    text = sink.friendlyName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = "Cast to ${sink.friendlyName}",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
