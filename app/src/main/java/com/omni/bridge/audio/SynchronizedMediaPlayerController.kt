package com.omni.bridge.audio

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.omni.bridge.AudioEngineState
import com.omni.bridge.ControlPacket
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.SpeakerConfig
import com.omni.bridge.StudioStreamType
import com.omni.bridge.security.ResourceKind
import com.omni.bridge.security.ResourceTokenSealer
import com.omni.bridge.transport.TransportRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Wraps the unified Media3 [ExoPlayer] for `LOCAL_AUDIO`, `LOCAL_VIDEO` (`/api/proxy-uri` HTTP 206),
 * and File Explorer remote HTTP 206 streams, with [SpatialAudioProcessor] DSP matrixing,
 * exact `SEEK_TO` scrubbing, 250ms slider polling, and fast 1.5s initial / 5s steady-state drift alignment.
 */
@OptIn(UnstableApi::class)
internal class SynchronizedMediaPlayerController(
    private val context: Context,
    private val localDeviceId: String,
    private val scope: CoroutineScope,
    private val routerProvider: () -> TransportRouter?,
    private val fileServerProvider: () -> RemoteFileAndStreamServer?,
    private val groupCoordinator: StudioGroupCoordinator,
    private val transport: UdpAndBtAudioTransport,
    private val stateReader: () -> AudioEngineState,
    private val stateUpdater: (AudioEngineState.() -> AudioEngineState) -> Unit,
    private val onDecodedPcmTap: ((pcm16Bytes: ByteArray, length: Int, sampleRateHz: Int, channelCount: Int) -> Unit)? = null
) {
    private var exoPlayer: ExoPlayer? = null
    private var exoReadyListener: Player.Listener? = null
    private var driftCorrectionJob: Job? = null
    private var playbackProgressJob: Job? = null
    private var speedResetJob: Job? = null

    @Volatile
    private var awaitingPeersForMediaUrl: String? = null

    @Volatile
    private var syncPlaybackAnchorTimeMs: Long = 0L

    @Volatile
    private var syncPlaybackAnchorPositionMs: Long = 0L

    private val spatialAudioProcessor = SpatialAudioProcessor(
        configProvider = {
            val s = stateReader()
            val cfg = groupCoordinator.getSpeakerConfig(localDeviceId)
            val isHostMutedByMonitor = !s.localSpeakerMonitorEnabled &&
                s.activeGroupId != null &&
                !s.isReceiving
            if (isHostMutedByMonitor) cfg.copy(isMuted = true) else cfg
        },
        stageMultiplierProvider = {
            val s = stateReader()
            val allMembers = (listOf(localDeviceId) + s.joinedGroupMemberIds).distinct()
            val idx = allMembers.indexOf(localDeviceId).coerceAtLeast(0)
            SpatialMixer.computeSpatialStageGain(
                speakerIndex = idx,
                totalSpeakers = allMembers.size.coerceAtLeast(1),
                sourceX = s.spatialSourceX,
                sourceY = s.spatialSourceY
            )
        },
        eqPresetProvider = { stateReader().audioEqPreset },
        customEqBandsProvider = { stateReader().customEqBandsDb },
        onPcmTap = { pcm, len, sr, ch -> onDecodedPcmTap?.invoke(pcm, len, sr, ch) }
    )

    private val executionHelper = MediaSyncExecutionHelper(
        localDeviceId = localDeviceId,
        scope = scope,
        routerProvider = routerProvider,
        groupCoordinator = groupCoordinator,
        transport = transport,
        playerProvider = { getOrCreateExoPlayer() },
        stateReader = stateReader,
        stateUpdater = { updater -> stateUpdater { updater(this) } },
        onDriftLoopRequested = { start -> if (start) startDriftCorrectionLoop() else stopDriftCorrectionLoop() },
        onProgressLoopRequested = { start -> if (start) startPlaybackProgressPollingLoop() else stopPlaybackProgressPollingLoop() },
        onAnchorUpdated = { time, pos ->
            syncPlaybackAnchorTimeMs = time
            syncPlaybackAnchorPositionMs = pos
        },
        onDriftCheckRequested = { player, expectedPos -> checkAndCorrectPlayerDrift(player, expectedPos) }
    )

    @Synchronized
    fun getOrCreateExoPlayer(): ExoPlayer {
        val existing = exoPlayer
        if (existing != null) return existing
        val renderersFactory = object : DefaultRenderersFactory(context.applicationContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(spatialAudioProcessor))
                    .build()
            }
        }
        val initialState = stateReader()
        val mediaDataSourceFactory = BridgeMediaDataSourceFactory(
            appContext = context.applicationContext,
            tlsSocketFactoryProvider = {
                val fs = fileServerProvider() ?: routerProvider()?.fileAndStreamServer
                fs?.tlsSocketFactoryProvider?.invoke()
                    ?: fs?.tlsContextProvider?.invoke()?.socketFactory
                    ?: routerProvider()?.deviceTlsKeystore?.buildMutualTlsContext()?.socketFactory
            },
            authHeadersProvider = { host ->
                val fs = fileServerProvider() ?: routerProvider()?.fileAndStreamServer
                val baseHeaders = fs?.buildAuthHeaders(host)?.toMutableMap() ?: mutableMapOf()
                val guest = routerProvider()?.tempNearbyEngine?.state?.value?.activeGuestSession
                if (guest != null &&
                    guest.tempStreamGrant.isNotBlank() &&
                    (guest.hostIp.equals(host, ignoreCase = true) || guest.hostIp.isBlank())
                ) {
                    baseHeaders["X-Temp-Auth"] = guest.tempStreamGrant
                }
                baseHeaders
            }
        )
        val created = ExoPlayer.Builder(context.applicationContext, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(mediaDataSourceFactory))
            .setLooper(Looper.getMainLooper())
            .build().apply {
                playbackParameters = PlaybackParameters(
                    initialState.playbackSpeed.coerceIn(0.5f, 2.0f),
                    initialState.playbackPitch.coerceIn(0.5f, 2.0f)
                )
            }
        exoPlayer = created
        return created
    }

    fun getExoPlayerOrNull(): ExoPlayer? = exoPlayer

    fun setPlayerVolume(volume: Float) {
        scope.launch(Dispatchers.Main.immediate) {
            val s = stateReader()
            val monitorMuted = !s.localSpeakerMonitorEnabled && s.activeGroupId != null && !s.isReceiving
            runCatching { exoPlayer?.volume = if (monitorMuted) 0f else volume.coerceIn(0f, 1f) }
        }
    }

    fun applyPlaybackSpeedAndPitch(speed: Float, pitch: Float) {
        val safeSpeed = speed.coerceIn(0.5f, 2.0f)
        val safePitch = pitch.coerceIn(0.5f, 2.0f)
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                val player = exoPlayer
                if (player != null) {
                    syncPlaybackAnchorPositionMs = player.currentPosition.coerceAtLeast(0L)
                    syncPlaybackAnchorTimeMs = transport.getSyncedTimeMs()
                    player.setPlaybackParameters(PlaybackParameters(safeSpeed, safePitch))
                }
            }
        }
    }

    fun pauseForEngineDisable() {
        stopDriftCorrectionLoop()
        stopPlaybackProgressPollingLoop()
        scope.launch(Dispatchers.Main.immediate) {
            runCatching { exoPlayer?.pause() }
        }
    }

    fun playRemoteHttpStream(streamUrl: String, title: String? = null, engineEnabled: Boolean) {
        if (!engineEnabled) return
        stopDriftCorrectionLoop()
        awaitingPeersForMediaUrl = null
        val displayTitle = title ?: streamUrl.substringAfterLast('/')
        val isVideo = MultiSpeakerAudioEngine.isLikelyVideoTitleOrUrl(displayTitle, streamUrl)
        stateUpdater {
            copy(
                isStreamingRemoteFile = true,
                isPlayingLocalMedia = true,
                isLocalVideoStream = isVideo,
                currentMediaTitle = displayTitle,
                currentMediaUri = streamUrl,
                statusMessage = "Streaming $displayTitle via HTTP 206"
            )
        }
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                val player = getOrCreateExoPlayer()
                exoReadyListener?.let { player.removeListener(it) }
                exoReadyListener = null
                player.volume = if (groupCoordinator.isLocalMuted()) 0f else 1f
                player.setMediaItem(MediaItem.fromUri(streamUrl))
                player.prepare()
                player.play()
            }
        }
        startPlaybackProgressPollingLoop()
    }

    fun stopRemoteHttpStream() {
        stopDriftCorrectionLoop()
        stopPlaybackProgressPollingLoop()
        stateUpdater {
            copy(
                isStreamingRemoteFile = false,
                isPlayingLocalMedia = false,
                playbackPositionMs = 0L,
                statusMessage = "Remote stream closed"
            )
        }
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                exoPlayer?.pause()
                exoPlayer?.stop()
            }
        }
    }

    fun closeMediaPlayer() {
        stopDriftCorrectionLoop()
        stopPlaybackProgressPollingLoop()
        awaitingPeersForMediaUrl = null
        val stopCmd = ControlPacket.MediaSyncCommand(
            action = MediaSyncAction.STOP,
            executeAtSyncedTimeMs = transport.getSyncedTimeMs(),
            mediaPositionMs = 0L,
            senderDeviceId = localDeviceId
        )
        executionHelper.sendCommandToTargets(stopCmd, groupCoordinator.resolveMediaSyncTargetIds())
        stateUpdater {
            copy(
                isStreamingRemoteFile = false,
                isPlayingLocalMedia = false,
                isLocalVideoStream = false,
                currentMediaTitle = null,
                currentMediaUri = null,
                currentProxyStreamUrl = null,
                playbackPositionMs = 0L,
                playbackDurationMs = 0L,
                statusMessage = "Ready"
            )
        }
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                exoPlayer?.pause()
                exoPlayer?.stop()
                exoPlayer?.clearMediaItems()
            }
        }
    }

    fun toggleSubtitles() {
        val nextEnabled = !stateReader().isSubtitlesEnabled
        stateUpdater {
            copy(
                isSubtitlesEnabled = nextEnabled,
                statusMessage = if (nextEnabled) "Subtitles (CC) enabled" else "Subtitles (CC) hidden"
            )
        }
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                val player = exoPlayer ?: return@runCatching
                val params = player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, !nextEnabled)
                    .build()
                player.trackSelectionParameters = params
            }
        }
    }

    fun cycleAudioTrack() {
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                val player = exoPlayer
                val current = stateReader()
                val tracks = current.availableAudioTracks.ifEmpty {
                    listOf("Track 1 (Original Stereo)", "Track 2 (Alternate Audio)")
                }
                val nextIndex = (current.currentAudioTrackIndex + 1) % tracks.size.coerceAtLeast(1)
                if (player != null) {
                    val audioGroups = player.currentTracks.groups.filter {
                        it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO && it.length > 0
                    }
                    if (audioGroups.isNotEmpty()) {
                        val groupIdx = nextIndex % audioGroups.size
                        val selectedGroup = audioGroups[groupIdx]
                        val override = androidx.media3.common.TrackSelectionOverride(selectedGroup.mediaTrackGroup, 0)
                        player.trackSelectionParameters = player.trackSelectionParameters
                            .buildUpon()
                            .setOverrideForType(override)
                            .build()
                    }
                }
                stateUpdater {
                    copy(
                        currentAudioTrackIndex = nextIndex,
                        statusMessage = "Audio Track: ${tracks.getOrElse(nextIndex) { "Track ${nextIndex + 1}" }}"
                    )
                }
            }
        }
    }

    suspend fun castFileToStudio(
        uri: Uri,
        title: String? = null,
        isVideo: Boolean = false
    ) {
        val streamType = if (isVideo) StudioStreamType.LOCAL_VIDEO else StudioStreamType.LOCAL_AUDIO
        val resolvedTitle = title ?: resolveDisplayName(uri) ?: uri.lastPathSegment ?: "Studio Media"
        if (stateReader().activeGroupId == null || stateReader().activeStreamType != streamType) {
            groupCoordinator.createBroadcastGroup(
                streamType = streamType,
                mediaTitle = resolvedTitle
            )
        }
        prepareLocalMedia(uri = uri, title = resolvedTitle, isVideo = isVideo)
    }

    suspend fun prepareLocalMedia(
        uri: Uri,
        title: String? = null,
        isVideo: Boolean? = null
    ) {
        val resolvedTitle = title ?: resolveDisplayName(uri) ?: uri.lastPathSegment ?: "Local Media"
        val detectedVideo = isVideo ?: MultiSpeakerAudioEngine.isLikelyVideoTitleOrUrl(resolvedTitle, uri.toString())
        val streamType = if (detectedVideo) StudioStreamType.LOCAL_VIDEO else StudioStreamType.LOCAL_AUDIO

        val router = routerProvider()
        router?.ensureFileServerStarted()
        if (router != null && router.peers.value.isNotEmpty() && router.peers.value.none { !it.ipAddress.isNullOrBlank() }) {
            router.requestHighBandwidthLink()
        }
        val fileServer = fileServerProvider() ?: router?.fileAndStreamServer
        val preferredHostIp = router?.health?.value?.localIpv4?.takeIf { it.isNotBlank() }
            ?: router?.health?.value?.wifiDirectStatus?.groupOwnerIp?.takeIf { it.isNotBlank() }
            ?: RemoteFileAndStreamServer.resolveLocalHighSpeedIpv4()

        val proxyStreamUrl = fileServer?.registerProxyUri(uri, preferredHostIp)
            ?: preferredHostIp?.let { ip ->
                val port = fileServer?.getListeningPort() ?: RemoteFileAndStreamServer.HTTP_PORT
                val scheme = if (fileServer?.isTlsActive() == true) "https" else "http"
                val secret = fileServer?.sessionTokenProvider?.invoke()?.trim()?.takeIf { it.isNotBlank() }
                    ?: router?.qrPairingManager?.getOrCreateSessionAuthToken()?.trim()?.takeIf { it.isNotBlank() }
                val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                    ?: RemoteFileAndStreamServer.guessMimeType(uri.lastPathSegment ?: "stream.mp4")
                com.omni.bridge.files.SealedEndpointSigner.buildSealedProxyUriUrl(
                    scheme = scheme,
                    host = ip,
                    port = port,
                    contentUri = uri,
                    mimeType = mime,
                    sessionSecret = secret
                )
            }
            ?: uri.toString()

        // Keep any active Temp Nearby Sync Play beacon synchronized with the actual chosen track title
        runCatching {
            val tempEngine = router?.tempNearbyEngine
            if (tempEngine?.state?.value?.isBroadcasting == true) {
                tempEngine.updateBroadcastMetadata(
                    title = resolvedTitle
                )
            }
        }

        val targetPeerIds = groupCoordinator.resolveMediaSyncTargetIds()
        groupCoordinator.resetReadyPeers(targetPeerIds)
        awaitingPeersForMediaUrl = proxyStreamUrl

        withContext(Dispatchers.Main.immediate) {
            runCatching {
                val player = getOrCreateExoPlayer()
                exoReadyListener?.let { player.removeListener(it) }
                exoReadyListener = null
                val s = stateReader()
                val monitorMuted = !s.localSpeakerMonitorEnabled && s.activeGroupId != null && !s.isReceiving
                player.volume = if (groupCoordinator.isLocalMuted() || monitorMuted) 0f else 1f
                player.setMediaItem(MediaItem.fromUri(uri))
                player.prepare()
            }
        }

        val currentState = stateReader()
        val loadCommand = ControlPacket.MediaSyncCommand(
            action = MediaSyncAction.LOAD_URL,
            executeAtSyncedTimeMs = transport.getSyncedTimeMs(),
            mediaPositionMs = 0L,
            masterDelayMs = currentState.masterSpeakerDelayMs,
            perDeviceOffsetMs = currentState.perDeviceOffsetsMs,
            mediaUrl = proxyStreamUrl,
            mediaTitle = resolvedTitle,
            senderDeviceId = localDeviceId
        )
        executionHelper.sendCommandToTargets(loadCommand, targetPeerIds)

        stateUpdater {
            copy(
                isStreamingRemoteFile = false,
                isLocalVideoStream = detectedVideo,
                activeStreamType = streamType,
                currentMediaTitle = resolvedTitle,
                currentMediaUri = uri.toString(),
                currentProxyStreamUrl = proxyStreamUrl,
                playbackPositionMs = 0L,
                expectedReadyPeerIds = groupCoordinator.expectedReadyPeers.toSet(),
                readyPeerIds = emptySet(),
                statusMessage = if (targetPeerIds.isEmpty()) {
                    "Loaded: $resolvedTitle"
                } else {
                    "Loaded: $resolvedTitle · Syncing ${targetPeerIds.size} device(s)"
                }
            )
        }
        startPlaybackProgressPollingLoop()
    }

    fun pushLoadUrlToPeer(peerId: String, proxyUrl: String) {
        val s = stateReader()
        val loadCmd = ControlPacket.MediaSyncCommand(
            action = MediaSyncAction.LOAD_URL,
            executeAtSyncedTimeMs = transport.getSyncedTimeMs(),
            mediaPositionMs = s.playbackPositionMs,
            masterDelayMs = s.masterSpeakerDelayMs,
            perDeviceOffsetMs = s.perDeviceOffsetsMs,
            mediaUrl = proxyUrl,
            mediaTitle = s.currentMediaTitle,
            senderDeviceId = localDeviceId
        )
        routerProvider()?.sendPacket(loadCmd, targetDeviceId = peerId)
    }

    fun seekToExactPositionMs(positionMs: Long): ControlPacket.MediaSyncCommand {
        val targetMs = positionMs.coerceAtLeast(0L)
        stateUpdater { copy(playbackPositionMs = targetMs) }
        return dispatchMediaSyncCommand(
            action = MediaSyncAction.SEEK_TO,
            mediaPositionMs = targetMs
        )
    }

    fun skipForward10s(): ControlPacket.MediaSyncCommand {
        val basePos = stateReader().playbackPositionMs.coerceAtLeast(0L)
        val duration = stateReader().playbackDurationMs
        val targetMs = if (duration > 0L) (basePos + 10_000L).coerceAtMost(duration) else basePos + 10_000L
        stateUpdater { copy(playbackPositionMs = targetMs) }
        return dispatchMediaSyncCommand(
            action = MediaSyncAction.SKIP_FORWARD_10S,
            mediaPositionMs = targetMs
        )
    }

    fun skipBackward10s(): ControlPacket.MediaSyncCommand {
        val targetMs = (stateReader().playbackPositionMs.coerceAtLeast(0L) - 10_000L).coerceAtLeast(0L)
        stateUpdater { copy(playbackPositionMs = targetMs) }
        return dispatchMediaSyncCommand(
            action = MediaSyncAction.SKIP_BACKWARD_10S,
            mediaPositionMs = targetMs
        )
    }

    fun dispatchMediaSyncCommand(
        action: MediaSyncAction,
        mediaPositionMs: Long = -1L,
        mediaUrl: String? = stateReader().currentProxyStreamUrl ?: stateReader().currentMediaUri,
        mediaTitle: String? = stateReader().currentMediaTitle
    ): ControlPacket.MediaSyncCommand {
        val s = stateReader()
        val livePosMs = when {
            mediaPositionMs >= 0L -> mediaPositionMs
            action == MediaSyncAction.STOP -> 0L
            else -> runCatching { exoPlayer?.currentPosition?.coerceAtLeast(0L) }.getOrNull()
                ?: s.playbackPositionMs.coerceAtLeast(0L)
        }
        val autoLeadMs = AdaptiveSyncTuner.computeActionLeadTimeMs(
            bestRttMs = s.bestRttMs,
            isBluetooth = s.activeTransportMode == com.omni.bridge.AudioTransportMode.BLUETOOTH_RFCOMM_MONO16
        )
        val command = ControlPacket.MediaSyncCommand(
            action = action,
            executeAtSyncedTimeMs = transport.getSyncedTimeMs() + autoLeadMs,
            mediaPositionMs = livePosMs,
            masterDelayMs = s.masterSpeakerDelayMs,
            perDeviceOffsetMs = s.perDeviceOffsetsMs,
            mediaUrl = mediaUrl,
            mediaTitle = mediaTitle,
            senderDeviceId = localDeviceId
        )
        executionHelper.sendCommandToTargets(command, groupCoordinator.resolveMediaSyncTargetIds())
        executionHelper.scheduleLocalMediaSyncExecution(command)
        return command
    }

    fun onAllPeersReadyStartPlayback(command: ControlPacket.MediaSyncCommand) {
        awaitingPeersForMediaUrl = null
        val s = stateReader()
        dispatchMediaSyncCommand(
            action = MediaSyncAction.PLAY,
            mediaPositionMs = command.mediaPositionMs.coerceAtLeast(0L),
            mediaUrl = command.mediaUrl ?: s.currentProxyStreamUrl ?: s.currentMediaUri,
            mediaTitle = command.mediaTitle ?: s.currentMediaTitle
        )
    }

    fun handleIncomingMediaSyncCommand(command: ControlPacket.MediaSyncCommand, engineEnabled: Boolean) {
        if (!engineEnabled) return
        if (command.action == MediaSyncAction.READY) {
            groupCoordinator.onPeerReportedReady(command)
            return
        }
        if (command.masterDelayMs >= 0L) {
            transport.setMasterSpeakerDelayMs(command.masterDelayMs)
        }
        command.perDeviceOffsetMs.forEach { (id, offset) ->
            transport.perDeviceOffsetsMs[id] = offset.coerceIn(
                -MultiSpeakerAudioEngine.MAX_PER_DEVICE_OFFSET_MS,
                MultiSpeakerAudioEngine.MAX_PER_DEVICE_OFFSET_MS
            )
        }
        val router = routerProvider()
        if (router != null &&
            router.health.value.isHubRole &&
            command.senderDeviceId.isNotBlank() &&
            command.senderDeviceId != localDeviceId &&
            (command.action == MediaSyncAction.PLAY ||
                command.action == MediaSyncAction.PAUSE ||
                command.action == MediaSyncAction.SEEK_TO ||
                command.action == MediaSyncAction.SKIP_FORWARD_10S ||
                command.action == MediaSyncAction.SKIP_BACKWARD_10S)
        ) {
            val otherPeers = groupCoordinator.resolveMediaSyncTargetIds() - command.senderDeviceId
            if (otherPeers.isNotEmpty()) {
                executionHelper.sendCommandToTargets(command, otherPeers)
            }
        }
        executionHelper.scheduleLocalMediaSyncExecution(command)
    }

    fun checkAndCorrectPlayerDrift(player: ExoPlayer, expectedSyncedPos: Long): Boolean {
        val localPos = player.currentPosition
        val drift = localPos - expectedSyncedPos
        val absDrift = abs(drift)
        val currentState = stateReader()
        val baseSpeed = currentState.playbackSpeed.coerceIn(0.5f, 2.0f)
        val basePitch = currentState.playbackPitch.coerceIn(0.5f, 2.0f)
        val baseParams = PlaybackParameters(baseSpeed, basePitch)

        return when (resolveDriftCorrectionMode(drift)) {
            DriftCorrectionMode.IN_SYNC -> {
                if (player.playbackParameters.speed != baseSpeed || player.playbackParameters.pitch != basePitch) {
                    player.playbackParameters = baseParams
                }
                false
            }
            DriftCorrectionMode.MICRO_RATE -> {
                val speed = (baseSpeed * if (drift < 0) 1.02f else 0.98f).coerceIn(0.5f, 2.0f)
                player.playbackParameters = PlaybackParameters(speed, basePitch)
                speedResetJob?.cancel()
                speedResetJob = scope.launch {
                    delay(1200L)
                    withContext(Dispatchers.Main.immediate) {
                        runCatching {
                            val latest = stateReader()
                            val restoreSpeed = latest.playbackSpeed.coerceIn(0.5f, 2.0f)
                            val restorePitch = latest.playbackPitch.coerceIn(0.5f, 2.0f)
                            if (player.playbackParameters.speed != restoreSpeed || player.playbackParameters.pitch != restorePitch) {
                                player.playbackParameters = PlaybackParameters(restoreSpeed, restorePitch)
                            }
                        }
                    }
                }
                stateUpdater {
                    copy(
                        lastDriftCorrectionMs = drift,
                        statusMessage = "Sync adjusted (${drift}ms)"
                    )
                }
                true
            }
            DriftCorrectionMode.HARD_SEEK -> {
                val clampedTarget = expectedSyncedPos.coerceAtLeast(0L)
                player.playbackParameters = baseParams
                player.seekTo(clampedTarget)
                stateUpdater {
                    copy(
                        playbackPositionMs = clampedTarget,
                        lastDriftCorrectionMs = drift,
                        statusMessage = "Re-synced (${drift}ms)"
                    )
                }
                true
            }
        }
    }

    enum class DriftCorrectionMode { IN_SYNC, MICRO_RATE, HARD_SEEK }

    companion object {
        fun resolveDriftCorrectionMode(driftMs: Long): DriftCorrectionMode {
            val absDrift = abs(driftMs)
            return when {
                absDrift < 20L -> DriftCorrectionMode.IN_SYNC
                absDrift <= 150L -> DriftCorrectionMode.MICRO_RATE
                else -> DriftCorrectionMode.HARD_SEEK
            }
        }
    }

    fun release() {
        speedResetJob?.cancel()
        speedResetJob = null
        stopDriftCorrectionLoop()
        stopPlaybackProgressPollingLoop()
        executionHelper.release()
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                exoPlayer?.release()
            }
            exoPlayer = null
        }
    }

    private fun startPlaybackProgressPollingLoop() {
        if (playbackProgressJob?.isActive == true) return
        playbackProgressJob = scope.launch {
            while (isActive) {
                withContext(Dispatchers.Main.immediate) {
                    runCatching {
                        val player = exoPlayer ?: return@runCatching
                        val pos = player.currentPosition.coerceAtLeast(0L)
                        val dur = player.duration.takeIf { it > 0L } ?: stateReader().playbackDurationMs
                        val cur = stateReader()
                        if (pos != cur.playbackPositionMs || dur != cur.playbackDurationMs) {
                            stateUpdater {
                                copy(playbackPositionMs = pos, playbackDurationMs = dur.coerceAtLeast(0L))
                            }
                        }
                    }
                }
                delay(MultiSpeakerAudioEngine.PROGRESS_POLL_INTERVAL_MS)
                val s = stateReader()
                if (!s.isPlayingLocalMedia && !s.isStreamingRemoteFile && s.currentMediaUri == null) break
            }
        }
    }

    private fun stopPlaybackProgressPollingLoop() {
        playbackProgressJob?.cancel()
        playbackProgressJob = null
    }

    private fun startDriftCorrectionLoop() {
        if (driftCorrectionJob?.isActive == true) return
        driftCorrectionJob = scope.launch {
            var checksRun = 0
            while (isActive && stateReader().isPlayingLocalMedia && !stateReader().isStreamingRemoteFile) {
                val intervalMs = if (checksRun < 20) 1_500L else MultiSpeakerAudioEngine.DRIFT_CHECK_INTERVAL_MS
                delay(intervalMs)
                checksRun++
                if (!isActive || !stateReader().isPlayingLocalMedia) break
                withContext(Dispatchers.Main.immediate) {
                    runCatching {
                        val player = exoPlayer ?: return@runCatching
                        if (!player.isPlaying && player.playbackState != Player.STATE_READY) return@runCatching
                        val baseSpeed = stateReader().playbackSpeed.coerceIn(0.5f, 2.0f)
                        val elapsed = ((transport.getSyncedTimeMs() - syncPlaybackAnchorTimeMs).coerceAtLeast(0L) * baseSpeed).toLong()
                        val expectedPos = (syncPlaybackAnchorPositionMs + elapsed).coerceAtLeast(0L)
                        checkAndCorrectPlayerDrift(player, expectedPos)

                        val router = routerProvider()
                        val targetIds = groupCoordinator.resolveMediaSyncTargetIds()
                        val isTempBroadcast = router?.tempNearbyEngine?.state?.value?.isBroadcasting == true
                        if (router != null && ((router.health.value.isHubRole && targetIds.isNotEmpty()) || isTempBroadcast)) {
                            val s = stateReader()
                            val driftCmd = ControlPacket.MediaSyncCommand(
                                action = MediaSyncAction.SYNC_DRIFT_CHECK,
                                executeAtSyncedTimeMs = transport.getSyncedTimeMs(),
                                mediaPositionMs = player.currentPosition,
                                masterDelayMs = s.masterSpeakerDelayMs,
                                perDeviceOffsetMs = s.perDeviceOffsetsMs,
                                mediaUrl = s.currentProxyStreamUrl ?: s.currentMediaUri,
                                mediaTitle = s.currentMediaTitle,
                                senderDeviceId = localDeviceId
                            )
                            executionHelper.sendCommandToTargets(driftCmd, targetIds)
                        }
                    }
                }
            }
        }
    }

    private fun stopDriftCorrectionLoop() {
        driftCorrectionJob?.cancel()
        driftCorrectionJob = null
        speedResetJob?.cancel()
        speedResetJob = null
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                val s = stateReader()
                exoPlayer?.playbackParameters = PlaybackParameters(
                    s.playbackSpeed.coerceIn(0.5f, 2.0f),
                    s.playbackPitch.coerceIn(0.5f, 2.0f)
                )
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx)
                }
            }
        }
        return null
    }
}
