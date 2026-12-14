package com.omni.bridge

import android.content.Context
import android.media.projection.MediaProjection
import android.net.Uri
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.audio.AdaptiveSyncTuner
import com.omni.bridge.audio.BluetoothSpeakerAudioBridge
import com.omni.bridge.audio.LiveMicAndSystemCaptureEngine
import com.omni.bridge.audio.SpatialMixer
import com.omni.bridge.audio.StudioGroupCoordinator
import com.omni.bridge.audio.SynchronizedMediaPlayerController
import com.omni.bridge.audio.UdpAndBtAudioTransport
import com.omni.bridge.security.BankingAppPauseGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

data class PeerClockSyncResult(
    val peerId: String,
    val bestRttMs: Long,
    val clockOffsetMs: Long,
    val sampleCount: Int
) {
    val deviceId: String get() = peerId
    val roundTripTimeMs: Long get() = bestRttMs
    val samplesCollected: Int get() = sampleCount
}

data class AudioEngineState(
    val isCapturing: Boolean = false,
    val isLiveMicCapturing: Boolean = false,
    val isReceiving: Boolean = false,
    val isPlayingLocalMedia: Boolean = false,
    val isStreamingRemoteFile: Boolean = false,
    val isLocalVideoStream: Boolean = false,
    val isClockSyncing: Boolean = false,
    val activeGroupId: String? = null,
    val groupName: String = "",
    val activeStreamType: StudioStreamType = StudioStreamType.LOCAL_AUDIO,
    val audioShareMode: AudioShareMode = BluetoothSpeakerAudioBridge.defaultAudioShareMode(),
    val isBluetoothSpeakerModeActive: Boolean = false,
    val isGroupPasswordProtected: Boolean = false,
    val groupPassword: String = "",
    val invitedGroupPeerIds: Set<String> = emptySet(),
    val joinedGroupMemberIds: Set<String> = emptySet(),
    val mutedGroupMemberIds: Set<String> = emptySet(),
    val speakerConfigs: Map<String, SpeakerConfig> = emptyMap(),
    val ongoingGroups: List<StudioGroupSummary> = emptyList(),
    val spatialSourceX: Float = 0f,
    val spatialSourceY: Float = 0f,
    val is8dOrbitEnabled: Boolean = false,
    val localSpeakerMonitorEnabled: Boolean = true,
    val audioQualityPreset: AudioQualityPreset = AudioQualityPreset.LOSSLESS_48KHZ,
    val audioEqPreset: AudioEqPreset = AudioEqPreset.FLAT,
    val customEqBandsDb: List<Float> = listOf(0f, 0f, 0f, 0f, 0f),
    val playbackSpeed: Float = 1.0f,
    val playbackPitch: Float = 1.0f,
    val micGainBoostDb: Float = 0f,
    val incomingGroupInvite: ControlPacket.StudioGroupInvitePacket? = null,
    val activeTransportMode: AudioTransportMode = AudioTransportMode.IDLE,
    val syncedClockOffsetMs: Long = 0L,
    val bestRttMs: Long = 0L,
    val masterSpeakerDelayMs: Long = 45L,
    val actionDelayMs: Long = 60L,
    val perDeviceOffsetsMs: Map<String, Long> = emptyMap(),
    val peerClockResults: Map<String, PeerClockSyncResult> = emptyMap(),
    val expectedReadyPeerIds: Set<String> = emptySet(),
    val readyPeerIds: Set<String> = emptySet(),
    val txFramesSent: Long = 0L,
    val rxFramesPlayed: Long = 0L,
    val rxLateFramesDropped: Long = 0L,
    val senderRingBufferDepth: Int = 0,
    val jitterQueueDepth: Int = 0,
    val currentMediaTitle: String? = null,
    val currentMediaUri: String? = null,
    val currentProxyStreamUrl: String? = null,
    val playbackPositionMs: Long = 0L,
    val playbackDurationMs: Long = 0L,
    val lastDriftCorrectionMs: Long = 0L,
    val isSubtitlesEnabled: Boolean = true,
    val currentAudioTrackIndex: Int = 0,
    val availableAudioTracks: List<String> = listOf("Track 1 (Stereo)"),
    val isPausedByBankingGuard: Boolean = false,
    val statusMessage: String = "Ready"
) {
    val activeAudioTransportLabel: String get() = when (activeTransportMode) {
        AudioTransportMode.WIFI_UDP_PCM48 -> "Wi-Fi UDP 48kHz Stereo"
        AudioTransportMode.BLUETOOTH_RFCOMM_MONO16 -> "BT RFCOMM 16kHz Mono"
        AudioTransportMode.IDLE -> statusMessage
    }
    val connectionLatencyHint: String
        get() = AdaptiveSyncTuner.buildConnectionLatencyHint(activeTransportMode, bestRttMs)
    val peerClockMetrics: Map<String, PeerClockSyncResult> get() = peerClockResults
    val transmittedFrames: Long get() = txFramesSent
    val receivedFrames: Long get() = rxFramesPlayed
    val perDeviceAcousticOffsetMs: Map<String, Long> get() = perDeviceOffsetsMs
    val receiverRingBufferDepth: Int get() = jitterQueueDepth
    val loadedMediaTitle: String? get() = currentMediaTitle
    val loadedMediaUri: String? get() = currentMediaUri
    val playbackProgressFraction: Float get() = if (playbackDurationMs > 0L) (playbackPositionMs.toFloat() / playbackDurationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val hasActiveMediaOrStream: Boolean
        get() = !currentMediaUri.isNullOrBlank() ||
            isPlayingLocalMedia ||
            isStreamingRemoteFile ||
            isCapturing ||
            isLiveMicCapturing ||
            isReceiving
}

data class TimestampedAudioFrame(
    val playAtSyncedTimestampMs: Long,
    val sequence: Int,
    val pcmBytes: ByteArray,
    val sampleRateHz: Int = MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ,
    val channelCount: Int = 2
) : Comparable<TimestampedAudioFrame> {
    override fun compareTo(other: TimestampedAudioFrame): Int {
        val tsCmp = playAtSyncedTimestampMs.compareTo(other.playAtSyncedTimestampMs)
        return if (tsCmp != 0) tsCmp else sequence.compareTo(other.sequence)
    }
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TimestampedAudioFrame) return false
        return playAtSyncedTimestampMs == other.playAtSyncedTimestampMs && sequence == other.sequence &&
            sampleRateHz == other.sampleRateHz && channelCount == other.channelCount && pcmBytes.contentEquals(other.pcmBytes)
    }
    override fun hashCode(): Int {
        var r = playAtSyncedTimestampMs.hashCode()
        r = 31 * r + sequence
        r = 31 * r + pcmBytes.contentHashCode()
        r = 31 * r + sampleRateHz
        return 31 * r + channelCount
    }
}

class SenderAudioRingBuffer(capacityFrames: Int = 64) {
    private val capacity = capacityFrames.coerceAtLeast(8)
    private val queue = ArrayDeque<TimestampedAudioFrame>(capacity)
    private val lock = Any()
    fun offer(frame: TimestampedAudioFrame) = synchronized(lock) { if (queue.size >= capacity) queue.removeFirst(); queue.addLast(frame) }
    fun pollDueFrame(nowSyncedMs: Long): TimestampedAudioFrame? = synchronized(lock) {
        val head = queue.firstOrNull() ?: return null
        if (nowSyncedMs >= head.playAtSyncedTimestampMs) queue.removeFirst() else null
    }
    fun clear() = synchronized(lock) { queue.clear() }
    fun size(): Int = synchronized(lock) { queue.size }
}

class MultiSpeakerAudioEngine(
    private val context: Context,
    private val localDeviceId: String,
    private val routerProvider: () -> TransportRouter?,
    private val fileServerProvider: () -> RemoteFileAndStreamServer? = {
        routerProvider()?.fileAndStreamServer
    }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(AudioEngineState())
    val state: StateFlow<AudioEngineState> = _state.asStateFlow()

    @Volatile
    private var engineEnabled: Boolean = true

    private var routerEventsJob: Job? = null
    private var orbit8dJob: Job? = null

    private inline fun updateState(transform: AudioEngineState.() -> AudioEngineState) {
        _state.value = _state.value.transform()
    }

    internal val groupCoordinator: StudioGroupCoordinator = StudioGroupCoordinator(
        localDeviceId = localDeviceId,
        routerProvider = routerProvider,
        getSyncedTimeMs = { transport.getSyncedTimeMs() },
        stateReader = { _state.value },
        stateUpdater = { updateState(it) },
        onLocalSpeakerConfigChanged = { cfg ->
            val effectiveVol = if (cfg.isMuted || (!_state.value.localSpeakerMonitorEnabled && _state.value.activeGroupId != null && !_state.value.isReceiving)) {
                0f
            } else {
                cfg.volume.coerceIn(0f, 1f)
            }
            captureEngine.setLocalMonitorMuted(cfg.isMuted || !_state.value.localSpeakerMonitorEnabled)
            playerController.setPlayerVolume(effectiveVol)
            transport.setReceiverTrackVolume(effectiveVol)
        },
        onStartSecondaryReceiverRequested = {
            transport.startSecondaryReceiver(engineEnabled)
            transport.clockSyncController.startPeriodicClockSync(scope)
        },
        onPushLoadUrlToPeer = { peerId, proxyUrl -> playerController.pushLoadUrlToPeer(peerId, proxyUrl) },
        onAllPeersReady = { cmd -> playerController.onAllPeersReadyStartPlayback(cmd) },
        onPasswordStreamKeyChanged = { sessionId, key -> transport.configurePasswordAudioKey(sessionId, key) }
    )

    internal val transport: UdpAndBtAudioTransport = UdpAndBtAudioTransport(
        context = context, localDeviceId = localDeviceId, scope = scope,
        routerProvider = routerProvider, groupCoordinatorProvider = { groupCoordinator },
        stateReader = { _state.value }, stateUpdater = { updateState(it) }
    )

    internal val bluetoothSpeakerBridge: BluetoothSpeakerAudioBridge = BluetoothSpeakerAudioBridge(
        scope = scope,
        transport = transport,
        stateReader = { _state.value },
        stateUpdater = { updateState(it) }
    )

    internal val captureEngine: LiveMicAndSystemCaptureEngine = LiveMicAndSystemCaptureEngine(
        context = context, localDeviceId = localDeviceId, scope = scope,
        groupCoordinator = groupCoordinator, transport = transport,
        stateReader = { _state.value }, stateUpdater = { updateState(it) }
    )

    internal val playerController: SynchronizedMediaPlayerController = SynchronizedMediaPlayerController(
        context = context, localDeviceId = localDeviceId, scope = scope,
        routerProvider = routerProvider, fileServerProvider = fileServerProvider,
        groupCoordinator = groupCoordinator, transport = transport,
        stateReader = { _state.value }, stateUpdater = { updateState(it) },
        onDecodedPcmTap = { pcm, len, sr, ch ->
            if (bluetoothSpeakerBridge.isActive()) {
                bluetoothSpeakerBridge.onDecodedPcmTap(pcm, len, sr, ch)
            }
        }
    )

    init {
        BankingAppPauseGuard.registerProjectionPauseHandler { paused ->
            captureEngine.onBankingGuardPauseChanged(paused)
            val isCapturingSensitive = _state.value.isCapturing &&
                (_state.value.activeStreamType == StudioStreamType.SYSTEM_AUDIO || _state.value.activeStreamType == StudioStreamType.LIVE_MIC)
            updateState {
                copy(
                    isPausedByBankingGuard = paused && isCapturingSensitive,
                    statusMessage = if (paused && isCapturingSensitive) {
                        BankingAppPauseGuard.STATUS_PILL_TEXT
                    } else if (_state.value.activeStreamType == StudioStreamType.SYSTEM_AUDIO && _state.value.isCapturing) {
                        "Capturing 48kHz Stereo system audio & broadcasting 10ms frames"
                    } else if (_state.value.activeStreamType == StudioStreamType.LIVE_MIC && _state.value.isCapturing) {
                        "Broadcasting Live Microphone to Studio Group"
                    } else {
                        statusMessage
                    }
                )
            }
        }
    }

    fun attachToRouter() {
        if (routerEventsJob?.isActive == true) return
        val router = routerProvider() ?: return
        routerEventsJob = scope.launch {
            router.audioStreams.collect { (peerKey, inputStream, _) ->
                if (engineEnabled) {
                    startBluetoothAudioReceiver(peerKey, inputStream)
                }
            }
        }
    }

    fun setEngineEnabled(enabled: Boolean) {
        engineEnabled = enabled
        if (!enabled) {
            set8dOrbitEnabled(false)
            transport.clockSyncController.stopPeriodicClockSync()
            bluetoothSpeakerBridge.stop()
            captureEngine.stopSystemAudioCapture()
            captureEngine.stopLiveMicCapture()
            transport.stopReceiverPipeline()
            playerController.pauseForEngineDisable()
            updateState {
                copy(
                    isCapturing = false,
                    isLiveMicCapturing = false,
                    isBluetoothSpeakerModeActive = false,
                    isReceiving = false,
                    isPlayingLocalMedia = false,
                    isStreamingRemoteFile = false,
                    activeTransportMode = AudioTransportMode.IDLE,
                    statusMessage = "Audio Engine paused by Power Saver"
                )
            }
        } else {
            updateState { copy(statusMessage = "Audio Engine ready") }
        }
    }

    fun setAudioShareMode(mode: AudioShareMode) {
        updateState { copy(audioShareMode = mode) }
        if (mode != AudioShareMode.BLUETOOTH_SPEAKER && bluetoothSpeakerBridge.isActive()) {
            bluetoothSpeakerBridge.stop()
        }
    }

    fun startBluetoothSpeakerMode(mediaTitle: String? = _state.value.currentMediaTitle) {
        if (!engineEnabled) return
        if (_state.value.activeGroupId == null) {
            createStudioBroadcastGroup(
                streamType = StudioStreamType.LOCAL_AUDIO,
                mediaTitle = mediaTitle ?: "Bluetooth Speaker"
            )
        }
        bluetoothSpeakerBridge.start(mediaTitle)
    }

    fun stopBluetoothSpeakerMode() {
        bluetoothSpeakerBridge.stop()
    }

    fun setLocalSpeakerMonitorEnabled(enabled: Boolean) {
        updateState {
            copy(
                localSpeakerMonitorEnabled = enabled,
                statusMessage = if (enabled) "Host local speaker monitor ON" else "Host local speaker muted (streaming to receivers only)"
            )
        }
        val localCfg = groupCoordinator.getLocalSpeakerConfig()
        captureEngine.setLocalMonitorMuted(!enabled || localCfg.isMuted)
        playerController.setPlayerVolume(if (enabled && !localCfg.isMuted) localCfg.volume else 0f)
    }

    fun setAudioQualityPreset(preset: AudioQualityPreset) {
        updateState {
            copy(
                audioQualityPreset = preset,
                statusMessage = "Stream quality: ${preset.label}"
            )
        }
    }

    fun setAudioEqPreset(preset: AudioEqPreset) {
        transport.mixerRuntimeState.eqPreset = preset
        updateState {
            copy(
                audioEqPreset = preset,
                statusMessage = "Acoustic EQ: ${preset.label}"
            )
        }
    }

    fun setCustomEqBandDb(bandIndex: Int, gainDb: Float) {
        if (bandIndex !in 0..4) return
        val clamped = gainDb.coerceIn(-6f, 6f)
        transport.mixerRuntimeState.customEqBandsDb[bandIndex] = clamped
        updateState {
            val updated = customEqBandsDb.toMutableList()
            while (updated.size < 5) updated.add(0f)
            updated[bandIndex] = clamped
            copy(customEqBandsDb = updated)
        }
    }

    fun resetCustomEqBands() {
        transport.mixerRuntimeState.customEqBandsDb.fill(0f)
        updateState { copy(customEqBandsDb = listOf(0f, 0f, 0f, 0f, 0f)) }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        playerController.applyPlaybackSpeedAndPitch(clamped, _state.value.playbackPitch)
        updateState {
            copy(
                playbackSpeed = clamped,
                statusMessage = "Playback Speed: ${String.format("%.2fx", clamped)}"
            )
        }
    }

    fun setPlaybackPitch(pitch: Float) {
        val clamped = pitch.coerceIn(0.75f, 1.25f)
        playerController.applyPlaybackSpeedAndPitch(_state.value.playbackSpeed, clamped)
        updateState {
            copy(
                playbackPitch = clamped,
                statusMessage = "Playback Pitch: ${String.format("%.2fx", clamped)}"
            )
        }
    }

    fun setMicGainBoostDb(boostDb: Float) {
        val clamped = boostDb.coerceIn(0f, 12f)
        updateState {
            copy(
                micGainBoostDb = clamped,
                statusMessage = "Live Mic Gain Boost: +${String.format("%.1f", clamped)} dB"
            )
        }
    }

    fun getSyncedTimeMs(): Long = transport.getSyncedTimeMs()

    fun generateDefaultGroupName12Hr(): String = groupCoordinator.generateDefaultGroupName12Hr()

    fun createStudioBroadcastGroup(
        streamType: StudioStreamType,
        mediaTitle: String? = _state.value.currentMediaTitle,
        targetPeerIds: Set<String>? = null,
        isPasswordProtected: Boolean = false,
        groupPassword: String = "",
        customGroupName: String? = null
    ): String {
        val id = groupCoordinator.createBroadcastGroup(
            streamType = streamType,
            mediaTitle = mediaTitle,
            targetPeerIds = targetPeerIds,
            isPasswordProtected = isPasswordProtected,
            groupPassword = groupPassword,
            customGroupName = customGroupName
        )
        scope.launch { syncClocksWithPeers() }
        transport.clockSyncController.startPeriodicClockSync(scope)
        return id
    }

    fun createBroadcastGroup(
        streamType: StudioStreamType,
        mediaTitle: String? = _state.value.currentMediaTitle,
        targetPeerIds: Set<String>? = null,
        isPasswordProtected: Boolean = false,
        groupPassword: String = "",
        customGroupName: String? = null
    ): String = createStudioBroadcastGroup(
        streamType = streamType,
        mediaTitle = mediaTitle,
        targetPeerIds = targetPeerIds,
        isPasswordProtected = isPasswordProtected,
        groupPassword = groupPassword,
        customGroupName = customGroupName
    )

    fun renameBroadcastGroup(newName: String) = groupCoordinator.renameBroadcastGroup(newName)
    fun handleIncomingStudioGroupUpdate(packet: ControlPacket.StudioGroupUpdatePacket) =
        groupCoordinator.handleIncomingStudioGroupUpdate(packet)
    fun leaveOrCloseBroadcastGroup() {
        transport.clockSyncController.stopPeriodicClockSync()
        groupCoordinator.leaveOrCloseBroadcastGroup()
    }
    fun handleIncomingStudioGroupInvite(invite: ControlPacket.StudioGroupInvitePacket) =
        groupCoordinator.handleIncomingStudioGroupInvite(invite, engineEnabled)
    fun respondToStudioGroupInvite(
        accept: Boolean,
        enteredPassword: String = "",
        targetGroupId: String? = null
    ): Boolean {
        val ok = groupCoordinator.respondToStudioGroupInvite(accept, enteredPassword, targetGroupId)
        if (ok && accept) {
            scope.launch { syncClocksWithPeers() }
            transport.clockSyncController.startPeriodicClockSync(scope)
        }
        return ok
    }
    fun handleIncomingStudioGroupJoinResponse(response: ControlPacket.StudioGroupJoinResponsePacket) =
        groupCoordinator.handleIncomingStudioGroupJoinResponse(response)
    fun onConnectedPeersUpdated(connectedPeerIds: Set<String>) =
        groupCoordinator.onConnectedPeersUpdated(connectedPeerIds)

    fun setGroupMemberActive(peerId: String, active: Boolean) =
        groupCoordinator.setGroupMemberMuted(peerId, isMuted = !active)
    fun setGroupMemberMuted(peerId: String, isMuted: Boolean) =
        groupCoordinator.setGroupMemberMuted(peerId, isMuted)
    fun setGroupMemberVolume(peerId: String, volume: Float) =
        groupCoordinator.setGroupMemberVolume(peerId, volume)
    fun setGroupMemberPosition(peerId: String, position: SpeakerPosition) =
        groupCoordinator.setGroupMemberPosition(peerId, position)
    fun applyAutoSurroundLayout() = groupCoordinator.applyAutoSurroundLayout()
    fun handleIncomingSpeakerConfigCommand(command: ControlPacket.StudioSpeakerConfigCommand) =
        groupCoordinator.handleIncomingSpeakerConfigCommand(command)
    fun handleIncomingMemberMuteCommand(command: ControlPacket.StudioMemberMuteCommand) =
        groupCoordinator.handleIncomingMemberMuteCommand(command)

    /**
     * Updates the BeatSync 2D Virtual Room Stage source coordinates `(-1f..1f)` and dynamically
     * scales the effective output gain of every connected speaker in the room without overwriting
     * the user's manual per-device slider setting.
     */
    fun setSpatialSourcePosition(x: Float, y: Float) {
        val cx = x.coerceIn(-1f, 1f)
        val cy = y.coerceIn(-1f, 1f)
        updateState { copy(spatialSourceX = cx, spatialSourceY = cy) }

        val peers = routerProvider()?.peers?.value.orEmpty()
        val allIds = listOf(localDeviceId) + peers.map { it.deviceId }.filter { it != localDeviceId }
        allIds.forEachIndexed { idx, id ->
            val stageGain = if (cx == 0f && cy == 0f) 1f else SpatialMixer.computeSpatialStageGain(idx, allIds.size, cx, cy)
            if (id == localDeviceId) {
                transport.mixerRuntimeState.spatialStageMultiplier = stageGain
                val baseVol = groupCoordinator.getLocalSpeakerConfig().volume
                playerController.setPlayerVolume((baseVol * stageGain).coerceIn(0f, 1f))
            } else {
                groupCoordinator.applySpatialStageGainToPeer(id, stageGain)
            }
        }
    }

    /**
     * Toggles BeatSync-style 8D Rotating Audio Orbit around all connected speakers in the room.
     */
    fun set8dOrbitEnabled(enabled: Boolean) {
        orbit8dJob?.cancel()
        orbit8dJob = null
        updateState {
            copy(
                is8dOrbitEnabled = enabled,
                statusMessage = if (enabled) "8D Spatial Orbit Active — rotating sound around devices" else "8D Spatial Orbit stopped"
            )
        }
        if (enabled) {
            orbit8dJob = scope.launch {
                var angleDeg = 0.0
                while (isActive && _state.value.is8dOrbitEnabled) {
                    val rad = Math.toRadians(angleDeg)
                    val sx = (cos(rad) * 0.72).toFloat()
                    val sy = (sin(rad) * 0.72).toFloat()
                    setSpatialSourcePosition(sx, sy)
                    angleDeg = (angleDeg + 9.0) % 360.0
                    delay(180L)
                }
            }
        } else {
            setSpatialSourcePosition(0f, 0f)
        }
    }

    fun startSystemAudioCapture(mediaProjection: MediaProjection): Boolean {
        playerController.closeMediaPlayer()
        captureEngine.stopLiveMicCapture()
        val started = captureEngine.startSystemAudioCapture(mediaProjection, engineEnabled)
        if (started) {
            val tempEngine = routerProvider()?.tempNearbyEngine
            val isTempBroadcasting = tempEngine?.state?.value?.isBroadcasting == true
            if (isTempBroadcasting) {
                tempEngine?.updateBroadcastMetadata(
                    kind = com.omni.bridge.transport.TempBroadcastKind.AUDIO_SHARE,
                    title = "Cast Audio"
                )
            }
            if (_state.value.activeGroupId.isNullOrBlank()) {
                val connectedPeers = routerProvider()?.peers?.value
                    ?.filter { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
                    ?.map { it.deviceId }
                    ?.toSet()
                    .orEmpty()
                if (connectedPeers.isNotEmpty() || isTempBroadcasting) {
                    createStudioBroadcastGroup(
                        streamType = StudioStreamType.SYSTEM_AUDIO,
                        mediaTitle = "Cast Audio",
                        targetPeerIds = connectedPeers,
                        customGroupName = "Cast Audio"
                    )
                }
            }
        }
        return started
    }

    fun stopSystemAudioCapture() = captureEngine.stopSystemAudioCapture()

    fun startLiveMicCapture(enableLocalMonitor: Boolean = _state.value.localSpeakerMonitorEnabled): Boolean {
        playerController.closeMediaPlayer()
        captureEngine.stopSystemAudioCapture()
        val started = captureEngine.startLiveMicCapture(enableLocalMonitor, engineEnabled)
        if (started) {
            val tempEngine = routerProvider()?.tempNearbyEngine
            val isTempBroadcasting = tempEngine?.state?.value?.isBroadcasting == true
            if (isTempBroadcasting) {
                tempEngine?.updateBroadcastMetadata(
                    kind = com.omni.bridge.transport.TempBroadcastKind.AUDIO_SHARE,
                    title = "Live Mic"
                )
            }
            if (_state.value.activeGroupId.isNullOrBlank()) {
                val connectedPeers = routerProvider()?.peers?.value
                    ?.filter { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
                    ?.map { it.deviceId }
                    ?.toSet()
                    .orEmpty()
                if (connectedPeers.isNotEmpty() || isTempBroadcasting) {
                    createStudioBroadcastGroup(
                        streamType = StudioStreamType.LIVE_MIC,
                        mediaTitle = "Live Mic",
                        targetPeerIds = connectedPeers,
                        customGroupName = "Live Mic"
                    )
                }
            }
        }
        return started
    }

    fun stopLiveMicCapture() = captureEngine.stopLiveMicCapture()
    fun setLocalMonitorMuted(muted: Boolean) = captureEngine.setLocalMonitorMuted(muted)

    fun setMasterSpeakerDelayMs(delayMs: Long) = transport.setMasterSpeakerDelayMs(delayMs)
    fun setActionDelayMs(delayMs: Long) = transport.setActionDelayMs(delayMs)
    fun setPerDeviceAcousticOffsetMs(deviceId: String, offsetMs: Long) = transport.setPerDeviceAcousticOffsetMs(deviceId, offsetMs)
    fun applyCalibrationSettings(actionDelayMs: Long, masterSpeakerDelayMs: Long, perDeviceOffsetMap: Map<String, Long>) =
        transport.applyCalibrationSettings(actionDelayMs, masterSpeakerDelayMs, perDeviceOffsetMap)
    suspend fun syncClocksWithPeers(pingCount: Int = NTP_PING_COUNT): Map<String, PeerClockSyncResult> = transport.syncClocksWithPeers(pingCount)
    fun applyMeasuredClockOffset(offsetMs: Long, rttMs: Long = 0L) = transport.applyMeasuredClockOffset(offsetMs, rttMs)
    fun startSecondaryReceiver() = transport.startSecondaryReceiver(engineEnabled)
    fun stopReceiverPipeline() = transport.stopReceiverPipeline()
    fun startBluetoothAudioReceiver(peerKey: String, inputStream: InputStream) = transport.startBluetoothAudioReceiver(peerKey, inputStream)

    fun getOrCreateExoPlayer(): ExoPlayer = playerController.getOrCreateExoPlayer()
    fun getExoPlayerOrNull(): ExoPlayer? = playerController.getExoPlayerOrNull()
    fun setPlayerVolume(volume: Float) = playerController.setPlayerVolume(volume)
    fun playRemoteHttpStream(streamUrl: String, title: String? = null) = playerController.playRemoteHttpStream(streamUrl, title, engineEnabled)
    fun stopRemoteHttpStream() = playerController.stopRemoteHttpStream()
    fun closeMediaPlayer() = playerController.closeMediaPlayer()
    fun toggleSubtitles() = playerController.toggleSubtitles()
    fun cycleAudioTrack() = playerController.cycleAudioTrack()
    suspend fun castFileToStudio(uri: Uri, title: String? = null, isVideo: Boolean = false) {
        captureEngine.stopLiveMicCapture()
        captureEngine.stopSystemAudioCapture()
        playerController.castFileToStudio(uri, title, isVideo)
        val tempEngine = routerProvider()?.tempNearbyEngine
        if (tempEngine?.state?.value?.isBroadcasting == true) {
            tempEngine.updateBroadcastMetadata(
                kind = com.omni.bridge.transport.TempBroadcastKind.SYNC_PLAY,
                title = title ?: _state.value.currentMediaTitle
            )
        }
    }

    suspend fun prepareLocalMedia(uri: Uri, title: String? = null, isVideo: Boolean? = null) {
        captureEngine.stopLiveMicCapture()
        captureEngine.stopSystemAudioCapture()
        playerController.prepareLocalMedia(uri, title, isVideo)
        val tempEngine = routerProvider()?.tempNearbyEngine
        if (tempEngine?.state?.value?.isBroadcasting == true) {
            tempEngine.updateBroadcastMetadata(
                kind = com.omni.bridge.transport.TempBroadcastKind.SYNC_PLAY,
                title = title ?: _state.value.currentMediaTitle
            )
        }
    }

    fun seekToExactPositionMs(positionMs: Long): ControlPacket.MediaSyncCommand = playerController.seekToExactPositionMs(positionMs)
    fun skipForward10s(): ControlPacket.MediaSyncCommand = playerController.skipForward10s()
    fun skipBackward10s(): ControlPacket.MediaSyncCommand = playerController.skipBackward10s()
    fun dispatchMediaSyncCommand(action: MediaSyncAction, mediaPositionMs: Long = -1L, mediaUrl: String? = null, mediaTitle: String? = null): ControlPacket.MediaSyncCommand {
        if (action == MediaSyncAction.PLAY) {
            captureEngine.stopLiveMicCapture()
            captureEngine.stopSystemAudioCapture()
        }
        return playerController.dispatchMediaSyncCommand(action, mediaPositionMs, mediaUrl, mediaTitle)
    }
    fun handleIncomingMediaSyncCommand(command: ControlPacket.MediaSyncCommand) = playerController.handleIncomingMediaSyncCommand(command, engineEnabled)
    fun checkAndCorrectPlayerDrift(player: ExoPlayer, expectedSyncedPos: Long): Boolean = playerController.checkAndCorrectPlayerDrift(player, expectedSyncedPos)

    fun release() {
        orbit8dJob?.cancel()
        routerEventsJob?.cancel()
        transport.clockSyncController.stopPeriodicClockSync()
        captureEngine.stopSystemAudioCapture()
        captureEngine.stopLiveMicCapture()
        transport.release()
        playerController.release()
        scope.cancel()
    }

    companion object {
        const val UDP_AUDIO_PORT = 45456
        const val UDP_AUDIO_MULTICAST_GROUP = "239.255.45.56"

        const val SAMPLE_RATE_WIFI_HZ = 48_000
        const val SAMPLE_RATE_BT_HZ = 16_000
        const val FRAME_DURATION_MS = 10

        const val PCM_FRAME_BYTES_48K_STEREO = 1_920
        const val PCM_FRAME_BYTES_16K_MONO = 320
        const val AUDIO_HEADER_BYTES = 12

        const val NTP_PING_COUNT = 5
        const val NTP_PING_TIMEOUT_MS = 450L
        const val NTP_INTER_PING_DELAY_MS = 25L

        const val DRIFT_THRESHOLD_MS = 35L
        const val DRIFT_CHECK_INTERVAL_MS = 3_500L
        const val PROGRESS_POLL_INTERVAL_MS = 250L
        const val READY_FALLBACK_TIMEOUT_MS = 400L
        const val MAX_MASTER_DELAY_MS = 500L
        const val MAX_PER_DEVICE_OFFSET_MS = 300L
        const val MAX_JITTER_QUEUE_FRAMES = 96

        private val VIDEO_EXTENSIONS = listOf(".mp4", ".mkv", ".webm", ".mov", ".avi", ".m4v")

        fun isLikelyVideoTitleOrUrl(title: String?, url: String?): Boolean {
            val combined = "${title.orEmpty()} ${url.orEmpty()}".lowercase()
            return VIDEO_EXTENSIONS.any { combined.contains(it) } || combined.contains("video/")
        }

        fun formatStreamTypeLabel(type: StudioStreamType): String = when (type) {
            StudioStreamType.LOCAL_AUDIO -> "Sync Play (Audio)"
            StudioStreamType.LOCAL_VIDEO -> "Sync Play (Video)"
            StudioStreamType.LIVE_MIC -> "Live Mic"
            StudioStreamType.SYSTEM_AUDIO -> "Cast Audio"
        }

        fun encodeWireAudioFrame(playAtSyncedTimestampMs: Long, sequence: Int, pcmBytes: ByteArray): ByteArray {
            val out = ByteArray(AUDIO_HEADER_BYTES + pcmBytes.size)
            ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).apply { putLong(playAtSyncedTimestampMs); putInt(sequence); put(pcmBytes) }
            return out
        }

        fun decodeWireAudioFrame(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size, sampleRateHz: Int = SAMPLE_RATE_WIFI_HZ, channelCount: Int = 2): TimestampedAudioFrame? {
            if (length <= AUDIO_HEADER_BYTES || offset + length > buffer.size) return null
            val bb = ByteBuffer.wrap(buffer, offset, length).order(ByteOrder.BIG_ENDIAN)
            val playAt = bb.long
            val seq = bb.int
            val pcm = ByteArray(length - AUDIO_HEADER_BYTES).also { bb.get(it) }
            return TimestampedAudioFrame(playAtSyncedTimestampMs = playAt, sequence = seq, pcmBytes = pcm, sampleRateHz = sampleRateHz, channelCount = channelCount)
        }

        fun encodeBluetoothStreamFrame(playAtSyncedTimestampMs: Long, sequence: Int, pcmBytes: ByteArray): ByteArray {
            val out = ByteArray(16 + pcmBytes.size)
            ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).apply { putLong(playAtSyncedTimestampMs); putInt(sequence); putInt(pcmBytes.size); put(pcmBytes) }
            return out
        }

        fun downsample48kStereoTo16kMono(stereo48kPcm: ByteArray): ByteArray {
            val outSamples = (stereo48kPcm.size / 4) / 3
            if (outSamples <= 0) return ByteArray(0)
            val inBuf = ByteBuffer.wrap(stereo48kPcm).order(ByteOrder.LITTLE_ENDIAN)
            val outBytes = ByteArray(outSamples * 2)
            val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until outSamples) {
                var sum = 0
                for (dec in 0 until 3) { sum += (inBuf.short.toInt() + inBuf.short.toInt()) / 2 }
                outBuf.putShort((sum / 3).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
            return outBytes
        }
    }
}
