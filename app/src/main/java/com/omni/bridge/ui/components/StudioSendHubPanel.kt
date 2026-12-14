package com.omni.bridge.ui.components

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.AudioEngineState
import com.omni.bridge.AudioShareMode
import com.omni.bridge.R
import com.omni.bridge.transport.TempBroadcastKind
import com.omni.bridge.transport.TempNearbyUiState

private data class StudioSendActionTile(
    val id: String,
    val label: String,
    val iconPainter: Painter,
    val isActive: Boolean,
    val onClick: () -> Unit
)

/**
 * Minimalist responsive Studio Send Hub panel.
 * Features a 2-column grid on phones and 3-column grid on tablets/desktops, inline
 * Bluetooth Speaker Mode (Android 8–16) / System Audio selector, Nearby Open vs Paired
 * visibility toggle, optional passcode lock, and a pinned live broadcast banner.
 */
@Composable
fun StudioSendHubPanel(
    audioState: AudioEngineState,
    tempNearbyState: TempNearbyUiState,
    isCastSending: Boolean,
    onSelectAudioShareMode: (AudioShareMode) -> Unit,
    onStartScreenCast: () -> Unit,
    onStartAudioShare: (nearbyOpen: Boolean, passcode: String) -> Unit,
    onStartSyncPlay: (nearbyOpen: Boolean, passcode: String) -> Unit,
    onStartStudioGroup: (nearbyOpen: Boolean, passcode: String) -> Unit,
    onStartQuickShare: () -> Unit,
    onToggleLiveMic: () -> Unit,
    onStopActiveBroadcast: () -> Unit,
    modifier: Modifier = Modifier
) {
    var broadcastToNearbyOpen by remember { mutableStateOf(true) }
    var usePasscodeLock by remember { mutableStateOf(false) }
    var passcodeDraft by remember { mutableStateOf("") }

    val activePasscode = if (usePasscodeLock) passcodeDraft.trim() else ""
    val isAnyLiveBroadcast = tempNearbyState.isBroadcasting ||
        audioState.isCapturing ||
        audioState.isBluetoothSpeakerModeActive ||
        audioState.isLiveMicCapturing ||
        isCastSending

    val liveTitle = when {
        audioState.isBluetoothSpeakerModeActive -> "Bluetooth Speaker"
        audioState.isLiveMicCapturing -> "Live Mic"
        audioState.isCapturing -> "Audio Cast"
        isCastSending -> "Screen Cast"
        tempNearbyState.isBroadcasting -> tempNearbyState.broadcastTitle.ifBlank { tempNearbyState.broadcastKind.label }
        else -> ""
    }

    val tiles = listOf(
        StudioSendActionTile(
            id = "screen_cast",
            label = "Screen Cast",
            iconPainter = painterResource(R.drawable.ic_cast),
            isActive = isCastSending || (tempNearbyState.isBroadcasting && tempNearbyState.broadcastKind == TempBroadcastKind.CAST_STREAM),
            onClick = onStartScreenCast
        ),
        StudioSendActionTile(
            id = "audio_cast",
            label = if (audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER) "BT Speaker" else "Audio Cast",
            iconPainter = if (audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER) {
                painterResource(R.drawable.ic_bluetooth_audio)
            } else {
                painterResource(R.drawable.ic_speaker_group)
            },
            isActive = audioState.isBluetoothSpeakerModeActive || (audioState.isCapturing && !audioState.isLiveMicCapturing),
            onClick = { onStartAudioShare(broadcastToNearbyOpen, activePasscode) }
        ),
        StudioSendActionTile(
            id = "sync_play",
            label = "Sync Play",
            iconPainter = rememberVectorPainter(Icons.Default.PlayArrow),
            isActive = audioState.isPlayingLocalMedia || (tempNearbyState.isBroadcasting && tempNearbyState.broadcastKind == TempBroadcastKind.SYNC_PLAY),
            onClick = { onStartSyncPlay(broadcastToNearbyOpen, activePasscode) }
        ),
        StudioSendActionTile(
            id = "studio_group",
            label = "Studio Group",
            iconPainter = painterResource(R.drawable.ic_hub),
            isActive = !audioState.activeGroupId.isNullOrBlank() || (tempNearbyState.isBroadcasting && tempNearbyState.broadcastKind == TempBroadcastKind.STUDIO_GROUP),
            onClick = { onStartStudioGroup(broadcastToNearbyOpen, activePasscode) }
        ),
        StudioSendActionTile(
            id = "quick_share",
            label = "Quick Share",
            iconPainter = rememberVectorPainter(Icons.Default.Share),
            isActive = tempNearbyState.isBroadcasting && tempNearbyState.broadcastKind == TempBroadcastKind.QUICK_SHARE,
            onClick = onStartQuickShare
        ),
        StudioSendActionTile(
            id = "live_mic",
            label = "Live Mic",
            iconPainter = painterResource(R.drawable.ic_mic),
            isActive = audioState.isLiveMicCapturing,
            onClick = onToggleLiveMic
        )
    )

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag("studio_send_hub_panel")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Pinned Live Broadcast Banner
            AnimatedVisibility(visible = isAnyLiveBroadcast) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("studio_send_live_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(10.dp)
                            ) {}
                            Text(
                                text = "LIVE · $liveTitle",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val listeners = maxOf(
                                tempNearbyState.connectedGuestCount,
                                audioState.joinedGroupMemberIds.size
                            )
                            if (listeners > 0) {
                                Text(
                                    text = "· $listeners",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                        FilledTonalButton(
                            onClick = onStopActiveBroadcast,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("studio_send_stop_live_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_stop),
                                contentDescription = "Stop broadcast",
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Stop")
                        }
                    }
                }
            }

            // 2. Audio Share Mode Selector (System Audio on Android 10+ | Bluetooth Speaker on Android 8-16)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_audio_share_mode_row"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val systemAudioSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                FilterChip(
                    selected = audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER,
                    onClick = { onSelectAudioShareMode(AudioShareMode.BLUETOOTH_SPEAKER) },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_bluetooth_audio),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = {
                        Text(
                            text = "BT Speaker",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("studio_mode_bt_speaker_chip")
                )
                FilterChip(
                    selected = audioState.audioShareMode == AudioShareMode.SYSTEM_AUDIO,
                    enabled = systemAudioSupported,
                    onClick = { onSelectAudioShareMode(AudioShareMode.SYSTEM_AUDIO) },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_speaker_group),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = {
                        Text(
                            text = if (systemAudioSupported) "System Audio" else "Android 10+",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("studio_mode_system_audio_chip")
                )
            }

            // 3. Responsive Action Grid (2 columns compact mobile, 3 columns tablet/desktop)
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val columns = if (maxWidth >= 460.dp) 3 else 2
                val rows = tiles.chunked(columns)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    rows.forEach { rowTiles ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            rowTiles.forEach { tile ->
                                Surface(
                                    onClick = tile.onClick,
                                    shape = RoundedCornerShape(16.dp),
                                    color = if (tile.isActive) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 74.dp)
                                        .testTag("studio_send_tile_${tile.id}")
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 12.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            painter = tile.iconPainter,
                                            contentDescription = tile.label,
                                            tint = if (tile.isActive) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.primary
                                            },
                                            modifier = Modifier.size(22.dp)
                                        )
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = tile.label,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (tile.isActive) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                            repeat(columns - rowTiles.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            // 4. Compact Broadcast Scope & Passcode Lock Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = !broadcastToNearbyOpen,
                    onClick = { broadcastToNearbyOpen = false },
                    label = { Text("Paired", maxLines = 1) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("studio_send_scope_paired")
                )
                FilterChip(
                    selected = broadcastToNearbyOpen,
                    onClick = { broadcastToNearbyOpen = true },
                    label = { Text("Nearby", maxLines = 1) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("studio_send_scope_nearby")
                )
                FilterChip(
                    selected = usePasscodeLock,
                    onClick = { usePasscodeLock = !usePasscodeLock },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = { Text("Lock", maxLines = 1) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("studio_send_lock_toggle")
                )
            }

            AnimatedVisibility(visible = usePasscodeLock) {
                OutlinedTextField(
                    value = passcodeDraft,
                    onValueChange = { passcodeDraft = it },
                    label = { Text("Broadcast Passcode") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("studio_send_passcode_input")
                )
            }
        }
    }
}
