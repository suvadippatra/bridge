package com.omni.bridge.ui.remote

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import android.app.Activity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.omni.bridge.RemoteEngineMode
import com.omni.bridge.cast.RemoteScreenHostUiState
import com.omni.bridge.cast.RemoteScreenViewerUiState
import com.omni.bridge.clipboard.QuickShareUrlQrGenerator
import com.omni.bridge.ui.MultiTouchTrackpadSurface
import org.json.JSONObject

/**
 * Full-screen Native Android-to-Android Remote Screen Viewer.
 * Renders peer H.264 stream on a [SurfaceView], maps taps/drags to normalized `[0..1]` commands,
 * and offers a collapsible minimalist floating control pill.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemoteScreenViewerScreen(
    viewerState: RemoteScreenViewerUiState,
    onAttachSurface: (android.view.Surface?) -> Unit,
    onTap: (Float, Float) -> Unit,
    onTouch: (String, Float, Float) -> Unit,
    onKey: (String) -> Unit,
    onSendText: (String) -> Unit,
    onRequestKeyframe: () -> Unit,
    onToggleMute: (Boolean) -> Unit = {},
    onClose: () -> Unit,
    onSendRemoteInputJson: (String) -> Unit = {},
    engineMode: RemoteEngineMode = RemoteEngineMode.OMNI_ANDROID_9_PLUS
) {
    val context = LocalContext.current
    var surfaceSize by remember { mutableStateOf(IntSize(1, 1)) }
    var lastDragX by remember { mutableFloatStateOf(0.5f) }
    var lastDragY by remember { mutableFloatStateOf(0.5f) }
    var showToolbar by remember { mutableStateOf(true) }
    var showKeyboardBar by remember { mutableStateOf(false) }
    var showTrackpadPanel by remember { mutableStateOf(false) }
    var textDraft by remember { mutableStateOf("") }

    BackHandler(onBack = onClose)

    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onAttachSurface(null)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .testTag("remote_screen_viewer_root")
    ) {
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            onAttachSurface(holder.surface)
                        }
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            onAttachSurface(null)
                        }
                    })
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { surfaceSize = it }
                .pointerInput(surfaceSize) {
                    detectTapGestures { offset ->
                        val w = surfaceSize.width.coerceAtLeast(1).toFloat()
                        val h = surfaceSize.height.coerceAtLeast(1).toFloat()
                        onTap((offset.x / w).coerceIn(0f, 1f), (offset.y / h).coerceIn(0f, 1f))
                    }
                }
                .pointerInput(surfaceSize) {
                    detectDragGestures(
                        onDragStart = { offset ->
                            val w = surfaceSize.width.coerceAtLeast(1).toFloat()
                            val h = surfaceSize.height.coerceAtLeast(1).toFloat()
                            lastDragX = (offset.x / w).coerceIn(0f, 1f)
                            lastDragY = (offset.y / h).coerceIn(0f, 1f)
                            onTouch("down", lastDragX, lastDragY)
                        },
                        onDragEnd = {
                            onTouch("up", lastDragX, lastDragY)
                        },
                        onDragCancel = {
                            onTouch("cancel", lastDragX, lastDragY)
                        },
                        onDrag = { change, _ ->
                            val w = surfaceSize.width.coerceAtLeast(1).toFloat()
                            val h = surfaceSize.height.coerceAtLeast(1).toFloat()
                            val pos = change.position
                            lastDragX = (pos.x / w).coerceIn(0f, 1f)
                            lastDragY = (pos.y / h).coerceIn(0f, 1f)
                            onTouch("move", lastDragX, lastDragY)
                        }
                    )
                }
                .testTag("remote_viewer_surface")
        )

        if (viewerState.isPrivacyPaused) {
            Surface(
                color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.92f),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("remote_viewer_privacy_overlay")
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_security),
                        contentDescription = "Privacy Paused",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(48.dp)
                    )
                    Text(
                        text = viewerState.privacyMessage.ifBlank { "Protected screen active on host" },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        // Top compact status pill
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(top = 8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(
                    text = viewerState.targetDeviceName.ifBlank { viewerState.targetHostIp },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = viewerState.statusMessage,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                IconButton(
                    onClick = { showToolbar = !showToolbar },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("remote_viewer_toggle_controls")
                ) {
                    Icon(painterResource(R.drawable.ic_tune), contentDescription = "Toggle Controls")
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("remote_viewer_close")
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Close Viewer")
                }
            }
        }

        // Bottom collapsible navigation & keyboard bar
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            AnimatedVisibility(visible = showTrackpadPanel) {
                MultiTouchTrackpadSurface(
                    engineMode = engineMode,
                    onSendRemoteInputJson = { jsonStr ->
                        onSendRemoteInputJson(jsonStr)
                        runCatching {
                            val obj = JSONObject(jsonStr)
                            when (obj.optString("type")) {
                                "key" -> onKey(obj.optString("key"))
                                "touch" -> onTouch(
                                    obj.optString("action", "up"),
                                    obj.optDouble("x", 0.5).toFloat(),
                                    obj.optDouble("y", 0.5).toFloat()
                                )
                            }
                        }
                    },
                    padHeight = 165.dp,
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .padding(bottom = 8.dp)
                        .testTag("remote_viewer_trackpad_panel")
                )
            }

            AnimatedVisibility(visible = showKeyboardBar) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(8.dp)
                    ) {
                        OutlinedTextField(
                            value = textDraft,
                            onValueChange = { textDraft = it },
                            placeholder = { Text("Type text") },
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("remote_viewer_text_input")
                        )
                        FilledTonalIconButton(
                            onClick = {
                                if (textDraft.isNotEmpty()) {
                                    onSendText(textDraft)
                                    textDraft = ""
                                }
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("remote_viewer_send_text")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send Text")
                        }
                    }
                }
            }

            AnimatedVisibility(visible = showToolbar) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        IconButton(
                            onClick = { onKey("back") },
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("remote_key_back")
                        ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }

                        IconButton(
                            onClick = { onKey("home") },
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("remote_key_home")
                        ) { Icon(Icons.Default.Home, contentDescription = "Home") }

                        IconButton(
                            onClick = { onKey("recents") },
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("remote_key_recents")
                        ) { Icon(painterResource(R.drawable.ic_view_carousel), contentDescription = "Recents") }

                        IconButton(
                            onClick = { onKey("notifications") },
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("remote_key_shade")
                        ) { Icon(Icons.Default.Notifications, contentDescription = "Notifications") }

                        IconButton(
                            onClick = { showTrackpadPanel = !showTrackpadPanel },
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("remote_key_trackpad")
                        ) { Icon(painterResource(R.drawable.ic_touch_app), contentDescription = "Toggle Trackpad") }

                        IconButton(
                            onClick = { showKeyboardBar = !showKeyboardBar },
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("remote_key_keyboard")
                        ) { Icon(painterResource(R.drawable.ic_keyboard), contentDescription = "Keyboard") }

                        IconButton(
                            onClick = { onToggleMute(!viewerState.isAudioMuted) },
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("remote_key_mute")
                        ) {
                            Icon(
                                painter = if (viewerState.isAudioMuted) {
                                    painterResource(R.drawable.ic_volume_off)
                                } else {
                                    painterResource(R.drawable.ic_volume_up)
                                },
                                contentDescription = if (viewerState.isAudioMuted) "Unmute Audio" else "Mute Audio"
                            )
                        }

                        IconButton(
                            onClick = { onKey("lock") },
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("remote_key_lock")
                        ) { Icon(Icons.Default.Lock, contentDescription = "Lock Host") }

                        IconButton(
                            onClick = onRequestKeyframe,
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("remote_key_refresh")
                        ) { Icon(Icons.Default.Refresh, contentDescription = "Refresh Frame") }
                    }
                }
            }
        }
    }
}

/**
 * Dialog displaying live AnyScreen Browser WebClient URL, 6-char pairing code, and QR code,
 * plus an inline connect form for Native Android-to-Android Remote Viewer.
 */
@Composable
fun RemoteHostAndConnectDialog(
    hostState: RemoteScreenHostUiState,
    defaultPeerIp: String,
    onStartHost: () -> Unit,
    onStopHost: () -> Unit,
    onConnectToPeer: (hostIp: String, pairingCode: String) -> Unit,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var peerIp by remember(defaultPeerIp) { mutableStateOf(defaultPeerIp) }
    var peerCode by remember { mutableStateOf("") }
    val qrBitmap = remember(hostState.webClientUrl) {
        if (hostState.isHosting && hostState.webClientUrl.isNotBlank()) {
            QuickShareUrlQrGenerator.generateUrlQrBitmap(hostState.webClientUrl, 360)
        } else null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remote Screen & AnyScreen") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (hostState.isHosting) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(12.dp)
                        ) {
                            Text(
                                text = hostState.pairingCode,
                                style = MaterialTheme.typography.headlineMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = hostState.webClientUrl,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                            if (qrBitmap != null) {
                                Image(
                                    bitmap = qrBitmap.asImageBitmap(),
                                    contentDescription = "AnyScreen WebClient QR Code",
                                    modifier = Modifier
                                        .size(164.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(
                                    onClick = {
                                        clipboard.setText(AnnotatedString(hostState.webClientUrl))
                                    },
                                    modifier = Modifier.testTag("remote_host_copy_url")
                                ) {
                                    Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.size(6.dp))
                                    Text("Copy URL")
                                }
                                OutlinedButton(
                                    onClick = onStopHost,
                                    modifier = Modifier.testTag("remote_host_stop")
                                ) {
                                    Icon(painterResource(R.drawable.ic_stop_circle), contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.size(6.dp))
                                    Text("Stop")
                                }
                            }
                            Text(
                                text = "${hostState.connectedClients} client(s) · ${hostState.resolutionLabel}",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                } else {
                    Button(
                        onClick = onStartHost,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("remote_host_start")
                    ) {
                        Text("Start Host (WebClient + Native)")
                    }
                }

                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Control Another Phone",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                OutlinedTextField(
                    value = peerIp,
                    onValueChange = { peerIp = it },
                    label = { Text("Peer IP") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("remote_connect_ip_input")
                )
                OutlinedTextField(
                    value = peerCode,
                    onValueChange = { peerCode = it.uppercase().take(8) },
                    label = { Text("6-Char Code") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("remote_connect_code_input")
                )
                Button(
                    onClick = { onConnectToPeer(peerIp.trim(), peerCode.trim()) },
                    enabled = peerIp.isNotBlank() && peerCode.length >= 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("remote_connect_launch")
                ) {
                    Text("Open Native Viewer")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
