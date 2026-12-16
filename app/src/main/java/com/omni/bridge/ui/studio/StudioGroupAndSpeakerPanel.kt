package com.omni.bridge.ui.studio

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.AudioEngineState
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.SpeakerConfig
import com.omni.bridge.SpeakerPosition
import com.omni.bridge.StudioGroupSummary
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Displays Ongoing & Active Broadcast Groups as interactive cards.
 */
@Composable
fun OngoingGroupsSearchResultsSection(
    groups: List<StudioGroupSummary>,
    activeGroupId: String?,
    localDeviceId: String,
    isReceiving: Boolean,
    isListenerOnlyMode: Boolean = false,
    onJoinGroupClick: (StudioGroupSummary) -> Unit,
    onRenameGroupClick: (StudioGroupSummary) -> Unit,
    onLeaveOrCloseGroupClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ongoing_groups_list_section"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Ongoing & Active Groups",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(
                    text = "${groups.size} Active",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                )
            }
        }

        if (groups.isEmpty()) {
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_speaker_group),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (isListenerOnlyMode) {
                            "Waiting for Host to start a broadcast group."
                        } else {
                            "No ongoing groups right now."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            groups.forEach { group ->
                val isJoined = group.isJoinedOrHostedByMe || group.groupId == activeGroupId || isReceiving
                val isHostedByMe = group.hostDeviceId == localDeviceId || group.hostDeviceId == "local"
                val streamLabel = MultiSpeakerAudioEngine.formatStreamTypeLabel(group.streamType)

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ongoing_group_card_${group.groupId}"),
                    shape = RoundedCornerShape(22.dp),
                    color = if (isJoined) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    painter = if (group.isPasswordProtected) rememberVectorPainter(Icons.Default.Lock) else painterResource(R.drawable.ic_lock_open),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = group.groupName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (isHostedByMe) {
                                    IconButton(
                                        onClick = { onRenameGroupClick(group) },
                                        modifier = Modifier
                                            .size(28.dp)
                                            .testTag("rename_group_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Edit,
                                            contentDescription = "Rename Group",
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                }
                            }
                            Text(
                                text = buildString {
                                    append("Host: ${group.hostName} · $streamLabel")
                                    if (!group.mediaTitle.isNullOrBlank()) {
                                        append(" (${group.mediaTitle})")
                                    }
                                    append(" · ${if (group.isPasswordProtected) "Password" else "Open"}")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        if (isJoined) {
                            OutlinedButton(
                                onClick = onLeaveOrCloseGroupClick,
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("leave_studio_group_button")
                            ) {
                                Text(if (isHostedByMe) "Stop" else "Leave", style = MaterialTheme.typography.labelMedium)
                            }
                        } else {
                            Button(
                                onClick = { onJoinGroupClick(group) },
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("join_ongoing_group_${group.groupId}")
                            ) {
                                Icon(painterResource(R.drawable.ic_headphones), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(if (group.isPasswordProtected) "Unlock" else "Join", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Studio Speaker & Spatial Audio Dashboard (per-device gain, L/C/R/Surround channel,
 * per-device acoustic delay offset, and 2D Virtual Room Stage + 8D Auto-Pan).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudioSpeakerAndSpatialAudioCard(
    localDeviceId: String,
    localDeviceName: String,
    peers: List<PeerDeviceState>,
    audioState: AudioEngineState,
    onToggleSpeaker: (String, Boolean) -> Unit,
    onSetSpeakerVolume: (String, Float) -> Unit,
    onSetSpeakerPosition: (String, SpeakerPosition) -> Unit,
    onSetLocalDelayMs: (Long) -> Unit,
    onSetPeerDelayMs: (String, Long) -> Unit,
    onRunNtpClockSync: () -> Unit,
    onApplyAutoSurround: () -> Unit,
    onUpdateSpatialStagePosition: (Float, Float) -> Unit,
    onToggle8dOrbit: (Boolean) -> Unit
) {
    var showSpatialStagePad by remember { mutableStateOf(false) }

    val localCfg = audioState.speakerConfigs[localDeviceId]
        ?: audioState.speakerConfigs["local"]
        ?: SpeakerConfig(deviceId = localDeviceId)
    val isLocalEnabled = !audioState.mutedGroupMemberIds.contains(localDeviceId) &&
        !audioState.mutedGroupMemberIds.contains("local") &&
        !localCfg.isMuted

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("connected_speakers_group_card"),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_surround_sound),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Speakers & 8D Mixer",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                AnimatedVisibility(
                    visible = peers.isNotEmpty(),
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    FilledTonalButton(
                        onClick = onApplyAutoSurround,
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("auto_surround_preset_button")
                    ) {
                        Icon(painterResource(R.drawable.ic_auto_awesome), contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Auto Surround",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AnimatedVisibility(
                    visible = peers.isNotEmpty(),
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    FilterChip(
                        selected = audioState.isClockSyncing,
                        onClick = onRunNtpClockSync,
                        leadingIcon = {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = {
                            Text(
                                text = if (audioState.isClockSyncing) "Syncing..." else "Sync Clocks",
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.testTag("mixer_sync_clocks_chip")
                    )
                }
                AnimatedVisibility(
                    visible = peers.isNotEmpty(),
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    FilterChip(
                        selected = false,
                        onClick = {
                            onRunNtpClockSync()
                            onSetLocalDelayMs(45L)
                            peers.forEach { peer -> onSetPeerDelayMs(peer.deviceId, 0L) }
                        },
                        leadingIcon = {
                            Icon(painterResource(R.drawable.ic_tune), contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = {
                            Text(
                                text = "Calibrate",
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.testTag("mixer_calibrate_chip")
                    )
                }
                FilterChip(
                    selected = audioState.is8dOrbitEnabled,
                    onClick = { onToggle8dOrbit(!audioState.is8dOrbitEnabled) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_surround_sound), contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = {
                        Text(
                            text = if (audioState.is8dOrbitEnabled) "8D Auto-Pan ON" else "8D Auto-Pan",
                            maxLines = 1,
                            softWrap = false
                        )
                    },
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.testTag("toggle_8d_orbit_chip")
                )
                FilterChip(
                    selected = showSpatialStagePad,
                    onClick = { showSpatialStagePad = !showSpatialStagePad },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_radar), contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = {
                        Text(
                            text = "2D Stage",
                            maxLines = 1,
                            softWrap = false
                        )
                    },
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.testTag("mixer_2d_stage_chip")
                )
                FilterChip(
                    selected = false,
                    onClick = {
                        onToggle8dOrbit(false)
                        onUpdateSpatialStagePosition(0f, 0f)
                        onToggleSpeaker("local", true)
                        onSetSpeakerVolume("local", 1.0f)
                        onSetSpeakerPosition("local", SpeakerPosition.STEREO)
                        onSetLocalDelayMs(45L)
                        peers.forEach { peer ->
                            onToggleSpeaker(peer.deviceId, true)
                            onSetSpeakerVolume(peer.deviceId, 1.0f)
                            onSetSpeakerPosition(peer.deviceId, SpeakerPosition.STEREO)
                            onSetPeerDelayMs(peer.deviceId, 0L)
                        }
                    },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_restart_alt), contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = {
                        Text(
                            text = "Reset",
                            maxLines = 1,
                            softWrap = false
                        )
                    },
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.testTag("mixer_reset_chip")
                )
            }

            AnimatedVisibility(visible = showSpatialStagePad || audioState.is8dOrbitEnabled) {
                BeatSyncSpatialRoomPad(
                    localDeviceName = localDeviceName,
                    peers = peers,
                    sourceX = audioState.spatialSourceX,
                    sourceY = audioState.spatialSourceY,
                    onSourceMoved = onUpdateSpatialStagePosition
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            SpatialSpeakerControlRow(
                speakerId = "local",
                title = "$localDeviceName (This Device)",
                isTablet = false,
                enabled = isLocalEnabled,
                volume = localCfg.volume,
                position = localCfg.position,
                delayOffsetMs = audioState.masterSpeakerDelayMs,
                delayRangeMs = 0f..250f,
                onToggle = { onToggleSpeaker("local", it) },
                onVolumeChange = { onSetSpeakerVolume("local", it) },
                onPositionSelect = { onSetSpeakerPosition("local", it) },
                onDelayOffsetChange = onSetLocalDelayMs
            )

            peers.forEach { peer ->
                val peerCfg = audioState.speakerConfigs[peer.deviceId] ?: SpeakerConfig(deviceId = peer.deviceId)
                val isPeerMuted = audioState.mutedGroupMemberIds.contains(peer.deviceId) || peerCfg.isMuted
                val peerDelayMs = audioState.perDeviceOffsetsMs[peer.deviceId] ?: 0L
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SpatialSpeakerControlRow(
                    speakerId = peer.deviceId,
                    title = peer.customAliasName ?: peer.deviceName,
                    isTablet = peer.isTablet,
                    enabled = !isPeerMuted,
                    volume = peerCfg.volume,
                    position = peerCfg.position,
                    delayOffsetMs = peerDelayMs,
                    delayRangeMs = -120f..120f,
                    onToggle = { onToggleSpeaker(peer.deviceId, it) },
                    onVolumeChange = { onSetSpeakerVolume(peer.deviceId, it) },
                    onPositionSelect = { onSetSpeakerPosition(peer.deviceId, it) },
                    onDelayOffsetChange = { onSetPeerDelayMs(peer.deviceId, it) }
                )
            }
        }
    }
}

@Composable
private fun SpatialSpeakerControlRow(
    speakerId: String,
    title: String,
    isTablet: Boolean,
    enabled: Boolean,
    volume: Float,
    position: SpeakerPosition,
    delayOffsetMs: Long,
    delayRangeMs: ClosedFloatingPointRange<Float>,
    onToggle: (Boolean) -> Unit,
    onVolumeChange: (Float) -> Unit,
    onPositionSelect: (SpeakerPosition) -> Unit,
    onDelayOffsetChange: (Long) -> Unit
) {
    val delayLabel = if (delayRangeMs.start < 0f && delayOffsetMs > 0L) "+${delayOffsetMs}ms" else "${delayOffsetMs}ms"
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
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
                    color = if (enabled) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.size(36.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = if (isTablet) painterResource(R.drawable.ic_tablet_mac) else painterResource(R.drawable.ic_phone_android),
                            contentDescription = null,
                            tint = if (enabled) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${position.fullLabel} · ${(volume * 100).roundToInt()}% · $delayLabel",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                modifier = Modifier.testTag("speaker_toggle_$speakerId")
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SpeakerPosition.entries.forEach { pos ->
                val isSelected = position == pos
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable { onPositionSelect(pos) }
                        .testTag("speaker_pos_${speakerId}_${pos.name.lowercase()}")
                ) {
                    Box(
                        modifier = Modifier.padding(vertical = 5.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = pos.shortLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                painter = if (enabled && volume > 0.01f) painterResource(R.drawable.ic_volume_up) else painterResource(R.drawable.ic_volume_off),
                contentDescription = "Speaker Volume",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Slider(
                value = if (enabled) volume else 0f,
                onValueChange = onVolumeChange,
                valueRange = 0f..1f,
                modifier = Modifier
                    .weight(1f)
                    .testTag("speaker_volume_slider_$speakerId")
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_timer),
                contentDescription = "Delay Offset",
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(18.dp)
            )
            Slider(
                value = delayOffsetMs.toFloat().coerceIn(delayRangeMs.start, delayRangeMs.endInclusive),
                onValueChange = { onDelayOffsetChange(it.roundToInt().toLong()) },
                valueRange = delayRangeMs,
                modifier = Modifier
                    .weight(1f)
                    .testTag("speaker_delay_slider_$speakerId")
            )
            Text(
                text = delayLabel,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun BeatSyncSpatialRoomPad(
    localDeviceName: String,
    peers: List<PeerDeviceState>,
    sourceX: Float,
    sourceY: Float,
    onSourceMoved: (Float, Float) -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val outline = MaterialTheme.colorScheme.outlineVariant
    val totalSpeakers = peers.size + 1

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(170.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .border(1.dp, outline, RoundedCornerShape(20.dp))
                .pointerInput(totalSpeakers) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val nx = ((change.position.x / size.width) * 2f - 1f).coerceIn(-1f, 1f)
                        val ny = ((change.position.y / size.height) * 2f - 1f).coerceIn(-1f, 1f)
                        onSourceMoved(nx, ny)
                    }
                }
                .testTag("beatsync_spatial_stage_pad")
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                val maxR = size.minDimension * 0.38f

                drawCircle(color = outline.copy(alpha = 0.35f), radius = maxR, center = Offset(cx, cy), style = Stroke(width = 1.5.dp.toPx()))
                drawCircle(color = outline.copy(alpha = 0.2f), radius = maxR * 0.55f, center = Offset(cx, cy), style = Stroke(width = 1.dp.toPx()))

                for (i in 0 until totalSpeakers) {
                    val angle = (2.0 * Math.PI * i / totalSpeakers) - (Math.PI / 2.0)
                    val sx = cx + (cos(angle) * maxR).toFloat()
                    val sy = cy + (sin(angle) * maxR).toFloat()
                    drawCircle(
                        color = if (i == 0) primary else tertiary,
                        radius = 8.dp.toPx(),
                        center = Offset(sx, sy)
                    )
                }

                val srcPx = cx + sourceX.coerceIn(-1f, 1f) * maxR
                val srcPy = cy + sourceY.coerceIn(-1f, 1f) * maxR
                drawCircle(
                    color = primary.copy(alpha = 0.28f),
                    radius = 20.dp.toPx(),
                    center = Offset(srcPx, srcPy)
                )
                drawCircle(
                    color = primary,
                    radius = 9.dp.toPx(),
                    center = Offset(srcPx, srcPy)
                )
            }
        }
    }
}
