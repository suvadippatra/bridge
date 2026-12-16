package com.omni.bridge.ui

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.AudioEngineState
import com.omni.bridge.AudioEqPreset
import com.omni.bridge.AudioQualityPreset
import com.omni.bridge.AudioShareMode
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.SpeakerPosition
import com.omni.bridge.StudioGroupSummary
import com.omni.bridge.StudioStreamType
import com.omni.bridge.TopologyMode
import com.omni.bridge.cast.CastContentMode
import com.omni.bridge.cast.CastOperatingMode
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.cast.UniversalCastUiState
import com.omni.bridge.transport.DiscoveredTempBroadcast
import com.omni.bridge.transport.StudioBroadcastCategory
import com.omni.bridge.transport.TempBroadcastKind
import com.omni.bridge.transport.TempNearbyUiState
import com.omni.bridge.transport.UnifiedBroadcastSource
import com.omni.bridge.transport.UnifiedStudioScannerState
import com.omni.bridge.ui.components.StudioSendHubPanel
import com.omni.bridge.ui.studio.StudioCastBottomSheet
import com.omni.bridge.ui.studio.StudioCompactSendReceiveLayout
import com.omni.bridge.ui.studio.StudioCreateGroupDialog
import com.omni.bridge.ui.studio.StudioExpandedTwoPaneLayout
import com.omni.bridge.ui.studio.StudioJoinPasswordGroupDialog
import com.omni.bridge.ui.studio.StudioMixerModalBottomSheet
import com.omni.bridge.ui.studio.StudioRenameGroupDialog
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun defaultGroupName12Hr(): String {
    val fmt = SimpleDateFormat("hh:mm a", Locale.US)
    return "Group ${fmt.format(Date())}"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioSyncScreen(
    audioState: AudioEngineState,
    peers: List<PeerDeviceState>,
    localDeviceId: String = "local",
    localDeviceName: String = "This Device",
    isHubRole: Boolean = true,
    topologyMode: TopologyMode = TopologyMode.SIMULTANEOUS,
    allowReceiverStudioBroadcast: Boolean = false,
    localSpeakerMonitorEnabled: Boolean = audioState.localSpeakerMonitorEnabled,
    autoPlayOpenGroupAudio: Boolean = true,
    isExpanded: Boolean = false,
    exoPlayer: ExoPlayer? = null,
    onRequestMediaProjection: () -> Unit,
    onStopCapture: () -> Unit,
    onToggleLiveMic: () -> Unit = {},
    onToggleReceiver: () -> Unit,
    onRunNtpClockSync: () -> Unit,
    onPickLocalMedia: () -> Unit,
    onCreateBroadcastGroup: (StudioStreamType) -> Unit = {},
    onCreateBroadcastGroupWithPeers: (StudioStreamType, Set<String>) -> Unit = { type, _ ->
        onCreateBroadcastGroup(type)
    },
    onCreatePasswordBroadcastGroup: (StudioStreamType, Set<String>, Boolean, String) -> Unit = { type, peerIds, _, _ ->
        onCreateBroadcastGroupWithPeers(type, peerIds)
    },
    onCreateNamedBroadcastGroup: (StudioStreamType, Set<String>, Boolean, String, String) -> Unit = { type, peerIds, locked, pw, _ ->
        onCreatePasswordBroadcastGroup(type, peerIds, locked, pw)
    },
    onRenameBroadcastGroup: (String) -> Unit = {},
    onLeaveOrCloseGroup: () -> Unit = onToggleReceiver,
    onRespondToGroupInvite: (Boolean) -> Unit = {},
    onRespondToGroupInviteWithPassword: (Boolean, String) -> Unit = { accepted, _ ->
        onRespondToGroupInvite(accepted)
    },
    onToggleSpeakerMember: (String, Boolean) -> Unit = { _, _ -> },
    onSetSpeakerVolume: (String, Float) -> Unit = { _, _ -> },
    onSetSpeakerPosition: (String, SpeakerPosition) -> Unit = { _, _ -> },
    onApplyAutoSurround: () -> Unit = {},
    onUpdateSpatialStagePosition: (Float, Float) -> Unit = { _, _ -> },
    onToggle8dOrbit: (Boolean) -> Unit = {},
    onDispatchMediaAction: (MediaSyncAction) -> Unit,
    onSeekToPositionMs: (Long) -> Unit = { pos ->
        exoPlayer?.seekTo(pos)
        onDispatchMediaAction(MediaSyncAction.SEEK_TO)
    },
    onSeekDeltaMs: (Long) -> Unit = { delta ->
        if (delta >= 0L) onDispatchMediaAction(MediaSyncAction.SKIP_FORWARD_10S)
        else onDispatchMediaAction(MediaSyncAction.SKIP_BACKWARD_10S)
    },
    onToggleAudioTrack: () -> Unit = {},
    onToggleSubtitles: () -> Unit = {},
    onCloseMediaPlayer: () -> Unit = { onDispatchMediaAction(MediaSyncAction.STOP) },
    onSetActionDelayMs: (Long) -> Unit = {},
    onSetSpeakerDelayMs: (Long) -> Unit = {},
    onSetPeerSpeakerDelayMs: (String, Long) -> Unit = { _, _ -> },
    onSetLocalSpeakerMonitor: (Boolean) -> Unit = {},
    onSetAudioQualityPreset: (AudioQualityPreset) -> Unit = {},
    onSetAudioEqPreset: (AudioEqPreset) -> Unit = {},
    onSetCustomEqBandDb: (Int, Float) -> Unit = { _, _ -> },
    onResetCustomEqBands: () -> Unit = {},
    onSetPlaybackSpeed: (Float) -> Unit = {},
    onSetPlaybackPitch: (Float) -> Unit = {},
    onSetMicGainBoostDb: (Float) -> Unit = {},
    onSetAllowReceiverBroadcast: (Boolean) -> Unit = {},
    onSetAutoPlayOpenGroupAudio: (Boolean) -> Unit = {},
    castState: UniversalCastUiState = UniversalCastUiState(),
    onSelectCastProtocol: (CastProtocolType) -> Unit = {},
    onSelectCastContentMode: (CastContentMode) -> Unit = {},
    onToggleCastReceiverMode: (Boolean) -> Unit = {},
    onOpenCastReceiverFullScreen: () -> Unit = { onToggleCastReceiverMode(true) },
    onAttachCastReceiverSurface: (android.view.Surface?) -> Unit = {},
    onStartCastDiscovery: () -> Unit = {},
    onStartCastSender: (String, Boolean) -> Unit = { _, _ -> },
    onStartAudioCast: () -> Unit = {},
    onStartCameraMicCast: (String) -> Unit = {},
    onStopCastSender: () -> Unit = {},
    onRequestPeerCastScreen: (String) -> Unit = {},
    onRespondCastConsent: (String, Boolean) -> Unit = { _, _ -> },
    onOpenRemoteScreenDialog: () -> Unit = {},
    onShowOfflineToast: (String) -> Unit = {},
    developerDiagnosticsEnabled: Boolean = false,
    onOpenQuickDrop: () -> Unit = {},
    onOpenDocsAndPdfs: () -> Unit = {},
    tempNearbyState: TempNearbyUiState = TempNearbyUiState(),
    onStartTempBroadcast: (TempBroadcastKind, String, String) -> Unit = { _, _, _ -> },
    onStopTempBroadcast: () -> Unit = {},
    onToggleTempReceive: (Boolean) -> Unit = {},
    onJoinTempBroadcast: (DiscoveredTempBroadcast, String) -> String? = { _, _ -> null },
    onLeaveTempGuestSession: () -> Unit = {},
    studioScannerState: UnifiedStudioScannerState = UnifiedStudioScannerState(),
    onToggleStudioScan: (Boolean) -> Unit = onToggleTempReceive,
    onRefreshStudioScan: () -> Unit = { onToggleTempReceive(true); onStartCastDiscovery() },
    onSelectStudioScanCategory: (StudioBroadcastCategory) -> Unit = {},
    onConnectUnifiedSource: (UnifiedBroadcastSource, String) -> String? = { src, pw ->
        src.tempBroadcast?.let { onJoinTempBroadcast(it, pw) }
    },
    onDisconnectUnifiedSource: (UnifiedBroadcastSource) -> Unit = { src ->
        when {
            src.tempBroadcast != null -> onLeaveTempGuestSession()
            src.studioGroup != null -> onLeaveOrCloseGroup()
            src.castSink != null -> onStopCastSender()
        }
    },
    onSelectAudioShareMode: (AudioShareMode) -> Unit = {},
    onStartBluetoothSpeakerMode: () -> Unit = {},
    onStopBluetoothSpeakerMode: () -> Unit = {}
) {
    var dismissedStatusMessage by remember(audioState.statusMessage) { mutableStateOf(false) }
    var localOfflineToast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(localOfflineToast) {
        if (localOfflineToast != null) {
            delay(2200L)
            localOfflineToast = null
        }
    }

    var showCreateGroupDialog by remember { mutableStateOf(false) }
    var pendingStreamAction by remember { mutableStateOf<StudioStreamType?>(null) }
    var groupNameDraft by remember { mutableStateOf(defaultGroupName12Hr()) }
    var usePasswordInDialog by remember { mutableStateOf(false) }
    var passwordDraftInDialog by remember { mutableStateOf("") }

    var joinDialogTargetGroup by remember { mutableStateOf<StudioGroupSummary?>(null) }
    var joinPasswordInput by remember { mutableStateOf("") }

    var showRenameDialog by remember { mutableStateOf(false) }
    var renameGroupDraft by remember(audioState.groupName) { mutableStateOf(audioState.groupName) }

    var showMixerBottomSheet by remember { mutableStateOf(false) }
    var openMixerOnSpatialTab by remember { mutableStateOf(false) }
    var showCastBottomSheet by remember { mutableStateOf(false) }
    var isDesktopCastModeSelected by remember { mutableStateOf(false) }
    var studioCompactTabIsReceive by remember { mutableStateOf(false) }

    val allPeerIds = remember(peers) { peers.map { it.deviceId }.toSet() }
    val hostPermitsReceiverBroadcast = remember(topologyMode, allowReceiverStudioBroadcast, peers) {
        when (topologyMode) {
            TopologyMode.HOST, TopologyMode.SIMULTANEOUS -> true
            TopologyMode.RECEIVER -> allowReceiverStudioBroadcast ||
                peers.any { it.capabilities.allowReceiverStudioBroadcast }
        }
    }

    val ongoingGroupsList = remember(
        audioState.ongoingGroups,
        audioState.activeGroupId,
        audioState.groupName,
        audioState.incomingGroupInvite,
        audioState.activeStreamType,
        audioState.currentMediaTitle,
        audioState.isGroupPasswordProtected,
        audioState.joinedGroupMemberIds,
        localDeviceId,
        localDeviceName
    ) {
        val map = LinkedHashMap<String, StudioGroupSummary>()
        audioState.ongoingGroups.forEach { map[it.groupId] = it }
        val invite = audioState.incomingGroupInvite
        if (invite != null && !map.containsKey(invite.groupId)) {
            map[invite.groupId] = StudioGroupSummary(
                groupId = invite.groupId,
                groupName = invite.groupName.ifBlank { defaultGroupName12Hr() },
                hostDeviceId = invite.hostDeviceId,
                hostName = invite.hostName,
                streamType = invite.streamType,
                mediaTitle = invite.mediaTitle,
                isPasswordProtected = invite.isPasswordProtected,
                activeMemberCount = invite.activeMemberCount.coerceAtLeast(1),
                isJoinedOrHostedByMe = false,
                saltBase64 = invite.saltBase64,
                nonceBase64 = invite.nonceBase64
            )
        }
        val activeId = audioState.activeGroupId
        if (!activeId.isNullOrBlank() && !map.containsKey(activeId)) {
            map[activeId] = StudioGroupSummary(
                groupId = activeId,
                groupName = audioState.groupName.ifBlank { defaultGroupName12Hr() },
                hostDeviceId = localDeviceId,
                hostName = localDeviceName,
                streamType = audioState.activeStreamType,
                mediaTitle = audioState.currentMediaTitle,
                isPasswordProtected = audioState.isGroupPasswordProtected,
                activeMemberCount = audioState.joinedGroupMemberIds.size + 1,
                isJoinedOrHostedByMe = true
            )
        }
        map.values.toList()
    }

    fun startStreamOrPromptGroup(streamType: StudioStreamType) {
        if (streamType == StudioStreamType.SYSTEM_AUDIO && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val msg = "Android 10+ required for Cast Audio — use Sync Play or Live Mic"
            localOfflineToast = msg
            onShowOfflineToast(msg)
            return
        }
        if (streamType == StudioStreamType.SYSTEM_AUDIO && audioState.isCapturing && !audioState.isLiveMicCapturing) {
            onStopCapture()
            return
        }
        if (streamType == StudioStreamType.LIVE_MIC && audioState.isLiveMicCapturing) {
            onToggleLiveMic()
            return
        }
        if (audioState.activeGroupId == null && peers.isNotEmpty()) {
            pendingStreamAction = streamType
            groupNameDraft = defaultGroupName12Hr()
            usePasswordInDialog = false
            passwordDraftInDialog = ""
            showCreateGroupDialog = true
        } else {
            if (peers.isEmpty() && !tempNearbyState.isBroadcasting) {
                val nearbyKind = when (streamType) {
                    StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO -> TempBroadcastKind.SYNC_PLAY
                    StudioStreamType.LIVE_MIC, StudioStreamType.SYSTEM_AUDIO -> TempBroadcastKind.AUDIO_SHARE
                }
                val nearbyTitle = when (streamType) {
                    StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO -> "Sync Play"
                    StudioStreamType.LIVE_MIC -> "Live Mic"
                    StudioStreamType.SYSTEM_AUDIO -> "Cast Audio"
                }
                onStartTempBroadcast(nearbyKind, nearbyTitle, "")
            }
            when (streamType) {
                StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO -> onPickLocalMedia()
                StudioStreamType.LIVE_MIC -> onToggleLiveMic()
                StudioStreamType.SYSTEM_AUDIO -> onRequestMediaProjection()
            }
        }
    }

    val statusStripSummary = remember(
        audioState.activeGroupId,
        audioState.groupName,
        audioState.hasActiveMediaOrStream,
        audioState.syncedClockOffsetMs,
        peers.size,
        tempNearbyState.isBroadcasting,
        tempNearbyState.broadcastKind,
        tempNearbyState.activeGuestSession
    ) {
        when {
            tempNearbyState.activeGuestSession != null ->
                "Guest · ${tempNearbyState.activeGuestSession.hostName}"
            tempNearbyState.isBroadcasting ->
                "Nearby · ${tempNearbyState.broadcastKind.label}"
            !audioState.activeGroupId.isNullOrBlank() || audioState.hasActiveMediaOrStream -> {
                val gName = audioState.groupName.ifBlank { "Studio Live" }
                "$gName · ${audioState.syncedClockOffsetMs}ms"
            }
            peers.isNotEmpty() -> "${peers.size + 1} Speakers · ${audioState.syncedClockOffsetMs}ms"
            else -> "Studio Ready"
        }
    }

    val isCastSending = castState.mode == CastOperatingMode.SENDER_CAST ||
        castState.mode == CastOperatingMode.SENDER_MIRACAST ||
        castState.mode == CastOperatingMode.SENDER_VIRTUAL_DESKTOP

    val handleAudioShareAction: (Boolean, String) -> Unit = { nearbyOpen, passcode ->
        if (audioState.audioShareMode == AudioShareMode.BLUETOOTH_SPEAKER) {
            if (audioState.isBluetoothSpeakerModeActive) {
                onStopBluetoothSpeakerMode()
            } else {
                if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                    onStartTempBroadcast(TempBroadcastKind.AUDIO_SHARE, "BT Speaker", passcode)
                }
                onStartBluetoothSpeakerMode()
            }
        } else {
            if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                onStartTempBroadcast(TempBroadcastKind.AUDIO_SHARE, "Audio Cast", passcode)
            }
            startStreamOrPromptGroup(StudioStreamType.SYSTEM_AUDIO)
        }
    }

    val handleCameraCastAction: () -> Unit = {
        val targetIp = peers.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
            ?: castState.discoveredSinks.firstOrNull { it.ipAddress.isNotBlank() }?.ipAddress
        if (!targetIp.isNullOrBlank()) {
            onStartCameraMicCast(targetIp)
        } else {
            onSelectCastContentMode(CastContentMode.CAMERA_MIC_CAST)
            showCastBottomSheet = true
        }
    }

    val handleStopActiveBroadcast: () -> Unit = {
        if (audioState.isBluetoothSpeakerModeActive) onStopBluetoothSpeakerMode()
        if (audioState.isLiveMicCapturing) onToggleLiveMic()
        if (audioState.isCapturing) onStopCapture()
        if (tempNearbyState.isBroadcasting) onStopTempBroadcast()
        if (isCastSending) onStopCastSender()
    }

    val handleStopAndCloseMedia: () -> Unit = {
        when {
            audioState.isLiveMicCapturing -> onToggleLiveMic()
            audioState.isCapturing -> onStopCapture()
            audioState.isReceiving -> onToggleReceiver()
            else -> onCloseMediaPlayer()
        }
    }

    val handleJoinGroupClick: (StudioGroupSummary) -> Unit = { group ->
        if (group.isPasswordProtected) {
            joinPasswordInput = ""
            joinDialogTargetGroup = group
        } else {
            onRespondToGroupInviteWithPassword(true, "")
        }
    }

    val handleRenameGroupClick: (StudioGroupSummary) -> Unit = { group ->
        renameGroupDraft = group.groupName
        showRenameDialog = true
    }

    val sendHubContent: @Composable () -> Unit = {
        StudioSendHubPanel(
            audioState = audioState,
            tempNearbyState = tempNearbyState,
            isCastSending = isCastSending,
            onSelectAudioShareMode = onSelectAudioShareMode,
            onStartScreenCast = {
                val targetIp = peers.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
                if (isDesktopCastModeSelected && !targetIp.isNullOrBlank()) {
                    onStartCastSender(targetIp, true)
                } else {
                    showCastBottomSheet = true
                }
            },
            onStartAudioShare = handleAudioShareAction,
            onStartSyncPlay = { nearbyOpen, passcode ->
                if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                    onStartTempBroadcast(TempBroadcastKind.SYNC_PLAY, "Sync Play", passcode)
                }
                startStreamOrPromptGroup(StudioStreamType.LOCAL_AUDIO)
            },
            onStartStudioGroup = { nearbyOpen, passcode ->
                if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                    onStartTempBroadcast(
                        TempBroadcastKind.STUDIO_GROUP,
                        audioState.groupName.ifBlank { defaultGroupName12Hr() },
                        passcode
                    )
                }
                pendingStreamAction = null
                groupNameDraft = audioState.groupName.ifBlank { defaultGroupName12Hr() }
                usePasswordInDialog = passcode.isNotBlank() || audioState.isGroupPasswordProtected
                passwordDraftInDialog = passcode
                showCreateGroupDialog = true
            },
            onStartQuickShare = onOpenQuickDrop,
            onToggleLiveMic = { startStreamOrPromptGroup(StudioStreamType.LIVE_MIC) },
            onStopActiveBroadcast = handleStopActiveBroadcast,
            onStartCameraCast = handleCameraCastAction,
            onToggleDesktopMode = { enabled ->
                isDesktopCastModeSelected = enabled
                onSelectCastContentMode(CastContentMode.SCREEN_CAST)
            },
            isDesktopModeSelected = isDesktopCastModeSelected,
            onOpenMixerSheet = {
                openMixerOnSpatialTab = false
                showMixerBottomSheet = true
            }
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (isExpanded) {
            StudioExpandedTwoPaneLayout(
                audioState = audioState,
                peers = peers,
                localDeviceId = localDeviceId,
                hostPermitsReceiverBroadcast = hostPermitsReceiverBroadcast,
                autoPlayOpenGroupAudio = autoPlayOpenGroupAudio,
                statusStripSummary = statusStripSummary,
                exoPlayer = exoPlayer,
                tempNearbyState = tempNearbyState,
                ongoingGroupsList = ongoingGroupsList,
                studioScannerState = studioScannerState,
                castState = castState,
                developerDiagnosticsEnabled = developerDiagnosticsEnabled,
                sendHubContent = sendHubContent,
                onOpenSpeakersSheet = {
                    openMixerOnSpatialTab = true
                    showMixerBottomSheet = true
                },
                onOpenCastSheet = { showCastBottomSheet = true },
                onOpenTuneSheet = {
                    openMixerOnSpatialTab = false
                    showMixerBottomSheet = true
                },
                onSetAutoPlayOpenGroupAudio = onSetAutoPlayOpenGroupAudio,
                onRunNtpClockSync = onRunNtpClockSync,
                onDispatchMediaAction = onDispatchMediaAction,
                onSeekToPositionMs = onSeekToPositionMs,
                onSeekDeltaMs = onSeekDeltaMs,
                onToggleAudioTrack = onToggleAudioTrack,
                onToggleSubtitles = onToggleSubtitles,
                onStopAndCloseMedia = handleStopAndCloseMedia,
                onSetAudioEqPreset = onSetAudioEqPreset,
                onJoinGroupClick = handleJoinGroupClick,
                onRenameGroupClick = handleRenameGroupClick,
                onLeaveOrCloseGroupClick = onLeaveOrCloseGroup,
                onToggleStudioScan = onToggleStudioScan,
                onRefreshStudioScan = onRefreshStudioScan,
                onSelectStudioScanCategory = onSelectStudioScanCategory,
                onConnectUnifiedSource = onConnectUnifiedSource,
                onDisconnectUnifiedSource = onDisconnectUnifiedSource,
                onSelectCastProtocol = onSelectCastProtocol,
                onSelectCastContentMode = onSelectCastContentMode,
                onToggleCastReceiverMode = onToggleCastReceiverMode,
                onOpenCastReceiverFullScreen = onOpenCastReceiverFullScreen,
                onAttachCastReceiverSurface = onAttachCastReceiverSurface,
                onStartCastDiscovery = onStartCastDiscovery,
                onStartCastSender = onStartCastSender,
                onStartAudioCast = onStartAudioCast,
                onStartCameraMicCast = onStartCameraMicCast,
                onStopCastSender = onStopCastSender,
                onRequestPeerCastScreen = onRequestPeerCastScreen,
                onRespondCastConsent = onRespondCastConsent,
                onOpenRemoteScreenDialog = onOpenRemoteScreenDialog
            )
        } else {
            StudioCompactSendReceiveLayout(
                audioState = audioState,
                peers = peers,
                localDeviceId = localDeviceId,
                hostPermitsReceiverBroadcast = hostPermitsReceiverBroadcast,
                autoPlayOpenGroupAudio = autoPlayOpenGroupAudio,
                statusStripSummary = statusStripSummary,
                studioCompactTabIsReceive = studioCompactTabIsReceive,
                dismissedStatusMessage = dismissedStatusMessage,
                exoPlayer = exoPlayer,
                tempNearbyState = tempNearbyState,
                ongoingGroupsList = ongoingGroupsList,
                studioScannerState = studioScannerState,
                sendHubContent = sendHubContent,
                onSelectCompactTab = { studioCompactTabIsReceive = it },
                onDismissStatusMessage = { dismissedStatusMessage = true },
                onOpenSpeakersSheet = {
                    openMixerOnSpatialTab = true
                    showMixerBottomSheet = true
                },
                onOpenCastSheet = { showCastBottomSheet = true },
                onOpenTuneSheet = {
                    openMixerOnSpatialTab = false
                    showMixerBottomSheet = true
                },
                onSetAutoPlayOpenGroupAudio = onSetAutoPlayOpenGroupAudio,
                onRunNtpClockSync = onRunNtpClockSync,
                onDispatchMediaAction = onDispatchMediaAction,
                onSeekToPositionMs = onSeekToPositionMs,
                onSeekDeltaMs = onSeekDeltaMs,
                onToggleAudioTrack = onToggleAudioTrack,
                onToggleSubtitles = onToggleSubtitles,
                onStopAndCloseMedia = handleStopAndCloseMedia,
                onSetAudioEqPreset = onSetAudioEqPreset,
                onJoinGroupClick = handleJoinGroupClick,
                onRenameGroupClick = handleRenameGroupClick,
                onLeaveOrCloseGroupClick = onLeaveOrCloseGroup,
                onToggleStudioScan = onToggleStudioScan,
                onRefreshStudioScan = onRefreshStudioScan,
                onSelectStudioScanCategory = onSelectStudioScanCategory,
                onConnectUnifiedSource = onConnectUnifiedSource,
                onDisconnectUnifiedSource = onDisconnectUnifiedSource
            )
        }

        localOfflineToast?.let { toastText ->
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.inverseSurface,
                tonalElevation = 6.dp,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 20.dp, start = 24.dp, end = 24.dp)
                    .testTag("studio_offline_toast")
            ) {
                Text(
                    text = toastText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                )
            }
        }
    }

    if (showMixerBottomSheet) {
        StudioMixerModalBottomSheet(
            localDeviceId = localDeviceId,
            localDeviceName = localDeviceName,
            peers = peers,
            audioState = audioState,
            topologyMode = topologyMode,
            localSpeakerMonitorEnabled = localSpeakerMonitorEnabled,
            allowReceiverStudioBroadcast = allowReceiverStudioBroadcast,
            initialTabSpatial = openMixerOnSpatialTab,
            onDismiss = { showMixerBottomSheet = false },
            onSetLocalSpeakerMonitor = onSetLocalSpeakerMonitor,
            onSetAudioQualityPreset = onSetAudioQualityPreset,
            onSetAudioEqPreset = onSetAudioEqPreset,
            onSetCustomEqBandDb = onSetCustomEqBandDb,
            onResetCustomEqBands = onResetCustomEqBands,
            onSetPlaybackSpeed = onSetPlaybackSpeed,
            onSetPlaybackPitch = onSetPlaybackPitch,
            onSetMicGainBoostDb = onSetMicGainBoostDb,
            onSetAllowReceiverBroadcast = onSetAllowReceiverBroadcast,
            onToggleSpeaker = onToggleSpeakerMember,
            onSetSpeakerVolume = onSetSpeakerVolume,
            onSetSpeakerPosition = onSetSpeakerPosition,
            onSetLocalDelayMs = onSetSpeakerDelayMs,
            onSetPeerDelayMs = onSetPeerSpeakerDelayMs,
            onRunNtpClockSync = onRunNtpClockSync,
            onApplyAutoSurround = onApplyAutoSurround,
            onUpdateSpatialStagePosition = onUpdateSpatialStagePosition,
            onToggle8dOrbit = onToggle8dOrbit
        )
    }

    if (showCastBottomSheet) {
        StudioCastBottomSheet(
            castState = castState,
            peers = peers,
            developerDiagnosticsEnabled = developerDiagnosticsEnabled,
            isTempBroadcasting = tempNearbyState.isBroadcasting,
            onDismiss = { showCastBottomSheet = false },
            onSelectProtocol = onSelectCastProtocol,
            onSelectContentMode = onSelectCastContentMode,
            onToggleReceiverMode = onToggleCastReceiverMode,
            onOpenCastReceiverFullScreen = onOpenCastReceiverFullScreen,
            onAttachReceiverSurface = onAttachCastReceiverSurface,
            onStartDiscovery = onStartCastDiscovery,
            onStartCastSender = onStartCastSender,
            onStartAudioCast = onStartAudioCast,
            onStartCameraMicCast = onStartCameraMicCast,
            onStopCastSender = onStopCastSender,
            onRequestPeerScreen = onRequestPeerCastScreen,
            onRespondCastConsent = onRespondCastConsent,
            onOpenRemoteScreenDialog = onOpenRemoteScreenDialog
        )
    }

    if (showCreateGroupDialog) {
        StudioCreateGroupDialog(
            pendingStreamAction = pendingStreamAction,
            groupNameDraft = groupNameDraft,
            usePasswordInDialog = usePasswordInDialog,
            passwordDraftInDialog = passwordDraftInDialog,
            onGroupNameChange = { groupNameDraft = it },
            onUsePasswordChange = { usePasswordInDialog = it },
            onPasswordChange = { passwordDraftInDialog = it },
            onConfirm = {
                val targetMode = pendingStreamAction ?: audioState.activeStreamType
                val cleanName = groupNameDraft.trim().ifBlank { defaultGroupName12Hr() }
                onCreateNamedBroadcastGroup(
                    targetMode,
                    allPeerIds,
                    usePasswordInDialog,
                    passwordDraftInDialog,
                    cleanName
                )
                if (peers.isEmpty() && !tempNearbyState.isBroadcasting) {
                    val nearbyKind = when (pendingStreamAction) {
                        StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO -> TempBroadcastKind.SYNC_PLAY
                        StudioStreamType.LIVE_MIC, StudioStreamType.SYSTEM_AUDIO -> TempBroadcastKind.AUDIO_SHARE
                        null -> TempBroadcastKind.STUDIO_GROUP
                    }
                    onStartTempBroadcast(
                        nearbyKind,
                        cleanName,
                        if (usePasswordInDialog) passwordDraftInDialog.trim() else ""
                    )
                }
                val actionToRun = pendingStreamAction
                showCreateGroupDialog = false
                pendingStreamAction = null
                when (actionToRun) {
                    StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO -> onPickLocalMedia()
                    StudioStreamType.LIVE_MIC -> onToggleLiveMic()
                    StudioStreamType.SYSTEM_AUDIO -> onRequestMediaProjection()
                    null -> Unit
                }
            },
            onDismiss = {
                showCreateGroupDialog = false
                pendingStreamAction = null
            }
        )
    }

    val activeJoinTarget = joinDialogTargetGroup
    if (activeJoinTarget != null) {
        StudioJoinPasswordGroupDialog(
            targetGroup = activeJoinTarget,
            passwordInput = joinPasswordInput,
            onPasswordChange = { joinPasswordInput = it },
            onConfirm = {
                onRespondToGroupInviteWithPassword(true, joinPasswordInput)
                joinDialogTargetGroup = null
            },
            onDismiss = { joinDialogTargetGroup = null }
        )
    }

    if (showRenameDialog) {
        StudioRenameGroupDialog(
            renameDraft = renameGroupDraft,
            onRenameDraftChange = { renameGroupDraft = it },
            onConfirm = {
                if (renameGroupDraft.isNotBlank()) {
                    onRenameBroadcastGroup(renameGroupDraft.trim())
                    showRenameDialog = false
                }
            },
            onDismiss = { showRenameDialog = false }
        )
    }
}
