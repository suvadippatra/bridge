package com.omni.bridge.ui.files

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.FileExplorerUiState
import com.omni.bridge.R
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.audio.ProportionalPlayerView
import com.omni.bridge.files.RemotePreviewCacheManager
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Upgraded live remote Video/Audio streaming player with Play/Pause, -10s/+10s seek,
 * playback speed cycle, Fullscreen overlay toggle, Studio Cast, and optional Download.
 */
@Composable
fun RemoteMediaFullscreenPlayer(
    fileState: FileExplorerUiState,
    exoPlayer: ExoPlayer?,
    playbackProgressFraction: Float,
    isDraggingStreamSlider: Boolean,
    streamScrubProgress: Float,
    onDraggingChange: (Boolean) -> Unit,
    onScrubProgressChange: (Float) -> Unit,
    onCloseStreamEntry: () -> Unit,
    onCastEntryToStudio: (RemoteFileEntry) -> Unit,
    onDownloadEntry: (RemoteFileEntry) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cacheManager = remember(context) { RemotePreviewCacheManager(context) }
    val streamTitle = fileState.activeStreamTitle ?: "Remote Media Stream"
    val streamMime = fileState.activeStreamMimeType ?: "video/mp4"
    val isVideo = streamMime.startsWith("video/")
    var isFullscreen by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(exoPlayer?.isPlaying == true) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var cacheSavedLabel by remember(fileState.activeStreamUrl) { mutableStateOf<String?>(null) }

    LaunchedEffect(exoPlayer) {
        while (true) {
            isPlaying = exoPlayer?.isPlaying == true
            delay(300L)
        }
    }

    val matchingEntry = remember(fileState.entries, streamTitle, fileState.currentPath, streamMime) {
        fileState.entries.firstOrNull { it.name == streamTitle } ?: RemoteFileEntry(
            name = streamTitle,
            path = fileState.currentPath.trimEnd('/') + "/" + streamTitle,
            isDirectory = false,
            sizeBytes = 0L,
            lastModified = System.currentTimeMillis(),
            mimeType = streamMime
        )
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("active_stream_player_card"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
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
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = if (isVideo) painterResource(R.drawable.ic_movie) else painterResource(R.drawable.ic_audiotrack),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = streamTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Live Cached Stream",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f),
                            maxLines = 1
                        )
                    }
                }
                if (isVideo) {
                    TextButton(
                        onClick = { isFullscreen = true },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("remote_video_fullscreen_button")
                    ) {
                        Text("Fullscreen", maxLines = 1)
                    }
                }
                IconButton(
                    onClick = onCloseStreamEntry,
                    modifier = Modifier.testTag("close_stream_player_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close Stream Player"
                    )
                }
            }

            if (isVideo && !isFullscreen) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(210.dp)
                        .testTag("remote_video_surface_container"),
                    shape = RoundedCornerShape(14.dp),
                    color = LocalBridgeSemanticColors.current.overlayScrim
                ) {
                    ProportionalPlayerView(
                        exoPlayer = exoPlayer,
                        modifier = Modifier
                            .fillMaxSize()
                            .aspectRatio(16f / 9f)
                    )
                }
            }

            Slider(
                value = if (isDraggingStreamSlider) streamScrubProgress else playbackProgressFraction,
                onValueChange = { fraction ->
                    onDraggingChange(true)
                    onScrubProgressChange(fraction)
                    val dur = exoPlayer?.duration ?: 0L
                    if (dur > 0L) {
                        exoPlayer?.seekTo((dur * fraction).toLong())
                    }
                },
                onValueChangeFinished = { onDraggingChange(false) },
                valueRange = 0f..1f,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("remote_stream_scrub_slider")
            )

            // Playback Transport Controls (-10s, Play/Pause, +10s, Speed)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        val pos = exoPlayer?.currentPosition ?: 0L
                        exoPlayer?.seekTo((pos - 10_000L).coerceAtLeast(0L))
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("-10s")
                }
                FilledTonalButton(
                    onClick = {
                        val player = exoPlayer ?: return@FilledTonalButton
                        if (player.isPlaying) player.pause() else player.play()
                        isPlaying = player.isPlaying
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("remote_stream_play_pause_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (isPlaying) "Pause" else "Play")
                }
                TextButton(
                    onClick = {
                        val player = exoPlayer ?: return@TextButton
                        val nextPos = player.currentPosition + 10_000L
                        val dur = player.duration.takeIf { it > 0L } ?: nextPos
                        player.seekTo(nextPos.coerceAtMost(dur))
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("+10s")
                }
                TextButton(
                    onClick = {
                        val next = when {
                            playbackSpeed < 1.2f -> 1.25f
                            playbackSpeed < 1.45f -> 1.5f
                            playbackSpeed < 1.9f -> 2.0f
                            else -> 1.0f
                        }
                        playbackSpeed = next
                        exoPlayer?.setPlaybackSpeed(next)
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("remote_stream_speed_button")
                ) {
                    Text("${playbackSpeed}x")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { onCastEntryToStudio(matchingEntry) },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("cast_to_studio_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_cast),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Studio", maxLines = 1)
                }
                OutlinedButton(
                    onClick = {
                        val activeUrl = fileState.activeStreamUrl.orEmpty()
                        scope.launch {
                            val cachedSaved = cacheManager
                                .exportCachedMediaStreamToDownloads(activeUrl, matchingEntry.name)
                                .getOrNull()
                            if (cachedSaved != null) {
                                cacheSavedLabel = "Saved"
                            } else {
                                onDownloadEntry(matchingEntry)
                            }
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("download_streaming_file_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_download),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(cacheSavedLabel ?: "Download", maxLines = 1)
                }
            }
        }
    }

    if (isFullscreen && isVideo) {
        Dialog(
            onDismissRequest = { isFullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = LocalBridgeSemanticColors.current.overlayScrim
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    ProportionalPlayerView(
                        exoPlayer = exoPlayer,
                        modifier = Modifier
                            .fillMaxSize()
                            .align(Alignment.Center)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopStart)
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = streamTitle,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        FilledTonalButton(
                            onClick = { isFullscreen = false },
                            modifier = Modifier.testTag("remote_video_exit_fullscreen_button")
                        ) {
                            Text("Exit")
                        }
                    }
                }
            }
        }
    }
}
