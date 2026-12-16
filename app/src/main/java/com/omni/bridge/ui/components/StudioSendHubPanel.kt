package com.omni.bridge.ui.components

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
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

enum class StudioSendTarget(val label: String) {
    SINGLE_DEVICE("1 Device"),
    SPEAKER_GROUP("Group"),
    NEARBY_GUEST("Nearby")
}

private data class StudioSendActionTile(
    val id: String,
    val label: String,
    val iconPainter: Painter,
    val isActive: Boolean,
    val onClick: () -> Unit
)

/**
 * Simplified 4-Mode Studio Send Hub:
 * 1. Top Target Picker (`1 Device` | `Group` | `Nearby` + optional PIN lock)
 * 2. Clean 4-Mode Grid (`Screen Cast` w/ Mirror/Desktop toggle, `Camera Cast`,
 *    `Audio & Sync Play` w/ Wi-Fi or Compressed BT Speaker, `Live Mic PA`)
 * 3. Pinned Live Broadcast Banner + Quick Mixer Sheet Trigger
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
    onStartCameraCast: () -> Unit = onStartScreenCast,
    onToggleDesktopMode: (Boolean) -> Unit = {},
    isDesktopModeSelected: Boolean = false,
    onOpenMixerSheet: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var selectedTarget by remember { mutableStateOf(StudioSendTarget.SINGLE_DEVICE) }
    var usePasscodeLock by remember { mutableStateOf(false) }
    var passcodeDraft by remember { mutableStateOf("") }

    val broadcastToNearbyOpen = selectedTarget == StudioSendTarget.NEARBY_GUEST
    val activePasscode = if (usePasscodeLock) passcodeDraft.trim() else ""
    val isAnyLiveBroadcast = tempNearbyState.isBroadcasting ||
        audioState.isCapturing ||
        audioState.isBluetoothSpeakerModeActive ||
        audioState.isLiveMicCapturing ||
        isCastSending

    val liveTitle = when {
        audioState.isBluetoothSpeakerModeActive -> "BT Speaker"
        audioState.isLiveMicCapturing -> "Live Mic PA"
        audioState.isCapturing -> "Audio Stream"
        isCastSending -> if (isDesktopModeSelected) "Desktop Cast" else "Screen Cast"
        tempNearbyState.isBroadcasting -> tempNearbyState.broadcastTitle.ifBlank { tempNearbyState.broadcastKind.label }
        else -> ""
    }

    val tiles = listOf(
        StudioSendActionTile(
            id = "screen_cast",
            label = if (isDesktopModeSelected) "Desktop Cast" else "Screen Cast",
            iconPainter = painterResource(if (isDesktopModeSelected) R.drawable.ic_desktop_windows else R.drawable.ic_cast),
            isActive = isCastSending || (tempNearbyState.isBroadcasting && tempNearbyState.broadcastKind == TempBroadcastKind.CAST_STREAM),
            onClick = onStartScreenCast
        ),
        StudioSendActionTile(
            id = "camera_cast",
            label = "Camera Cast",
            iconPainter = painterResource(R.drawable.ic_videocam),
            isActive = false,
            onClick = onStartCameraCast
        ),
        StudioSendActionTile(
            id = "audio_sync",
            label = when {
                selectedTarget == StudioSendTarget.SPEAKER_GROUP -> "Group Audio"
                audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER -> "BT Speaker"
                else -> "Audio & Sync"
            },
            iconPainter = if (audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER) {
                painterResource(R.drawable.ic_bluetooth_audio)
            } else {
                rememberVectorPainter(Icons.Default.PlayArrow)
            },
            isActive = audioState.isBluetoothSpeakerModeActive || audioState.isPlayingLocalMedia || (audioState.isCapturing && !audioState.isLiveMicCapturing),
            onClick = {
                when (selectedTarget) {
                    StudioSendTarget.SPEAKER_GROUP -> onStartStudioGroup(false, activePasscode)
                    else -> {
                        if (audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER) {
                            onStartAudioShare(broadcastToNearbyOpen, activePasscode)
                        } else {
                            onStartSyncPlay(broadcastToNearbyOpen, activePasscode)
                        }
                    }
                }
            }
        ),
        StudioSendActionTile(
            id = "live_mic",
            label = "Live Mic PA",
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

            // 2. Target Picker Row (1 Device | Group | Nearby + PIN Lock)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_target_picker_row"),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StudioSendTarget.entries.forEach { target ->
                    FilterChip(
                        selected = selectedTarget == target,
                        onClick = { selectedTarget = target },
                        label = { Text(target.label, maxLines = 1, softWrap = false) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("studio_target_${target.name.lowercase()}")
                    )
                }
                FilterChip(
                    selected = usePasscodeLock,
                    onClick = { usePasscodeLock = !usePasscodeLock },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = "Passcode lock",
                            modifier = Modifier.size(15.dp)
                        )
                    },
                    label = { Text("PIN", maxLines = 1, softWrap = false) },
                    modifier = Modifier.testTag("studio_send_passcode_toggle")
                )
            }

            AnimatedVisibility(visible = usePasscodeLock) {
                OutlinedTextField(
                    value = passcodeDraft,
                    onValueChange = { passcodeDraft = it },
                    placeholder = { Text("Passcode (4+ chars)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("studio_send_passcode_input")
                )
            }

            // 3. Clean 2x2 Grid of the 4 Core Send Modes
            tiles.chunked(2).forEach { rowTiles ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    rowTiles.forEach { tile ->
                        val bg = if (tile.isActive) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        }
                        val fg = if (tile.isActive) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                        Surface(
                            onClick = tile.onClick,
                            shape = RoundedCornerShape(16.dp),
                            color = bg,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 68.dp)
                                .testTag("studio_send_tile_${tile.id}")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    painter = tile.iconPainter,
                                    contentDescription = tile.label,
                                    tint = if (tile.isActive) MaterialTheme.colorScheme.primary else fg,
                                    modifier = Modifier.size(22.dp)
                                )
                                Text(
                                    text = tile.label,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = fg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // 4. Compact Mode Controls Row: Mirror/Desktop | BT Speaker/Wi-Fi | Mixer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_audio_share_mode_row"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = isDesktopModeSelected,
                    onClick = { onToggleDesktopMode(!isDesktopModeSelected) },
                    label = { Text(if (isDesktopModeSelected) "Desktop" else "Mirror", maxLines = 1, softWrap = false) },
                    modifier = Modifier.testTag("studio_screen_desktop_toggle_chip")
                )

                val systemAudioSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                FilterChip(
                    selected = audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER,
                    onClick = {
                        val next = if (audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER && systemAudioSupported) {
                            AudioShareMode.SYSTEM_AUDIO
                        } else {
                            AudioShareMode.BLUETOOTH_SPEAKER
                        }
                        onSelectAudioShareMode(next)
                    },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(
                                if (audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER) {
                                    R.drawable.ic_bluetooth_audio
                                } else {
                                    R.drawable.ic_speaker_group
                                }
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = {
                        Text(
                            text = if (audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER) "BT Speaker" else "Wi-Fi Audio",
                            maxLines = 1,
                            softWrap = false
                        )
                    },
                    modifier = Modifier.testTag("studio_audio_mode_bt_speaker")
                )

                if (onOpenMixerSheet != null) {
                    Spacer(modifier = Modifier.weight(1f))
                    FilledTonalButton(
                        onClick = onOpenMixerSheet,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("studio_open_mixer_sheet_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_tune),
                            contentDescription = "Open Mixer and Spatial EQ",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Mixer", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}
