package com.omni.bridge.ui.cast

import com.omni.bridge.R
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.cast.CastContentMode
import com.omni.bridge.cast.CastOperatingMode
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.cast.UniversalCastUiState

private enum class CastSubPage {
    MENU,
    BRIDGE_DIRECT,
    GOOGLE_CAST_SENDER,
    GOOGLE_CAST_RECEIVER
}

/**
 * Capability-aware Universal Cast & Wireless Desktop Card with Audio Cast, Screen Cast,
 * Camera & Mic Cast mode selection and 1-tap full-screen Cast Receiver launch.
 */
@Composable
fun UniversalCastStudioCard(
    castState: UniversalCastUiState,
    connectedPeers: List<PeerDeviceState>,
    onSelectProtocol: (CastProtocolType) -> Unit,
    onSelectContentMode: (CastContentMode) -> Unit = {},
    onToggleReceiverMode: (Boolean) -> Unit,
    onOpenCastReceiverFullScreen: () -> Unit = { onToggleReceiverMode(true) },
    onAttachReceiverSurface: (android.view.Surface?) -> Unit,
    onStartDiscovery: () -> Unit,
    onStartCastSender: (targetIp: String, enableDesktopMode: Boolean) -> Unit,
    onStartAudioCast: () -> Unit = {},
    onStartCameraMicCast: (targetIp: String) -> Unit = {},
    onStopCastSender: () -> Unit,
    onRequestPeerScreen: (targetIp: String) -> Unit = {},
    onRespondCastConsent: (sessionId: String, accepted: Boolean) -> Unit = { _, _ -> },
    onOpenRemoteScreenDialog: () -> Unit = {}
) {
    val defaultPeerIp = remember(connectedPeers, castState.discoveredSinks) {
        connectedPeers.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
            ?: castState.discoveredSinks.firstOrNull()?.ipAddress
            ?: ""
    }
    var targetIpInput by remember(defaultPeerIp) { mutableStateOf(defaultPeerIp) }
    var currentSubPage by remember { mutableStateOf(CastSubPage.MENU) }

    val isSenderActive = castState.mode == CastOperatingMode.SENDER_CAST ||
        castState.mode == CastOperatingMode.SENDER_MIRACAST ||
        castState.mode == CastOperatingMode.SENDER_VIRTUAL_DESKTOP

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
            // Header Row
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
                    if (currentSubPage != CastSubPage.MENU) {
                        IconButton(
                            onClick = { currentSubPage = CastSubPage.MENU },
                            modifier = Modifier.minimumInteractiveComponentSize()
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to Cast Menu"
                            )
                        }
                    } else {
                        Icon(
                            painter = if (castState.mode == CastOperatingMode.IDLE) {
                                painterResource(R.drawable.ic_cast)
                            } else {
                                painterResource(R.drawable.ic_cast_connected)
                            },
                            contentDescription = "Screen Cast",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    Text(
                        text = when (currentSubPage) {
                            CastSubPage.MENU -> "Universal Cast"
                            CastSubPage.BRIDGE_DIRECT -> "Bridge Peer Cast"
                            CastSubPage.GOOGLE_CAST_SENDER -> "Google Cast Sender"
                            CastSubPage.GOOGLE_CAST_RECEIVER -> "Cast Receiver"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (currentSubPage == CastSubPage.GOOGLE_CAST_SENDER) {
                    IconButton(
                        onClick = onStartDiscovery,
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Scan Cast Devices",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            // Crisp single-line Cast Content Mode selectors (Audio Cast | Screen Cast | Camera & Mic)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("cast_content_mode_row"),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CastContentMode.entries.forEach { mode ->
                    val shortLabel = when (mode) {
                        CastContentMode.AUDIO_CAST -> "Audio"
                        CastContentMode.SCREEN_CAST -> "Screen"
                        CastContentMode.CAMERA_MIC_CAST -> "Cam & Mic"
                    }
                    FilterChip(
                        selected = castState.selectedContentMode == mode,
                        onClick = { onSelectContentMode(mode) },
                        label = {
                            Text(
                                text = shortLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("cast_content_mode_${mode.name.lowercase()}")
                    )
                }
            }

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

            AnimatedContent(
                targetState = currentSubPage,
                label = "cast_subpage_transition"
            ) { page ->
                when (page) {
                    CastSubPage.MENU -> {
                        val hasDirectTarget = connectedPeers.isNotEmpty() || castState.discoveredSinks.isNotEmpty()
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            // Quick mode launch when Audio Cast is selected & target available
                            AnimatedVisibility(
                                visible = castState.selectedContentMode == CastContentMode.AUDIO_CAST && !isSenderActive && hasDirectTarget,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically()
                            ) {
                                Button(
                                    onClick = onStartAudioCast,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("start_audio_cast_button")
                                ) {
                                    Icon(painterResource(R.drawable.ic_graphic_eq), contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Start Audio Cast", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                }
                            }
                            if (castState.selectedContentMode == CastContentMode.CAMERA_MIC_CAST) {
                                com.omni.bridge.ui.desktop.SmartWebcamPreviewCard(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("cast_smart_webcam_preview_card")
                                )
                                AnimatedVisibility(
                                    visible = !isSenderActive && (connectedPeers.isNotEmpty() || targetIpInput.isNotBlank()),
                                    enter = fadeIn() + expandVertically(),
                                    exit = fadeOut() + shrinkVertically()
                                ) {
                                    Button(
                                        onClick = { onStartCameraMicCast(targetIpInput) },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(48.dp)
                                            .testTag("start_camera_mic_cast_button")
                                    ) {
                                        Icon(painterResource(R.drawable.ic_videocam), contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text("Start Camera & Mic Cast", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                    }
                                }
                            }

                            // 1. Bridge Direct Peer Cast (revealed when a peer is connected or cast is active)
                            AnimatedVisibility(
                                visible = connectedPeers.isNotEmpty() || isSenderActive,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically()
                            ) {
                                CastOptionRowCard(
                                    title = if (connectedPeers.isNotEmpty()) {
                                        "Cast to ${connectedPeers.first().deviceName}"
                                    } else {
                                        "Bridge Direct Cast"
                                    },
                                    icon = painterResource(R.drawable.ic_desktop_windows),
                                    badgeText = if (connectedPeers.isNotEmpty()) "Connected" else null,
                                    onClick = {
                                        onSelectProtocol(CastProtocolType.BRIDGE_DIRECT)
                                        currentSubPage = CastSubPage.BRIDGE_DIRECT
                                    },
                                    testTag = "cast_option_bridge_direct"
                                )
                            }

                            // 2. Google Cast Sender
                            CastOptionRowCard(
                                title = "Google Cast to TV",
                                icon = painterResource(R.drawable.ic_tv),
                                badgeText = if (castState.discoveredSinks.isNotEmpty()) {
                                    "${castState.discoveredSinks.size} Found"
                                } else null,
                                onClick = {
                                    onSelectProtocol(CastProtocolType.GOOGLE_CAST)
                                    onStartDiscovery()
                                    currentSubPage = CastSubPage.GOOGLE_CAST_SENDER
                                },
                                testTag = "cast_option_google_cast_sender"
                            )

                            // 3. Cast Receiver Settings
                            CastOptionRowCard(
                                title = "Cast Receiver Settings",
                                icon = painterResource(R.drawable.ic_cast_connected),
                                badgeText = if (castState.receiverEnabled) "Active" else null,
                                onClick = {
                                    onSelectProtocol(CastProtocolType.GOOGLE_CAST)
                                    currentSubPage = CastSubPage.GOOGLE_CAST_RECEIVER
                                },
                                testTag = "cast_option_google_cast_receiver"
                            )

                            // 4. Remote Screen Control & Browser WebClient (AnyScreen)
                            CastOptionRowCard(
                                title = "Remote Screen & AnyScreen",
                                icon = painterResource(R.drawable.ic_cast),
                                badgeText = null,
                                onClick = onOpenRemoteScreenDialog,
                                testTag = "cast_option_remote_screen_anyscreen"
                            )

                            // Prominent Full-Screen Cast Receiver Launch Button
                            FilledTonalButton(
                                onClick = onOpenCastReceiverFullScreen,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("open_cast_receiver_fullscreen_button")
                            ) {
                                Icon(painterResource(R.drawable.ic_fullscreen), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Open Cast Receiver",
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }

                    CastSubPage.BRIDGE_DIRECT -> {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (connectedPeers.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    connectedPeers.filter { !it.ipAddress.isNullOrBlank() }.forEach { peer ->
                                        AssistChip(
                                            onClick = { targetIpInput = peer.ipAddress.orEmpty() },
                                            label = {
                                                Text(
                                                    text = peer.deviceName,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        )
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = targetIpInput,
                                onValueChange = { targetIpInput = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("cast_target_ip_input"),
                                label = { Text("Peer IP Address") },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp)
                            )

                            if (!isSenderActive) {
                                when (castState.selectedContentMode) {
                                    CastContentMode.AUDIO_CAST -> {
                                        Button(
                                            onClick = onStartAudioCast,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(48.dp)
                                                .testTag("start_audio_cast_button"),
                                            shape = RoundedCornerShape(16.dp)
                                        ) {
                                            Icon(painterResource(R.drawable.ic_graphic_eq), contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Start Audio Cast", maxLines = 1, softWrap = false)
                                        }
                                    }
                                    CastContentMode.CAMERA_MIC_CAST -> {
                                        com.omni.bridge.ui.desktop.SmartWebcamPreviewCard(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("cast_direct_smart_webcam_preview_card")
                                        )
                                        Button(
                                            onClick = { onStartCameraMicCast(targetIpInput) },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(48.dp)
                                                .testTag("start_camera_mic_cast_button"),
                                            shape = RoundedCornerShape(16.dp)
                                        ) {
                                            Icon(painterResource(R.drawable.ic_videocam), contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Start Camera & Mic", maxLines = 1, softWrap = false)
                                        }
                                    }
                                    CastContentMode.SCREEN_CAST -> {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            FilledTonalButton(
                                                onClick = { onStartCastSender(targetIpInput, false) },
                                                contentPadding = PaddingValues(horizontal = 10.dp),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(48.dp)
                                                    .testTag("start_screen_cast_button"),
                                                shape = RoundedCornerShape(16.dp)
                                            ) {
                                                Icon(painterResource(R.drawable.ic_cast), contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text("Send My Screen", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                            }

                                            Button(
                                                onClick = { onStartCastSender(targetIpInput, true) },
                                                contentPadding = PaddingValues(horizontal = 10.dp),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(48.dp)
                                                    .testTag("start_desktop_cast_button"),
                                                shape = RoundedCornerShape(16.dp)
                                            ) {
                                                Icon(painterResource(R.drawable.ic_desktop_windows), contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text("PC 1080p", maxLines = 1, softWrap = false)
                                            }
                                        }

                                        AnimatedVisibility(
                                            visible = connectedPeers.isNotEmpty() || targetIpInput.isNotBlank(),
                                            enter = fadeIn() + expandVertically(),
                                            exit = fadeOut() + shrinkVertically()
                                        ) {
                                            FilledTonalButton(
                                                onClick = { onRequestPeerScreen(targetIpInput) },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(48.dp)
                                                    .testTag("request_peer_screen_button"),
                                                shape = RoundedCornerShape(16.dp)
                                            ) {
                                                Icon(painterResource(R.drawable.ic_tv), contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text("Request Peer Screen", maxLines = 1, softWrap = false)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    CastSubPage.GOOGLE_CAST_SENDER -> {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (castState.discoveredSinks.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    castState.discoveredSinks.take(4).forEach { sink ->
                                        Surface(
                                            shape = RoundedCornerShape(14.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(14.dp))
                                                .clickable { targetIpInput = sink.ipAddress }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Icon(painterResource(R.drawable.ic_tv), contentDescription = null, modifier = Modifier.size(18.dp))
                                                    Text(
                                                        text = sink.friendlyName,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                                Spacer(Modifier.width(8.dp))
                                                Text(
                                                    text = sink.ipAddress,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = targetIpInput,
                                onValueChange = { targetIpInput = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("cast_target_ip_input"),
                                label = { Text("Google Cast TV IP") },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp)
                            )

                            if (!isSenderActive) {
                                Button(
                                    onClick = {
                                        when (castState.selectedContentMode) {
                                            CastContentMode.AUDIO_CAST -> onStartAudioCast()
                                            CastContentMode.CAMERA_MIC_CAST -> onStartCameraMicCast(targetIpInput)
                                            CastContentMode.SCREEN_CAST -> onStartCastSender(targetIpInput, false)
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("start_screen_cast_button"),
                                    shape = RoundedCornerShape(16.dp)
                                ) {
                                    Icon(painterResource(R.drawable.ic_cast), contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = when (castState.selectedContentMode) {
                                            CastContentMode.AUDIO_CAST -> "Start Audio Cast"
                                            CastContentMode.CAMERA_MIC_CAST -> "Start Camera & Mic"
                                            CastContentMode.SCREEN_CAST -> "Start Google Cast"
                                        },
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }

                    CastSubPage.GOOGLE_CAST_RECEIVER -> {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                        text = "Cast Receiver Display",
                                        style = MaterialTheme.typography.titleSmall,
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

                            Button(
                                onClick = onOpenCastReceiverFullScreen,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("open_cast_receiver_fullscreen_button")
                            ) {
                                Icon(painterResource(R.drawable.ic_fullscreen), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Open Full-Screen Receiver", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }

                            if (castState.receiverEnabled) {
                                val semantic = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(190.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(semantic.overlayScrim),
                                    contentAlignment = Alignment.Center
                                ) {
                                    AndroidView(
                                        factory = { ctx ->
                                            SurfaceView(ctx).apply {
                                                holder.addCallback(object : SurfaceHolder.Callback {
                                                    override fun surfaceCreated(holder: SurfaceHolder) {
                                                        onAttachReceiverSurface(holder.surface)
                                                    }

                                                    override fun surfaceChanged(
                                                        holder: SurfaceHolder,
                                                        format: Int,
                                                        width: Int,
                                                        height: Int
                                                    ) {}

                                                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                                                        onAttachReceiverSurface(null)
                                                    }
                                                })
                                            }
                                        },
                                        modifier = Modifier.fillMaxSize()
                                    )

                                    if (castState.telemetry.framesReceived == 0L) {
                                        Surface(
                                            color = semantic.overlayScrim.copy(alpha = 0.65f),
                                            shape = RoundedCornerShape(999.dp)
                                        ) {
                                            Text(
                                                text = "Waiting for incoming stream...",
                                                color = semantic.overlayOnSurface,
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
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
    }

    castState.pendingConsent?.let { consent ->
        AlertDialog(
            onDismissRequest = { onRespondCastConsent(consent.sessionId, false) },
            title = {
                Text(
                    text = if (consent.isPullRequest) "Allow Screen View Request?" else "Accept Incoming Cast?",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${consent.peerName} (${consent.peerIp})")
                    Text(
                        text = "Protocol: ${consent.protocol.label}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (consent.peerCertFingerprint.isNotBlank()) {
                        Text(
                            text = "TLS FP: ${consent.peerCertFingerprint.take(16)}…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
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
private fun CastOptionRowCard(
    title: String,
    icon: Painter,
    badgeText: String?,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .testTag(testTag),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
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
                            painter = icon,
                            contentDescription = title,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (!badgeText.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
