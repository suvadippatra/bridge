package com.omni.bridge.audio

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.AudioEngineState
import com.omni.bridge.ControlPacket
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.StudioStreamType
import com.omni.bridge.transport.TransportRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Execution and target routing helper (<250 lines) for MediaSyncCommands across ExoPlayer instances.
 */
internal class MediaSyncExecutionHelper(
    private val localDeviceId: String,
    private val scope: CoroutineScope,
    private val routerProvider: () -> TransportRouter?,
    private val groupCoordinator: StudioGroupCoordinator,
    private val transport: UdpAndBtAudioTransport,
    private val playerProvider: () -> ExoPlayer,
    private val stateReader: () -> AudioEngineState,
    private val stateUpdater: ((AudioEngineState) -> AudioEngineState) -> Unit,
    private val onDriftLoopRequested: (Boolean) -> Unit,
    private val onProgressLoopRequested: (Boolean) -> Unit,
    private val onAnchorUpdated: (anchorTimeMs: Long, anchorPosMs: Long) -> Unit,
    private val onDriftCheckRequested: (player: ExoPlayer, expectedPos: Long) -> Unit
) {
    private var exoReadyListener: Player.Listener? = null
    private var mediaSyncExecutionJob: Job? = null

    fun sendCommandToTargets(command: ControlPacket.MediaSyncCommand, targetPeerIds: Set<String>) {
        val router = routerProvider() ?: return
        if (groupCoordinator.joinedGroupMembers.isNotEmpty() || groupCoordinator.mutedGroupMembers.isNotEmpty()) {
            targetPeerIds.forEach { peerId -> router.sendPacket(command, targetDeviceId = peerId) }
        } else {
            router.sendPacket(command)
        }
        if (router.tempNearbyEngine.state.value.isBroadcasting) {
            router.tempNearbyEngine.relayControlPacketToTempGuests(command)
        }
    }

    fun scheduleLocalMediaSyncExecution(command: ControlPacket.MediaSyncCommand) {
        val nowSynced = transport.getSyncedTimeMs()
        val deviceOffset = command.perDeviceOffsetMs[localDeviceId]
            ?: transport.getPerDeviceOffsetMs(localDeviceId)
        val waitMs = (command.executeAtSyncedTimeMs + deviceOffset - nowSynced).coerceAtLeast(0L)

        when (command.action) {
            MediaSyncAction.LOAD_URL, MediaSyncAction.PREPARE -> {
                onDriftLoopRequested(false)
                val isVideo = MultiSpeakerAudioEngine.isLikelyVideoTitleOrUrl(command.mediaTitle, command.mediaUrl)
                stateUpdater {
                    copy(
                        currentMediaUri = command.mediaUrl ?: currentMediaUri,
                        currentProxyStreamUrl = command.mediaUrl ?: currentProxyStreamUrl,
                        currentMediaTitle = command.mediaTitle ?: currentMediaTitle,
                        isLocalVideoStream = isVideo,
                        activeStreamType = if (isVideo) StudioStreamType.LOCAL_VIDEO else StudioStreamType.LOCAL_AUDIO,
                        isPlayingLocalMedia = false,
                        playbackPositionMs = command.mediaPositionMs.coerceAtLeast(0L),
                        statusMessage = "Loading synced stream: ${command.mediaTitle ?: command.mediaUrl ?: "media"}"
                    )
                }
            }
            MediaSyncAction.PLAY -> {
                onAnchorUpdated(command.executeAtSyncedTimeMs + deviceOffset, command.mediaPositionMs)
                stateUpdater {
                    copy(
                        currentMediaUri = command.mediaUrl ?: currentMediaUri,
                        currentMediaTitle = command.mediaTitle ?: currentMediaTitle,
                        isPlayingLocalMedia = true,
                        playbackPositionMs = command.mediaPositionMs.coerceAtLeast(0L),
                        statusMessage = "Scheduled PLAY in ${waitMs}ms @ pos=${command.mediaPositionMs}ms"
                    )
                }
                onDriftLoopRequested(true)
                onProgressLoopRequested(true)
            }
            MediaSyncAction.PAUSE -> {
                onDriftLoopRequested(false)
                stateUpdater {
                    copy(
                        isPlayingLocalMedia = false,
                        playbackPositionMs = command.mediaPositionMs.coerceAtLeast(0L),
                        statusMessage = "Scheduled PAUSE in ${waitMs}ms @ pos=${command.mediaPositionMs}ms"
                    )
                }
            }
            MediaSyncAction.STOP -> {
                onDriftLoopRequested(false)
                onProgressLoopRequested(false)
                stateUpdater {
                    copy(
                        isPlayingLocalMedia = false,
                        isStreamingRemoteFile = false,
                        isLocalVideoStream = false,
                        currentMediaTitle = null,
                        currentMediaUri = null,
                        currentProxyStreamUrl = null,
                        playbackPositionMs = 0L,
                        playbackDurationMs = 0L,
                        statusMessage = "Playback stopped"
                    )
                }
            }
            MediaSyncAction.SEEK_TO, MediaSyncAction.SEEK,
            MediaSyncAction.SKIP_FORWARD_10S, MediaSyncAction.SKIP_BACKWARD_10S -> {
                onAnchorUpdated(command.executeAtSyncedTimeMs + deviceOffset, command.mediaPositionMs)
                stateUpdater {
                    copy(
                        playbackPositionMs = command.mediaPositionMs.coerceAtLeast(0L),
                        statusMessage = "Scheduled ${command.action.name} -> ${command.mediaPositionMs}ms in ${waitMs}ms"
                    )
                }
            }
            MediaSyncAction.SYNC_DRIFT_CHECK -> {
                onAnchorUpdated(command.executeAtSyncedTimeMs + deviceOffset, command.mediaPositionMs)
                stateUpdater { copy(statusMessage = "Drift check @ ${command.mediaPositionMs}ms") }
            }
            MediaSyncAction.READY -> return
        }

        mediaSyncExecutionJob?.cancel()
        mediaSyncExecutionJob = scope.launch {
            if (waitMs > 0L) delay(waitMs)
            withContext(Dispatchers.Main.immediate) {
                runCatching { executeCommandOnPlayer(command, deviceOffset) }
            }
        }
    }

    private fun executeCommandOnPlayer(command: ControlPacket.MediaSyncCommand, deviceOffset: Long) {
        val player = playerProvider()
        when (command.action) {
            MediaSyncAction.LOAD_URL, MediaSyncAction.PREPARE -> {
                val url = command.mediaUrl ?: return
                exoReadyListener?.let { player.removeListener(it) }
                var reportedReady = false
                val notifyReadyOnce = {
                    if (!reportedReady) {
                        reportedReady = true
                        sendSecondaryReadyPacket(command)
                    }
                }
                val listener = object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            val dur = player.duration.takeIf { it > 0L } ?: 0L
                            if (dur > 0L) stateUpdater { copy(playbackDurationMs = dur) }
                            notifyReadyOnce()
                        }
                    }
                }
                exoReadyListener = listener
                player.addListener(listener)
                player.setMediaItem(MediaItem.fromUri(url))
                player.prepare()
                if (command.mediaPositionMs > 0L) player.seekTo(command.mediaPositionMs)
                player.pause()
                if (player.playbackState == Player.STATE_READY) {
                    notifyReadyOnce()
                } else {
                    scope.launch {
                        delay(MultiSpeakerAudioEngine.READY_FALLBACK_TIMEOUT_MS)
                        withContext(Dispatchers.Main.immediate) { notifyReadyOnce() }
                    }
                }
            }
            MediaSyncAction.PLAY -> {
                val mediaUrl = command.mediaUrl
                if (!mediaUrl.isNullOrBlank() && player.currentMediaItem == null) {
                    player.setMediaItem(MediaItem.fromUri(mediaUrl))
                    player.prepare()
                }
                if (abs(player.currentPosition - command.mediaPositionMs) > MultiSpeakerAudioEngine.DRIFT_THRESHOLD_MS) {
                    player.seekTo(command.mediaPositionMs)
                }
                val s = stateReader()
                player.playbackParameters = PlaybackParameters(
                    s.playbackSpeed.coerceIn(0.5f, 2.0f),
                    s.playbackPitch.coerceIn(0.5f, 2.0f)
                )
                val cfg = groupCoordinator.getLocalSpeakerConfig(); player.volume = if (cfg.isMuted || groupCoordinator.isLocalMuted()) 0f else cfg.volume.coerceIn(0f, 1f)
                player.play()
                onAnchorUpdated(transport.getSyncedTimeMs(), command.mediaPositionMs)
            }
            MediaSyncAction.PAUSE -> {
                val s = stateReader()
                runCatching {
                    player.playbackParameters = PlaybackParameters(
                        s.playbackSpeed.coerceIn(0.5f, 2.0f),
                        s.playbackPitch.coerceIn(0.5f, 2.0f)
                    )
                }
                player.pause()
                if (command.mediaPositionMs > 0L && abs(player.currentPosition - command.mediaPositionMs) > MultiSpeakerAudioEngine.DRIFT_THRESHOLD_MS) {
                    player.seekTo(command.mediaPositionMs)
                }
            }
            MediaSyncAction.SEEK_TO, MediaSyncAction.SEEK,
            MediaSyncAction.SKIP_FORWARD_10S, MediaSyncAction.SKIP_BACKWARD_10S -> {
                val exactTargetMs = command.mediaPositionMs.coerceAtLeast(0L)
                player.seekTo(exactTargetMs)
                onAnchorUpdated(transport.getSyncedTimeMs(), exactTargetMs)
                stateUpdater { copy(playbackPositionMs = exactTargetMs) }
            }
            MediaSyncAction.STOP -> {
                val s = stateReader()
                runCatching {
                    player.playbackParameters = PlaybackParameters(
                        s.playbackSpeed.coerceIn(0.5f, 2.0f),
                        s.playbackPitch.coerceIn(0.5f, 2.0f)
                    )
                }
                player.stop()
            }
            MediaSyncAction.SYNC_DRIFT_CHECK -> {
                val baseSpeed = stateReader().playbackSpeed.coerceIn(0.5f, 2.0f)
                val elapsed = ((transport.getSyncedTimeMs() - (command.executeAtSyncedTimeMs + deviceOffset)).coerceAtLeast(0L) * baseSpeed).toLong()
                onDriftCheckRequested(player, command.mediaPositionMs + elapsed)
            }
            MediaSyncAction.READY -> Unit
        }
    }

    private fun sendSecondaryReadyPacket(sourceCommand: ControlPacket.MediaSyncCommand) {
        if (sourceCommand.senderDeviceId == localDeviceId) return
        val s = stateReader()
        val readyPacket = ControlPacket.MediaSyncCommand(
            action = MediaSyncAction.READY,
            executeAtSyncedTimeMs = transport.getSyncedTimeMs(),
            mediaPositionMs = sourceCommand.mediaPositionMs,
            masterDelayMs = s.masterSpeakerDelayMs,
            perDeviceOffsetMs = s.perDeviceOffsetsMs,
            mediaUrl = sourceCommand.mediaUrl,
            mediaTitle = sourceCommand.mediaTitle,
            senderDeviceId = localDeviceId
        )
        routerProvider()?.sendPacket(readyPacket, targetDeviceId = sourceCommand.senderDeviceId.takeIf { it.isNotBlank() })
        stateUpdater { copy(statusMessage = "Reported READY for ${sourceCommand.mediaTitle ?: "stream"}") }
    }

    fun release() {
        mediaSyncExecutionJob?.cancel()
        exoReadyListener = null
    }
}
