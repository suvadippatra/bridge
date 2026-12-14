package com.omni.bridge.ui.cast

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.omni.bridge.cast.CastOperatingMode
import com.omni.bridge.cast.UniversalCastUiState
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors

/**
 * Dedicated OLED-friendly full-screen Cast Receiver display.
 * Binds a live [SurfaceView] directly to [com.omni.bridge.cast.UniversalCastEngine],
 * keeps the screen awake while receiving, and respects system status/navigation bar insets.
 */
@Composable
fun CastReceiverFullScreen(
    castState: UniversalCastUiState,
    isAudioReceiverActive: Boolean = false,
    isMuted: Boolean = false,
    onToggleMute: () -> Unit = {},
    onAttachReceiverSurface: (Surface?) -> Unit,
    onRespondCastConsent: (sessionId: String, accepted: Boolean) -> Unit = { _, _ -> },
    onClose: () -> Unit
) {
    val context = LocalContext.current
    var localMuted by remember(isMuted) { mutableStateOf(isMuted) }

    BackHandler(onBack = onClose)

    DisposableEffect(context) {
        val activity = context.findActivity()
        val window = activity?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onAttachReceiverSurface(null)
        }
    }

    val semantic = LocalBridgeSemanticColors.current
    val isAudioOnlyMode = castState.selectedContentMode == com.omni.bridge.cast.CastContentMode.AUDIO_CAST
    val isStreaming = castState.mode == CastOperatingMode.RECEIVER_STREAMING ||
        castState.telemetry.framesReceived > 0L ||
        (isAudioOnlyMode && isAudioReceiverActive)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(semantic.overlayScrim)
            .testTag("cast_receiver_full_screen")
    ) {
        if (!isAudioOnlyMode) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("cast_receiver_surface_view"),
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
                            ) {
                            }

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                onAttachReceiverSurface(null)
                            }
                        })
                    }
                }
            )
        }

        AnimatedVisibility(
            visible = isAudioOnlyMode || !isStreaming,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = semantic.overlaySurfaceHigh,
                    modifier = Modifier.size(72.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(
                                when (castState.selectedContentMode) {
                                    com.omni.bridge.cast.CastContentMode.AUDIO_CAST -> R.drawable.ic_graphic_eq
                                    com.omni.bridge.cast.CastContentMode.CAMERA_MIC_CAST -> R.drawable.ic_videocam
                                    com.omni.bridge.cast.CastContentMode.SCREEN_CAST -> R.drawable.ic_cast_connected
                                }
                            ),
                            contentDescription = "Receiver Ready",
                            tint = semantic.overlayAccent,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }
                Text(
                    text = castState.receiverDeviceName.ifBlank { "Cast Receiver" },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = semantic.overlayOnSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = semantic.overlayAccent
                    )
                    Text(
                        text = when (castState.selectedContentMode) {
                            com.omni.bridge.cast.CastContentMode.AUDIO_CAST ->
                                if (isAudioReceiverActive) "Listening for Audio" else "Waiting for Audio"
                            com.omni.bridge.cast.CastContentMode.CAMERA_MIC_CAST -> "Waiting for Cam & Mic"
                            com.omni.bridge.cast.CastContentMode.SCREEN_CAST -> "Waiting for Screen"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = semantic.overlayOnSurface.copy(alpha = 0.78f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Top floating control bar respecting status bar / landscape camera cutout
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = semantic.overlayScrim.copy(alpha = 0.68f),
                modifier = Modifier
                    .weight(1f, fill = false)
                    .testTag("cast_receiver_status_pill")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_cast_connected),
                        contentDescription = null,
                        tint = if (isStreaming) semantic.statusOnline else semantic.overlayAccent,
                        modifier = Modifier.size(16.dp)
                    )
                    val modeText = when (castState.selectedContentMode) {
                        com.omni.bridge.cast.CastContentMode.AUDIO_CAST -> "Audio"
                        com.omni.bridge.cast.CastContentMode.CAMERA_MIC_CAST -> "Cam & Mic"
                        com.omni.bridge.cast.CastContentMode.SCREEN_CAST -> "Screen"
                    }
                    Text(
                        text = if (isStreaming) "$modeText · Live" else "$modeText · Ready",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = semantic.overlayOnSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = semantic.overlayScrim.copy(alpha = 0.68f)
                ) {
                    IconButton(
                        onClick = {
                            localMuted = !localMuted
                            onToggleMute()
                        },
                        modifier = Modifier.testTag("cast_receiver_mute_button")
                    ) {
                        Icon(
                            painter = if (localMuted) {
                                painterResource(R.drawable.ic_volume_off)
                            } else {
                                painterResource(R.drawable.ic_volume_up)
                            },
                            contentDescription = if (localMuted) "Unmute Cast Audio" else "Mute Cast Audio",
                            tint = semantic.overlayOnSurface
                        )
                    }
                }

                Surface(
                    shape = CircleShape,
                    color = semantic.overlayScrim.copy(alpha = 0.68f)
                ) {
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.testTag("cast_receiver_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close Cast Receiver",
                            tint = semantic.overlayOnSurface
                        )
                    }
                }
            }
        }

        // Bottom inset spacer for gesture bar clarity
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
        )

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
                        modifier = Modifier.testTag("cast_consent_accept_button")
                    ) {
                        Text("Accept")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { onRespondCastConsent(consent.sessionId, false) },
                        modifier = Modifier.testTag("cast_consent_deny_button")
                    ) {
                        Text("Deny")
                    }
                }
            )
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
