package com.omni.bridge.ui

import androidx.compose.ui.graphics.vector.rememberVectorPainter
import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.AudioEngineState
import com.omni.bridge.ControlPacket
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.StudioStreamType
import com.omni.bridge.audio.ProportionalPlayerView

/**
 * Top-of-page Synchronized Movie & Music Player Tile.
 * Shown ONLY when a media file (video/audio) or live broadcast stream is active.
 * Visible on both the Host and joined Secondary devices with simultaneous Play, Pause,
 * -10s, +10s, Seek, Audio Track switcher, Subtitle On/Off, and Full-Screen Video mode.
 */
@Composable
fun SynchronizedTopMediaPlayerDeck(
    audioState: AudioEngineState,
    exoPlayer: ExoPlayer?,
    onDispatchMediaAction: (MediaSyncAction) -> Unit,
    onSeekToPositionMs: (Long) -> Unit,
    onSeekDeltaMs: (Long) -> Unit,
    onToggleAudioTrack: () -> Unit,
    onToggleSubtitles: () -> Unit,
    onStopAndClose: () -> Unit,
    connectedPeers: List<com.omni.bridge.PeerDeviceState> = emptyList(),
    tempGuestSession: com.omni.bridge.transport.ActiveTempGuestSession? = null,
    onResyncNow: () -> Unit = {}
) {
    var isUserDraggingSlider by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var isFullScreenVideo by remember { mutableStateOf(false) }

    val hasMediaLoaded = !audioState.currentMediaTitle.isNullOrBlank() ||
        !audioState.currentMediaUri.isNullOrBlank() ||
        audioState.isPlayingLocalMedia ||
        audioState.isStreamingRemoteFile
    val isVideoTitle = audioState.isLocalVideoStream ||
        audioState.activeStreamType == StudioStreamType.LOCAL_VIDEO ||
        MultiSpeakerAudioEngine.isLikelyVideoTitleOrUrl(audioState.currentMediaTitle, audioState.currentMediaUri)

    val cleanedTitle = audioState.currentMediaTitle
        ?.replace(Regex("\\(https?://[^)]+\\)"), "")
        ?.replace(Regex("https?://\\S+"), "")
        ?.trim()
        .orEmpty()

    val headlineTitle = when {
        audioState.isLiveMicCapturing -> "Live Mic"
        audioState.isCapturing -> "Cast Audio"
        cleanedTitle.isNotBlank() -> cleanedTitle
        audioState.isReceiving -> tempGuestSession?.hostName?.let { "$it · Live" } ?: "Synced Broadcast"
        else -> "Sync Play"
    }

    val effectiveProgress = if (isUserDraggingSlider) {
        dragFraction
    } else {
        audioState.playbackProgressFraction
    }

    val isMultiDevice = connectedPeers.isNotEmpty() || tempGuestSession != null
    val absOffsetMs = kotlin.math.abs(audioState.syncedClockOffsetMs)
    val syncPillText = when {
        !isMultiDevice -> if (isVideoTitle) "Solo Video" else "Solo Audio"
        audioState.isClockSyncing -> "Syncing..."
        else -> "In Sync · ${absOffsetMs}ms"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("now_playing_deck_card"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Top bar inside player: Color-coded Live Sync Pill + 1-tap Re-Sync + Close button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.testTag("sync_play_status_pill")
                    ) {
                        Text(
                            text = syncPillText,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                        )
                    }
                    if (isMultiDevice) {
                        FilledTonalButton(
                            onClick = onResyncNow,
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier
                                .height(30.dp)
                                .testTag("sync_play_resync_button")
                        ) {
                            Text(
                                text = "Re-Sync",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onStopAndClose,
                    modifier = Modifier
                        .size(40.dp)
                        .testTag("close_studio_player_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close Player",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // Participant chips (Paired peers + Temp Guest badge)
            if (connectedPeers.isNotEmpty() || tempGuestSession != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("sync_play_participants_row"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    connectedPeers.take(3).forEach { peer ->
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                text = peer.customAliasName?.takeIf { it.isNotBlank() } ?: peer.deviceName,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                    if (tempGuestSession != null) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Text(
                                text = "${tempGuestSession.hostName} · Guest",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            // Video Tile or Animated Audio Visualizer Deck
            if (isVideoTitle && exoPlayer != null) {
                val semantic = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(215.dp)
                        .testTag("studio_video_surface_container"),
                    shape = RoundedCornerShape(22.dp),
                    color = semantic.overlayScrim
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        ProportionalPlayerView(
                            exoPlayer = exoPlayer,
                            modifier = Modifier
                                .fillMaxSize()
                                .aspectRatio(16f / 9f)
                        )
                        if (audioState.isSubtitlesEnabled) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = semantic.overlayScrim.copy(alpha = 0.65f),
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 10.dp)
                            ) {
                                Text(
                                    text = "CC Subtitles Enabled · Track ${audioState.currentAudioTrackIndex + 1}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = semantic.overlayOnSurface,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(104.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (audioState.isPlayingLocalMedia || audioState.isCapturing || audioState.isReceiving) {
                            AnimatedEqualizerWave(
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .width(160.dp)
                                    .height(54.dp)
                            )
                        } else {
                            Icon(
                                painter = painterResource(R.drawable.ic_music_note),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(44.dp)
                            )
                        }
                    }
                }
            }

            Text(
                text = headlineTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )

            // Seek Slider & Timestamps for File Streaming
            AnimatedVisibility(
                visible = hasMediaLoaded,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Slider(
                        value = effectiveProgress,
                        onValueChange = { fraction ->
                            isUserDraggingSlider = true
                            dragFraction = fraction
                        },
                        onValueChangeFinished = {
                            val dur = audioState.playbackDurationMs.takeIf { it > 0L }
                                ?: exoPlayer?.duration?.takeIf { it > 0L }
                                ?: 60_000L
                            val targetMs = (dur * dragFraction).toLong().coerceAtLeast(0L)
                            onSeekToPositionMs(targetMs)
                            isUserDraggingSlider = false
                        },
                        valueRange = 0f..1f,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("local_media_seek_slider")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = formatDurationMs(audioState.playbackPositionMs),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = formatDurationMs(audioState.playbackDurationMs),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Movie & Music Transport Controls (Simultaneous on Host & Secondary Devices)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AnimatedVisibility(
                    visible = hasMediaLoaded,
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    IconButton(
                        onClick = { onSeekDeltaMs(-10_000L) },
                        modifier = Modifier.testTag("skip_backward_10s_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_replay_10),
                            contentDescription = "Skip Back 10s"
                        )
                    }
                }

                FilledIconButton(
                    onClick = {
                        val action = if (audioState.isPlayingLocalMedia) {
                            MediaSyncAction.PAUSE
                        } else {
                            MediaSyncAction.PLAY
                        }
                        onDispatchMediaAction(action)
                    },
                    modifier = Modifier
                        .size(58.dp)
                        .testTag("play_pause_local_media_button")
                ) {
                    Icon(
                        painter = if (audioState.isPlayingLocalMedia) painterResource(R.drawable.ic_pause) else rememberVectorPainter(Icons.Default.PlayArrow),
                        contentDescription = if (audioState.isPlayingLocalMedia) "Pause" else "Play",
                        modifier = Modifier.size(28.dp)
                    )
                }

                AnimatedVisibility(
                    visible = hasMediaLoaded,
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    IconButton(
                        onClick = { onSeekDeltaMs(10_000L) },
                        modifier = Modifier.testTag("skip_forward_10s_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_forward_10),
                            contentDescription = "Skip Forward 10s"
                        )
                    }
                }

                IconButton(
                    onClick = onStopAndClose,
                    modifier = Modifier.testTag("stop_local_media_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_stop),
                        contentDescription = "Stop Broadcast"
                    )
                }
            }

            // Movie Player Extra Controls Row: Audio Track, Subtitle On/Off (video), Full Screen (video)
            AnimatedVisibility(
                visible = hasMediaLoaded,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = onToggleAudioTrack,
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("studio_audio_track_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_audiotrack),
                            contentDescription = "Switch Audio Track",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Audio ${audioState.currentAudioTrackIndex + 1}",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }

                    AnimatedVisibility(
                        visible = isVideoTitle,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally()
                    ) {
                        FilledTonalButton(
                            onClick = onToggleSubtitles,
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("studio_subtitle_toggle_button")
                        ) {
                            Icon(
                                painter = if (audioState.isSubtitlesEnabled) {
                                    painterResource(R.drawable.ic_closed_caption)
                                } else {
                                    painterResource(R.drawable.ic_closed_caption_disabled)
                                },
                                contentDescription = "Toggle Subtitles",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (audioState.isSubtitlesEnabled) "Subtitles ON" else "Subtitles OFF",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = isVideoTitle && exoPlayer != null,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally()
                    ) {
                        FilledTonalButton(
                            onClick = { isFullScreenVideo = true },
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("studio_fullscreen_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_fullscreen),
                                contentDescription = "Full Screen Video",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Full Screen",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
        }
    }

    if (isFullScreenVideo && exoPlayer != null) {
        Dialog(
            onDismissRequest = { isFullScreenVideo = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            val semantic = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(semantic.overlayScrim)
                    .testTag("studio_fullscreen_video_dialog")
            ) {
                ProportionalPlayerView(
                    exoPlayer = exoPlayer,
                    modifier = Modifier.fillMaxSize()
                )

                // Top-right exit full screen button
                IconButton(
                    onClick = { isFullScreenVideo = false },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(18.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_fullscreen_exit),
                        contentDescription = "Exit Full Screen",
                        tint = semantic.overlayOnSurface
                    )
                }

                // Bottom overlay movie transport bar
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = semantic.overlayScrim.copy(alpha = 0.72f),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(20.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { onSeekDeltaMs(-10_000L) }) {
                            Icon(painterResource(R.drawable.ic_replay_10), contentDescription = "-10s", tint = semantic.overlayOnSurface)
                        }
                        FilledIconButton(
                            onClick = {
                                val action = if (audioState.isPlayingLocalMedia) MediaSyncAction.PAUSE else MediaSyncAction.PLAY
                                onDispatchMediaAction(action)
                            }
                        ) {
                            Icon(
                                painter = if (audioState.isPlayingLocalMedia) painterResource(R.drawable.ic_pause) else rememberVectorPainter(Icons.Default.PlayArrow),
                                contentDescription = "Play/Pause"
                            )
                        }
                        IconButton(onClick = { onSeekDeltaMs(10_000L) }) {
                            Icon(painterResource(R.drawable.ic_forward_10), contentDescription = "+10s", tint = semantic.overlayOnSurface)
                        }
                        IconButton(onClick = onToggleAudioTrack) {
                            Icon(painterResource(R.drawable.ic_audiotrack), contentDescription = "Audio Track", tint = semantic.overlayOnSurface)
                        }
                        IconButton(onClick = onToggleSubtitles) {
                            Icon(
                                painter = if (audioState.isSubtitlesEnabled) painterResource(R.drawable.ic_closed_caption) else painterResource(R.drawable.ic_closed_caption_disabled),
                                contentDescription = "Subtitles",
                                tint = semantic.overlayOnSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AnimatedEqualizerWave(
    color: Color,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "eq_wave")
    val b1 by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(tween(420, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "b1"
    )
    val b2 by transition.animateFloat(
        initialValue = 0.85f,
        targetValue = 0.30f,
        animationSpec = infiniteRepeatable(tween(360, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "b2"
    )
    val b3 by transition.animateFloat(
        initialValue = 0.40f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(500, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "b3"
    )
    val b4 by transition.animateFloat(
        initialValue = 0.75f,
        targetValue = 0.20f,
        animationSpec = infiniteRepeatable(tween(440, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "b4"
    )

    val bars = listOf(b1, b2, b3, b4, b2, b3)
    Canvas(modifier = modifier) {
        val count = bars.size
        val spacing = size.width / (count * 2f)
        val barWidth = spacing * 1.1f
        bars.forEachIndexed { index, ratio ->
            val h = (size.height * ratio).coerceAtLeast(4.dp.toPx())
            val x = index * (barWidth + spacing) + spacing / 2f
            val y = (size.height - h) / 2f
            drawRoundRect(
                color = color,
                topLeft = Offset(x, y),
                size = Size(barWidth, h),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

internal fun formatDurationMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%d:%02d".format(min, sec)
}
