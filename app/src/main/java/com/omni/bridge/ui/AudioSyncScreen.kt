package com.omni.bridge.ui

import androidx.compose.ui.graphics.vector.rememberVectorPainter
import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.AudioEngineState
import com.omni.bridge.AudioEqPreset
import com.omni.bridge.AudioQualityPreset
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.SpeakerConfig
import com.omni.bridge.SpeakerPosition
import com.omni.bridge.StudioGroupSummary
import com.omni.bridge.StudioStreamType
import com.omni.bridge.TopologyMode
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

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
    castState: com.omni.bridge.cast.UniversalCastUiState = com.omni.bridge.cast.UniversalCastUiState(),
    onSelectCastProtocol: (com.omni.bridge.cast.CastProtocolType) -> Unit = {},
    onSelectCastContentMode: (com.omni.bridge.cast.CastContentMode) -> Unit = {},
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
    tempNearbyState: com.omni.bridge.transport.TempNearbyUiState = com.omni.bridge.transport.TempNearbyUiState(),
    onStartTempBroadcast: (com.omni.bridge.transport.TempBroadcastKind, String, String) -> Unit = { _, _, _ -> },
    onStopTempBroadcast: () -> Unit = {},
    onToggleTempReceive: (Boolean) -> Unit = {},
    onJoinTempBroadcast: (com.omni.bridge.transport.DiscoveredTempBroadcast, String) -> String? = { _, _ -> null },
    onLeaveTempGuestSession: () -> Unit = {},
    studioScannerState: com.omni.bridge.transport.UnifiedStudioScannerState =
        com.omni.bridge.transport.UnifiedStudioScannerState(),
    onToggleStudioScan: (Boolean) -> Unit = onToggleTempReceive,
    onRefreshStudioScan: () -> Unit = { onToggleTempReceive(true); onStartCastDiscovery() },
    onSelectStudioScanCategory: (com.omni.bridge.transport.StudioBroadcastCategory) -> Unit = {},
    onConnectUnifiedSource: (com.omni.bridge.transport.UnifiedBroadcastSource, String) -> String? = { src, pw ->
        src.tempBroadcast?.let { onJoinTempBroadcast(it, pw) }
    },
    onDisconnectUnifiedSource: (com.omni.bridge.transport.UnifiedBroadcastSource) -> Unit = { src ->
        when {
            src.tempBroadcast != null -> onLeaveTempGuestSession()
            src.studioGroup != null -> onLeaveOrCloseGroup()
            src.castSink != null -> onStopCastSender()
        }
    },
    onSelectAudioShareMode: (com.omni.bridge.AudioShareMode) -> Unit = {},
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
    // Studio is independent of permanent device pairing (works solo, with Temp Nearby guests, or paired peers)
    fun guardOnline(action: () -> Unit) {
        action()
    }

    // Unified Create/Start Group Popup state
    var showCreateGroupDialog by remember { mutableStateOf(false) }
    var pendingStreamAction by remember { mutableStateOf<StudioStreamType?>(null) }
    var groupNameDraft by remember { mutableStateOf(defaultGroupName12Hr()) }
    var usePasswordInDialog by remember { mutableStateOf(false) }
    var passwordDraftInDialog by remember { mutableStateOf("") }

    // Join Locked Group Password Popup state
    var joinDialogTargetGroup by remember { mutableStateOf<StudioGroupSummary?>(null) }
    var joinPasswordInput by remember { mutableStateOf("") }

    // Rename Group Popup state
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameGroupDraft by remember(audioState.groupName) { mutableStateOf(audioState.groupName) }

    // On-Demand Minimalist Pro Sheets (Speakers & 8D Mixer | Screen Cast | Audio Tuning)
    var showSpeakersBottomSheet by remember { mutableStateOf(false) }
    var showCastBottomSheet by remember { mutableStateOf(false) }
    var showTuneBottomSheet by remember { mutableStateOf(false) }
    var showLectureAudioDialog by remember { mutableStateOf(false) }
    var showListenTogetherDialog by remember { mutableStateOf(false) }

    val allPeerIds = remember(peers) { peers.map { it.deviceId }.toSet() }

    // Determine whether this device can start broadcasts:
    // - In HOST or SIMULTANEOUS mode: always allowed.
    // - In RECEIVER mode: only allowed if Host enabled `allowReceiverStudioBroadcast` (either locally or advertised by connected Host peer).
    val hostPermitsReceiverBroadcast = remember(topologyMode, allowReceiverStudioBroadcast, peers) {
        when (topologyMode) {
            TopologyMode.HOST, TopologyMode.SIMULTANEOUS -> true
            TopologyMode.RECEIVER -> allowReceiverStudioBroadcast ||
                peers.any { it.capabilities.allowReceiverStudioBroadcast }
        }
    }

    // Build combined Ongoing & Active Groups list (search-results style)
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
        // If already capturing this stream, toggle it off
        if (streamType == StudioStreamType.SYSTEM_AUDIO && audioState.isCapturing && !audioState.isLiveMicCapturing) {
            onStopCapture()
            return
        }
        if (streamType == StudioStreamType.LIVE_MIC && audioState.isLiveMicCapturing) {
            onToggleLiveMic()
            return
        }
        // Always ask Open vs Password & Group Name when starting a stream if no group is active yet
        if (audioState.activeGroupId == null && peers.isNotEmpty()) {
            pendingStreamAction = streamType
            groupNameDraft = defaultGroupName12Hr()
            usePasswordInDialog = false
            passwordDraftInDialog = ""
            showCreateGroupDialog = true
        } else {
            if (peers.isEmpty() && !tempNearbyState.isBroadcasting) {
                val nearbyKind = when (streamType) {
                    StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO ->
                        com.omni.bridge.transport.TempBroadcastKind.SYNC_PLAY
                    StudioStreamType.LIVE_MIC, StudioStreamType.SYSTEM_AUDIO ->
                        com.omni.bridge.transport.TempBroadcastKind.AUDIO_SHARE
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

    val hasPeersOrActiveStream = peers.isNotEmpty() ||
        !audioState.activeGroupId.isNullOrBlank() ||
        audioState.hasActiveMediaOrStream ||
        tempNearbyState.isBroadcasting ||
        tempNearbyState.activeGuestSession != null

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
            peers.isNotEmpty() -> {
                "${peers.size + 1} Speakers · ${audioState.syncedClockOffsetMs}ms"
            }
            else -> "Studio Ready"
        }
    }

    val deckAlpha = 1f

    // Compact mode top switcher: Send vs Receive (side-by-side on tablet/desktop)
    var studioCompactTabIsReceive by remember { mutableStateOf(false) }

    val handleAudioShareAction: (Boolean, String) -> Unit = { nearbyOpen, passcode ->
        if (audioState.audioShareMode == com.omni.bridge.AudioShareMode.BLUETOOTH_SPEAKER) {
            if (audioState.isBluetoothSpeakerModeActive) {
                onStopBluetoothSpeakerMode()
            } else {
                if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                    onStartTempBroadcast(
                        com.omni.bridge.transport.TempBroadcastKind.AUDIO_SHARE,
                        "BT Speaker",
                        passcode
                    )
                }
                onStartBluetoothSpeakerMode()
            }
        } else {
            if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                onStartTempBroadcast(
                    com.omni.bridge.transport.TempBroadcastKind.AUDIO_SHARE,
                    "Audio Cast",
                    passcode
                )
            }
            startStreamOrPromptGroup(StudioStreamType.SYSTEM_AUDIO)
        }
    }

    val handleStopActiveBroadcast: () -> Unit = {
        if (audioState.isBluetoothSpeakerModeActive) onStopBluetoothSpeakerMode()
        if (audioState.isLiveMicCapturing) onToggleLiveMic()
        if (audioState.isCapturing) onStopCapture()
        if (tempNearbyState.isBroadcasting) onStopTempBroadcast()
        if (castState.mode == com.omni.bridge.cast.CastOperatingMode.SENDER_CAST ||
            castState.mode == com.omni.bridge.cast.CastOperatingMode.SENDER_MIRACAST ||
            castState.mode == com.omni.bridge.cast.CastOperatingMode.SENDER_VIRTUAL_DESKTOP
        ) {
            onStopCastSender()
        }
    }

    val isCastSending = castState.mode == com.omni.bridge.cast.CastOperatingMode.SENDER_CAST ||
        castState.mode == com.omni.bridge.cast.CastOperatingMode.SENDER_MIRACAST ||
        castState.mode == com.omni.bridge.cast.CastOperatingMode.SENDER_VIRTUAL_DESKTOP

    Box(modifier = Modifier.fillMaxSize()) {
        val useInnerTwoColumns = isExpanded
        if (useInnerTwoColumns) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("tablet_studio_split_pane")
            ) {
                LazyColumn(
                    modifier = Modifier
                        .weight(0.52f)
                        .fillMaxSize()
                        .alpha(deckAlpha)
                        .testTag("audio_sync_screen_list"),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        StudioMinimalTopStatusStrip(
                            summaryText = statusStripSummary,
                            showSpeakersControl = peers.isNotEmpty() || audioState.is8dOrbitEnabled || tempNearbyState.isBroadcasting || tempNearbyState.activeGuestSession != null,
                            is8dActive = audioState.is8dOrbitEnabled,
                            onOpenSpeakersSheet = { showSpeakersBottomSheet = true },
                            onOpenCastSheet = { showCastBottomSheet = true },
                            onOpenTuneSheet = { showTuneBottomSheet = true }
                        )
                    }
                    item {
                        com.omni.bridge.ui.components.StudioSendHubPanel(
                            audioState = audioState,
                            tempNearbyState = tempNearbyState,
                            isCastSending = isCastSending,
                            onSelectAudioShareMode = onSelectAudioShareMode,
                            onStartScreenCast = { showCastBottomSheet = true },
                            onStartAudioShare = handleAudioShareAction,
                            onStartSyncPlay = { nearbyOpen, passcode ->
                                if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                                    onStartTempBroadcast(
                                        com.omni.bridge.transport.TempBroadcastKind.SYNC_PLAY,
                                        "Sync Play",
                                        passcode
                                    )
                                }
                                startStreamOrPromptGroup(StudioStreamType.LOCAL_AUDIO)
                            },
                            onStartStudioGroup = { nearbyOpen, passcode ->
                                if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                                    onStartTempBroadcast(
                                        com.omni.bridge.transport.TempBroadcastKind.STUDIO_GROUP,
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
                            onStopActiveBroadcast = handleStopActiveBroadcast
                        )
                    }
                    item {
                        if (hostPermitsReceiverBroadcast || peers.isEmpty()) {
                            StudioTop2x2ActionGrid(
                                audioState = audioState,
                                hasConnectedPeers = true,
                                onLivePlayClick = { startStreamOrPromptGroup(StudioStreamType.LOCAL_AUDIO) },
                                onLiveMicClick = { startStreamOrPromptGroup(StudioStreamType.LIVE_MIC) },
                                onSystemAudioClick = { startStreamOrPromptGroup(StudioStreamType.SYSTEM_AUDIO) },
                                onCreateGroupClick = {
                                    pendingStreamAction = null
                                    groupNameDraft = audioState.groupName.ifBlank { defaultGroupName12Hr() }
                                    usePasswordInDialog = audioState.isGroupPasswordProtected
                                    passwordDraftInDialog = ""
                                    showCreateGroupDialog = true
                                }
                            )
                        } else {
                            ReceiverListenerModeCard(
                                isReceiving = audioState.isReceiving,
                                autoPlayOpenGroupAudio = autoPlayOpenGroupAudio,
                                syncedClockOffsetMs = audioState.syncedClockOffsetMs,
                                onToggleAutoPlayOpenAudio = onSetAutoPlayOpenGroupAudio,
                                onRunClockSync = onRunNtpClockSync
                            )
                        }
                    }
                    if (audioState.hasActiveMediaOrStream) {
                        item {
                            SynchronizedTopMediaPlayerDeck(
                                audioState = audioState,
                                exoPlayer = exoPlayer,
                                onDispatchMediaAction = onDispatchMediaAction,
                                onSeekToPositionMs = onSeekToPositionMs,
                                onSeekDeltaMs = onSeekDeltaMs,
                                onToggleAudioTrack = onToggleAudioTrack,
                                onToggleSubtitles = onToggleSubtitles,
                                onStopAndClose = {
                                    when {
                                        audioState.isLiveMicCapturing -> onToggleLiveMic()
                                        audioState.isCapturing -> onStopCapture()
                                        audioState.isReceiving -> onToggleReceiver()
                                        else -> onCloseMediaPlayer()
                                    }
                                },
                                connectedPeers = peers,
                                tempGuestSession = tempNearbyState.activeGuestSession,
                                onResyncNow = onRunNtpClockSync
                            )
                        }
                    }
                    item {
                        StudioCasualEqPresetStrip(
                            selectedPreset = audioState.audioEqPreset,
                            onSelectPreset = onSetAudioEqPreset
                        )
                    }
                    item {
                        StudioStudentStudyCard(
                            onSendToDeskClick = onOpenQuickDrop,
                            onLectureAudioClick = { showLectureAudioDialog = true },
                            onListenTogetherClick = { showListenTogetherDialog = true },
                            onDocsAndPdfsClick = onOpenDocsAndPdfs
                        )
                    }
                    if (ongoingGroupsList.isNotEmpty()) {
                        item {
                            OngoingGroupsSearchResultsSection(
                                groups = ongoingGroupsList,
                                activeGroupId = audioState.activeGroupId,
                                localDeviceId = localDeviceId,
                                isReceiving = audioState.isReceiving,
                                isListenerOnlyMode = !hostPermitsReceiverBroadcast,
                                onJoinGroupClick = { group ->
                                    if (group.isPasswordProtected) {
                                        joinPasswordInput = ""
                                        joinDialogTargetGroup = group
                                    } else {
                                        onRespondToGroupInviteWithPassword(true, "")
                                    }
                                },
                                onRenameGroupClick = { group ->
                                    renameGroupDraft = group.groupName
                                    showRenameDialog = true
                                },
                                onLeaveOrCloseGroupClick = {
                                    onLeaveOrCloseGroup()
                                }
                            )
                        }
                    }
                }

                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                LazyColumn(
                    modifier = Modifier
                        .weight(0.48f)
                        .fillMaxSize()
                        .alpha(deckAlpha)
                        .testTag("tablet_studio_right_pane"),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        com.omni.bridge.ui.components.StudioBroadcastScannerPanel(
                            state = studioScannerState,
                            onToggleScan = onToggleStudioScan,
                            onRefreshScan = onRefreshStudioScan,
                            onSelectCategory = onSelectStudioScanCategory,
                            onConnectSource = onConnectUnifiedSource,
                            onDisconnectSource = onDisconnectUnifiedSource
                        )
                    }
                    if (hasPeersOrActiveStream) {
                        item {
                            StudioSpeakerAndSpatialAudioCard(
                                localDeviceId = localDeviceId,
                                localDeviceName = localDeviceName,
                                peers = peers,
                                audioState = audioState,
                                onToggleSpeaker = onToggleSpeakerMember,
                                onSetSpeakerVolume = onSetSpeakerVolume,
                                onSetSpeakerPosition = onSetSpeakerPosition,
                                onSetLocalDelayMs = onSetSpeakerDelayMs,
                                onSetPeerDelayMs = onSetPeerSpeakerDelayMs,
                                onRunNtpClockSync = { guardOnline { onRunNtpClockSync() } },
                                onApplyAutoSurround = onApplyAutoSurround,
                                onUpdateSpatialStagePosition = onUpdateSpatialStagePosition,
                                onToggle8dOrbit = onToggle8dOrbit
                            )
                        }
                    }
                    item {
                        com.omni.bridge.ui.cast.UniversalCastStudioCard(
                            castState = castState,
                            connectedPeers = peers,
                            developerDiagnosticsEnabled = developerDiagnosticsEnabled,
                            isTempBroadcasting = tempNearbyState.isBroadcasting,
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
                    item {
                        StudioParametersControlCard(
                            audioState = audioState,
                            topologyMode = topologyMode,
                            hasConnectedPeers = peers.isNotEmpty(),
                            localSpeakerMonitorEnabled = localSpeakerMonitorEnabled,
                            allowReceiverStudioBroadcast = allowReceiverStudioBroadcast,
                            onSetLocalSpeakerMonitor = onSetLocalSpeakerMonitor,
                            onSetAudioQualityPreset = onSetAudioQualityPreset,
                            onSetAudioEqPreset = onSetAudioEqPreset,
                            onSetCustomEqBandDb = onSetCustomEqBandDb,
                            onResetCustomEqBands = onResetCustomEqBands,
                            onSetPlaybackSpeed = onSetPlaybackSpeed,
                            onSetPlaybackPitch = onSetPlaybackPitch,
                            onSetMicGainBoostDb = onSetMicGainBoostDb,
                            onSetAllowReceiverBroadcast = onSetAllowReceiverBroadcast,
                            onRunNtpClockSync = { guardOnline { onRunNtpClockSync() } }
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(deckAlpha)
                    .testTag("audio_sync_screen_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 0. Minimalist Top Action Strip (Speakers, Cast, Tune)
                item {
                    StudioMinimalTopStatusStrip(
                        summaryText = statusStripSummary,
                        showSpeakersControl = peers.isNotEmpty() || audioState.is8dOrbitEnabled || tempNearbyState.isBroadcasting || tempNearbyState.activeGuestSession != null,
                        is8dActive = audioState.is8dOrbitEnabled,
                        onOpenSpeakersSheet = { showSpeakersBottomSheet = true },
                        onOpenCastSheet = { showCastBottomSheet = true },
                        onOpenTuneSheet = { showTuneBottomSheet = true }
                    )
                }

                // 0b. Minimalist Segmented Send | Receive Mode Switcher
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("studio_send_receive_switcher"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = !studioCompactTabIsReceive,
                            onClick = { studioCompactTabIsReceive = false },
                            label = {
                                Text(
                                    text = "Send",
                                    fontWeight = if (!studioCompactTabIsReceive) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("studio_mode_tab_send")
                        )
                        FilterChip(
                            selected = studioCompactTabIsReceive,
                            onClick = {
                                studioCompactTabIsReceive = true
                                if (!studioScannerState.isScanning) {
                                    onToggleStudioScan(true)
                                }
                            },
                            label = {
                                val badge = if (studioScannerState.totalCount > 0) " (${studioScannerState.totalCount})" else ""
                                Text(
                                    text = "Receive$badge",
                                    fontWeight = if (studioCompactTabIsReceive) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("studio_mode_tab_receive")
                        )
                    }
                }

                // 0c. Send Hub OR Android Wi-Fi-Settings-Style Broadcast Scanner
                item {
                    if (studioCompactTabIsReceive) {
                        com.omni.bridge.ui.components.StudioBroadcastScannerPanel(
                            state = studioScannerState,
                            onToggleScan = onToggleStudioScan,
                            onRefreshScan = onRefreshStudioScan,
                            onSelectCategory = onSelectStudioScanCategory,
                            onConnectSource = onConnectUnifiedSource,
                            onDisconnectSource = onDisconnectUnifiedSource
                        )
                    } else {
                        com.omni.bridge.ui.components.StudioSendHubPanel(
                            audioState = audioState,
                            tempNearbyState = tempNearbyState,
                            isCastSending = isCastSending,
                            onSelectAudioShareMode = onSelectAudioShareMode,
                            onStartScreenCast = { showCastBottomSheet = true },
                            onStartAudioShare = handleAudioShareAction,
                            onStartSyncPlay = { nearbyOpen, passcode ->
                                if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                                    onStartTempBroadcast(
                                        com.omni.bridge.transport.TempBroadcastKind.SYNC_PLAY,
                                        "Sync Play",
                                        passcode
                                    )
                                }
                                startStreamOrPromptGroup(StudioStreamType.LOCAL_AUDIO)
                            },
                            onStartStudioGroup = { nearbyOpen, passcode ->
                                if (nearbyOpen && !tempNearbyState.isBroadcasting) {
                                    onStartTempBroadcast(
                                        com.omni.bridge.transport.TempBroadcastKind.STUDIO_GROUP,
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
                            onStopActiveBroadcast = handleStopActiveBroadcast
                        )
                    }
                }

                // Optional Compact Status Banner (never displays raw URLs or multi-line blocks)
                val rawStatusMsg = audioState.statusMessage
                val statusMsg = rawStatusMsg.replace(Regex("\\(https?://[^)]+\\)"), "").trim()
                val isRoutineReady = statusMsg.isBlank() ||
                    statusMsg.equals("Ready", ignoreCase = true) ||
                    statusMsg.equals("Audio Engine ready", ignoreCase = true)
                if (!isRoutineReady && !dismissedStatusMessage) {
                    val isError = statusMsg.contains("expired", ignoreCase = true) ||
                        statusMsg.contains("incorrect", ignoreCase = true) ||
                        statusMsg.contains("rejected", ignoreCase = true) ||
                        statusMsg.contains("required", ignoreCase = true)
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("audio_status_message_banner"),
                            shape = RoundedCornerShape(18.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isError) {
                                    MaterialTheme.colorScheme.errorContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                }
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = if (isError) Icons.Default.Warning else Icons.Default.Info,
                                    contentDescription = "Status",
                                    tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = statusMsg,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { dismissedStatusMessage = true },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Dismiss",
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // 1. Top Section: Sync Play + Group + Audio Share (Always Active)
                item {
                    if (hostPermitsReceiverBroadcast || peers.isEmpty()) {
                        StudioTop2x2ActionGrid(
                            audioState = audioState,
                            hasConnectedPeers = true,
                            onLivePlayClick = { startStreamOrPromptGroup(StudioStreamType.LOCAL_AUDIO) },
                            onLiveMicClick = { startStreamOrPromptGroup(StudioStreamType.LIVE_MIC) },
                            onSystemAudioClick = { startStreamOrPromptGroup(StudioStreamType.SYSTEM_AUDIO) },
                            onCreateGroupClick = {
                                pendingStreamAction = null
                                groupNameDraft = audioState.groupName.ifBlank { defaultGroupName12Hr() }
                                usePasswordInDialog = audioState.isGroupPasswordProtected
                                passwordDraftInDialog = ""
                                showCreateGroupDialog = true
                            }
                        )
                    } else {
                        ReceiverListenerModeCard(
                            isReceiving = audioState.isReceiving,
                            autoPlayOpenGroupAudio = autoPlayOpenGroupAudio,
                            syncedClockOffsetMs = audioState.syncedClockOffsetMs,
                            onToggleAutoPlayOpenAudio = onSetAutoPlayOpenGroupAudio,
                            onRunClockSync = onRunNtpClockSync
                        )
                    }
                }

                // 2. Contextual Active Sync Play / Media Player Deck
                if (audioState.hasActiveMediaOrStream) {
                    item {
                        SynchronizedTopMediaPlayerDeck(
                            audioState = audioState,
                            exoPlayer = exoPlayer,
                            onDispatchMediaAction = onDispatchMediaAction,
                            onSeekToPositionMs = onSeekToPositionMs,
                            onSeekDeltaMs = onSeekDeltaMs,
                            onToggleAudioTrack = onToggleAudioTrack,
                            onToggleSubtitles = onToggleSubtitles,
                            onStopAndClose = {
                                when {
                                    audioState.isLiveMicCapturing -> onToggleLiveMic()
                                    audioState.isCapturing -> onStopCapture()
                                    audioState.isReceiving -> onToggleReceiver()
                                    else -> onCloseMediaPlayer()
                                }
                            },
                            connectedPeers = peers,
                            tempGuestSession = tempNearbyState.activeGuestSession,
                            onResyncNow = onRunNtpClockSync
                        )
                    }
                }

                // 2b. Casual EQ Presets (Flat, Bass, Vocal) on main surface
                item {
                    StudioCasualEqPresetStrip(
                        selectedPreset = audioState.audioEqPreset,
                        onSelectPreset = onSetAudioEqPreset
                    )
                }

                // 2c. Student Study Section right inside Studio tab
                item {
                    StudioStudentStudyCard(
                        onSendToDeskClick = onOpenQuickDrop,
                        onLectureAudioClick = { showLectureAudioDialog = true },
                        onListenTogetherClick = { showListenTogetherDialog = true },
                        onDocsAndPdfsClick = onOpenDocsAndPdfs
                    )
                }

                // 3. Ongoing & Active Groups Section
                if (ongoingGroupsList.isNotEmpty()) {
                    item {
                        OngoingGroupsSearchResultsSection(
                            groups = ongoingGroupsList,
                            activeGroupId = audioState.activeGroupId,
                            localDeviceId = localDeviceId,
                            isReceiving = audioState.isReceiving,
                            isListenerOnlyMode = !hostPermitsReceiverBroadcast,
                            onJoinGroupClick = { group ->
                                if (group.isPasswordProtected) {
                                    joinPasswordInput = ""
                                    joinDialogTargetGroup = group
                                } else {
                                    onRespondToGroupInviteWithPassword(true, "")
                                }
                            },
                            onRenameGroupClick = { group ->
                                renameGroupDraft = group.groupName
                                showRenameDialog = true
                            },
                            onLeaveOrCloseGroupClick = {
                                onLeaveOrCloseGroup()
                            }
                        )
                    }
                }
            }
        }

        // Auto-arising / auto-closing Offline Toast inside Studio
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

    if (showSpeakersBottomSheet) {
        StudioProToolModalSheet(
            title = "Speakers & 8D Mixer",
            closeDescription = "Close Speakers",
            testTag = "studio_speakers_bottom_sheet",
            onDismiss = { showSpeakersBottomSheet = false }
        ) {
            StudioSpeakerAndSpatialAudioCard(
                localDeviceId = localDeviceId,
                localDeviceName = localDeviceName,
                peers = peers,
                audioState = audioState,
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
    }

    if (showCastBottomSheet) {
        val castSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showCastBottomSheet = false },
            sheetState = castSheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.testTag("studio_cast_bottom_sheet")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp)
            ) {
                com.omni.bridge.ui.cast.UniversalCastStudioCard(
                    castState = castState,
                    connectedPeers = peers,
                    developerDiagnosticsEnabled = developerDiagnosticsEnabled,
                    isTempBroadcasting = tempNearbyState.isBroadcasting,
                    onSelectProtocol = onSelectCastProtocol,
                    onSelectContentMode = onSelectCastContentMode,
                    onToggleReceiverMode = onToggleCastReceiverMode,
                    onOpenCastReceiverFullScreen = {
                        showCastBottomSheet = false
                        onOpenCastReceiverFullScreen()
                    },
                    onAttachReceiverSurface = onAttachCastReceiverSurface,
                    onStartDiscovery = onStartCastDiscovery,
                    onStartCastSender = { ip, desktop ->
                        showCastBottomSheet = false
                        onStartCastSender(ip, desktop)
                    },
                    onStartAudioCast = {
                        showCastBottomSheet = false
                        onStartAudioCast()
                    },
                    onStartCameraMicCast = { ip ->
                        showCastBottomSheet = false
                        onStartCameraMicCast(ip)
                    },
                    onStopCastSender = onStopCastSender,
                    onRequestPeerScreen = { ip ->
                        showCastBottomSheet = false
                        onRequestPeerCastScreen(ip)
                    },
                    onRespondCastConsent = onRespondCastConsent,
                    onOpenRemoteScreenDialog = {
                        showCastBottomSheet = false
                        onOpenRemoteScreenDialog()
                    },
                    onClose = { showCastBottomSheet = false }
                )
            }
        }
    }

    if (showTuneBottomSheet) {
        StudioProToolModalSheet(
            title = "Audio Tuning",
            closeDescription = "Close Tuning",
            testTag = "studio_tune_bottom_sheet",
            onDismiss = { showTuneBottomSheet = false }
        ) {
            StudioParametersControlCard(
                audioState = audioState,
                topologyMode = topologyMode,
                hasConnectedPeers = peers.isNotEmpty(),
                localSpeakerMonitorEnabled = localSpeakerMonitorEnabled,
                allowReceiverStudioBroadcast = allowReceiverStudioBroadcast,
                onSetLocalSpeakerMonitor = onSetLocalSpeakerMonitor,
                onSetAudioQualityPreset = onSetAudioQualityPreset,
                onSetAudioEqPreset = onSetAudioEqPreset,
                onSetCustomEqBandDb = onSetCustomEqBandDb,
                onResetCustomEqBands = onResetCustomEqBands,
                onSetPlaybackSpeed = onSetPlaybackSpeed,
                onSetPlaybackPitch = onSetPlaybackPitch,
                onSetMicGainBoostDb = onSetMicGainBoostDb,
                onSetAllowReceiverBroadcast = onSetAllowReceiverBroadcast,
                onRunNtpClockSync = onRunNtpClockSync
            )
        }
    }

    // Unified Create / Start Broadcast Group Centered Dialog
    if (showCreateGroupDialog) {
        AlertDialog(
            onDismissRequest = {
                showCreateGroupDialog = false
                pendingStreamAction = null
            },
            title = {
                Text(
                    text = when (pendingStreamAction) {
                        StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO -> "Sync Play Group"
                        StudioStreamType.LIVE_MIC -> "Live Mic Group"
                        StudioStreamType.SYSTEM_AUDIO -> "Cast Audio Group"
                        null -> "Group"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("create_join_group_dialog"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = groupNameDraft,
                        onValueChange = { groupNameDraft = it },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        label = { Text("Group Name") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("studio_group_name_input")
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = !usePasswordInDialog,
                            onClick = { usePasswordInDialog = false },
                            leadingIcon = {
                                Icon(painterResource(R.drawable.ic_lock_open), contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = {
                                Text(
                                    text = "Open Group",
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("group_access_all_devices_chip")
                        )
                        FilterChip(
                            selected = usePasswordInDialog,
                            onClick = { usePasswordInDialog = true },
                            leadingIcon = {
                                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = {
                                Text(
                                    text = "Password",
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("group_access_password_chip")
                        )
                    }

                    AnimatedVisibility(visible = usePasswordInDialog) {
                        OutlinedTextField(
                            value = passwordDraftInDialog,
                            onValueChange = { passwordDraftInDialog = it },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            label = { Text("Group Password") },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("studio_group_password_input")
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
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
                                StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO ->
                                    com.omni.bridge.transport.TempBroadcastKind.SYNC_PLAY
                                StudioStreamType.LIVE_MIC, StudioStreamType.SYSTEM_AUDIO ->
                                    com.omni.bridge.transport.TempBroadcastKind.AUDIO_SHARE
                                null -> com.omni.bridge.transport.TempBroadcastKind.STUDIO_GROUP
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
                    enabled = !usePasswordInDialog || passwordDraftInDialog.isNotBlank(),
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.testTag("confirm_create_group_button")
                ) {
                    Text(
                        text = if (pendingStreamAction != null) "Start" else "Create",
                        maxLines = 1,
                        softWrap = false
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showCreateGroupDialog = false
                        pendingStreamAction = null
                    }
                ) {
                    Text("Cancel", maxLines = 1, softWrap = false)
                }
            }
        )
    }

    // Join Password-Protected Group Dialog
    val activeJoinTarget = joinDialogTargetGroup
    if (activeJoinTarget != null) {
        AlertDialog(
            onDismissRequest = { joinDialogTargetGroup = null },
            title = {
                Text(
                    text = "Join ${activeJoinTarget.groupName}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Hosted by ${activeJoinTarget.hostName}. Enter the group password to start playback:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = joinPasswordInput,
                        onValueChange = { joinPasswordInput = it },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        label = { Text("Group Password") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("incoming_invite_password_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRespondToGroupInviteWithPassword(true, joinPasswordInput)
                        joinDialogTargetGroup = null
                    },
                    enabled = joinPasswordInput.isNotBlank(),
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.testTag("accept_studio_invite_button")
                ) {
                    Text("Unlock & Join")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { joinDialogTargetGroup = null },
                    modifier = Modifier.testTag("decline_studio_invite_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    // Rename Group Popup Dialog
    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = {
                Text("Rename Group", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            },
            text = {
                OutlinedTextField(
                    value = renameGroupDraft,
                    onValueChange = { renameGroupDraft = it },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    label = { Text("New Group Name") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (renameGroupDraft.isNotBlank()) {
                            onRenameBroadcastGroup(renameGroupDraft.trim())
                            showRenameDialog = false
                        }
                    },
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    // Simple, spacious Lecture Audio Popup (Zero text cutout, only essential buttons)
    if (showLectureAudioDialog) {
        AlertDialog(
            onDismissRequest = { showLectureAudioDialog = false },
            title = {
                Text(
                    text = "Lecture Audio",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("student_lecture_audio_dialog"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = {
                            showLectureAudioDialog = false
                            startStreamOrPromptGroup(StudioStreamType.LIVE_MIC)
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("lecture_live_mic_button")
                    ) {
                        Icon(painterResource(R.drawable.ic_mic), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (audioState.isLiveMicCapturing) "Stop Live Mic" else "Start Live Mic",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            showLectureAudioDialog = false
                            startStreamOrPromptGroup(StudioStreamType.SYSTEM_AUDIO)
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("lecture_cast_audio_button")
                    ) {
                        Icon(painterResource(R.drawable.ic_graphic_eq), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (audioState.isCapturing && !audioState.isLiveMicCapturing) "Stop Cast Audio" else "Cast Lecture Audio",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { showLectureAudioDialog = false },
                    modifier = Modifier.height(44.dp)
                ) {
                    Text("Close", maxLines = 1, softWrap = false)
                }
            }
        )
    }

    // Simple, spacious Listen Together Popup (Zero text cutout, only essential buttons)
    if (showListenTogetherDialog) {
        AlertDialog(
            onDismissRequest = { showListenTogetherDialog = false },
            title = {
                Text(
                    text = "Listen Together",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("student_listen_together_dialog"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = {
                            showListenTogetherDialog = false
                            startStreamOrPromptGroup(StudioStreamType.LOCAL_AUDIO)
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("listen_together_pick_media_button")
                    ) {
                        Icon(painterResource(R.drawable.ic_play_circle_filled), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Pick Audio or Video",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    if (peers.isNotEmpty() || !audioState.activeGroupId.isNullOrBlank()) {
                        FilledTonalButton(
                            onClick = {
                                showListenTogetherDialog = false
                                pendingStreamAction = null
                                groupNameDraft = audioState.groupName.ifBlank { defaultGroupName12Hr() }
                                usePasswordInDialog = audioState.isGroupPasswordProtected
                                passwordDraftInDialog = ""
                                showCreateGroupDialog = true
                            },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("listen_together_group_button")
                        ) {
                            Icon(painterResource(R.drawable.ic_add_circle_outline), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Group",
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { showListenTogetherDialog = false },
                    modifier = Modifier.height(44.dp)
                ) {
                    Text("Close", maxLines = 1, softWrap = false)
                }
            }
        )
    }
}

/**
 * Single-line Minimalist Studio Top Status Strip with quick-launch pills for
 * Speakers & 8D Mixer, Screen Cast, and Audio Tuning.
 */
@Composable
private fun StudioMinimalTopStatusStrip(
    summaryText: String,
    showSpeakersControl: Boolean,
    is8dActive: Boolean,
    onOpenSpeakersSheet: () -> Unit,
    onOpenCastSheet: () -> Unit,
    onOpenTuneSheet: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("studio_top_status_strip"),
        horizontalArrangement = if (showSpeakersControl && summaryText.isNotBlank()) Arrangement.SpaceBetween else Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showSpeakersControl && summaryText.isNotBlank()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AnimatedVisibility(
                visible = showSpeakersControl,
                enter = fadeIn() + expandHorizontally(),
                exit = fadeOut() + shrinkHorizontally()
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (is8dActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenSpeakersSheet)
                        .testTag("studio_speakers_sheet_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_surround_sound),
                            contentDescription = "Speakers & 8D Mixer",
                            tint = if (is8dActive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Speakers",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (is8dActive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onOpenCastSheet)
                    .testTag("studio_cast_sheet_button")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_cast),
                        contentDescription = "Screen Cast",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Cast",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onOpenTuneSheet)
                    .testTag("studio_tune_sheet_button")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tune),
                        contentDescription = "Audio Tuning",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Tune",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

/**
 * Receiver Listener-Only Mode Compact Pill (shown when `topologyMode == RECEIVER` and the Host has not
 * enabled `allowReceiverStudioBroadcast`). Zero subtitle clutter.
 */
@Composable
private fun ReceiverListenerModeCard(
    isReceiving: Boolean,
    autoPlayOpenGroupAudio: Boolean,
    syncedClockOffsetMs: Long,
    onToggleAutoPlayOpenAudio: (Boolean) -> Unit,
    onRunClockSync: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("receiver_listener_mode_card"),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.secondaryContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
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
                    modifier = Modifier.size(36.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_headphones),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Text(
                    text = if (isReceiving) "Listening · ${syncedClockOffsetMs}ms · Auto-Play" else "Waiting for Host stream · Auto-Play",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Switch(
                    checked = autoPlayOpenGroupAudio,
                    onCheckedChange = onToggleAutoPlayOpenAudio,
                    modifier = Modifier.testTag("receiver_autoplay_open_audio_switch")
                )
                IconButton(
                    onClick = onRunClockSync,
                    modifier = Modifier
                        .size(38.dp)
                        .testTag("receiver_resync_clock_button")
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "Re-Sync Clock", modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

/**
 * Studio Primary Deck:
 * - Row 1: Live Play (File Sync) + Create Group (when peers connected or group active)
 * - Card 2: Audio Share containing mutually-exclusive Live Mic (Mic & Speaker) and Cast Audio (Broadcast)
 */
@Composable
private fun StudioTop2x2ActionGrid(
    audioState: AudioEngineState,
    hasConnectedPeers: Boolean = true,
    onLivePlayClick: () -> Unit,
    onLiveMicClick: () -> Unit,
    onSystemAudioClick: () -> Unit,
    onCreateGroupClick: () -> Unit
) {
    val isLiveMicActive = audioState.isLiveMicCapturing
    val isCastAudioActive = audioState.isCapturing && !audioState.isLiveMicCapturing
    val isLivePlayActive = !audioState.currentMediaTitle.isNullOrBlank() && !isLiveMicActive && !isCastAudioActive
    val isGroupActive = !audioState.activeGroupId.isNullOrBlank()
    val showCreateGroupTile = hasConnectedPeers || isGroupActive
    val supportsSystemAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Row 1: Sync Play + Group
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StudioGridTile(
                title = "Sync Play",
                icon = if (audioState.isLocalVideoStream) painterResource(R.drawable.ic_movie) else painterResource(R.drawable.ic_play_circle_filled),
                isActive = isLivePlayActive,
                onClick = onLivePlayClick,
                modifier = Modifier
                    .weight(1f)
                    .testTag("pick_local_media_button")
            )
            StudioGridTile(
                title = "Group",
                icon = painterResource(R.drawable.ic_add_circle_outline),
                isActive = isGroupActive,
                onClick = onCreateGroupClick,
                modifier = Modifier
                    .weight(1f)
                    .testTag("create_sharing_group_button")
            )
        }

        // Card 2: Audio Share (Live Mic + Cast Audio)
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("studio_audio_share_card")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Audio Share",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    if (isLiveMicActive || isCastAudioActive) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = if (isLiveMicActive) "Live Mic On" else "Casting Audio",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StudioGridTile(
                        title = "Live Mic",
                        icon = painterResource(R.drawable.ic_mic),
                        isActive = isLiveMicActive,
                        onClick = onLiveMicClick,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("toggle_live_mic_button")
                    )
                    StudioGridTile(
                        title = if (supportsSystemAudio) "Cast Audio" else "Cast Audio (10+)",
                        icon = painterResource(R.drawable.ic_graphic_eq),
                        isActive = isCastAudioActive,
                        onClick = onSystemAudioClick,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("start_capture_button")
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioStudentStudyCard(
    onSendToDeskClick: () -> Unit,
    onLectureAudioClick: () -> Unit,
    onListenTogetherClick: () -> Unit,
    onDocsAndPdfsClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("studio_student_study_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Study Tools",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = onSendToDeskClick,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("study_send_to_desk_button")
                ) {
                    Icon(painterResource(R.drawable.ic_ios_share), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Send to Desk", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                FilledTonalButton(
                    onClick = onLectureAudioClick,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("study_lecture_audio_button")
                ) {
                    Icon(painterResource(R.drawable.ic_mic), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Lecture Audio", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = onListenTogetherClick,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("study_listen_together_button")
                ) {
                    Icon(painterResource(R.drawable.ic_headphones), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Listen Sync", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                FilledTonalButton(
                    onClick = onDocsAndPdfsClick,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("study_docs_pdfs_button")
                ) {
                    Icon(painterResource(R.drawable.ic_folder_open), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Docs & PDFs", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun StudioGridTile(
    title: String,
    icon: androidx.compose.ui.graphics.painter.Painter,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(22.dp),
        color = if (isActive) {
            MaterialTheme.colorScheme.primaryContainer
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (isActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    modifier = Modifier.size(38.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = icon,
                            contentDescription = title,
                            tint = if (isActive) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (isActive) {
                AnimatedEqualizerWave(
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .width(34.dp)
                        .height(18.dp)
                )
            }
        }
    }
}

/**
 * Displays Ongoing & Active Broadcast Groups one by one like search results directly below the 2x2 grid.
 */
@Composable
private fun OngoingGroupsSearchResultsSection(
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
                            "Waiting for Host to start a broadcast group. Open groups will play automatically."
                        } else {
                            "No ongoing broadcast groups right now. Tap Sync Play, Live Mic, Cast Audio, or Group above to start."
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
                                            .size(26.dp)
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
                                Text(if (group.isPasswordProtected) "Unlock & Join" else "Join", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Studio Audio Parameters & Host Broadcast Permission Card (WP11):
 * - Play on This Host Device Too (Local Speaker Monitor switch)
 * - Stream Quality & Latency Preset (Popup Menu)
 * - Acoustic EQ Preset (Popup Menu: Flat / Bass Boost / Cinema Dialogue / Vocal Clarity)
 * - Mic Gain Boost slider (+0 dB to +12 dB)
 * - Allow Receivers to Broadcast switch (shown when device is Host)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StudioParametersControlCard(
    audioState: AudioEngineState,
    topologyMode: TopologyMode,
    hasConnectedPeers: Boolean = true,
    localSpeakerMonitorEnabled: Boolean,
    allowReceiverStudioBroadcast: Boolean,
    onSetLocalSpeakerMonitor: (Boolean) -> Unit,
    onSetAudioQualityPreset: (AudioQualityPreset) -> Unit,
    onSetAudioEqPreset: (AudioEqPreset) -> Unit,
    onSetCustomEqBandDb: (Int, Float) -> Unit,
    onResetCustomEqBands: () -> Unit,
    onSetPlaybackSpeed: (Float) -> Unit,
    onSetPlaybackPitch: (Float) -> Unit,
    onSetMicGainBoostDb: (Float) -> Unit,
    onSetAllowReceiverBroadcast: (Boolean) -> Unit,
    onRunNtpClockSync: () -> Unit
) {
    var showCustomEqSliders by remember {
        mutableStateOf(audioState.customEqBandsDb.any { kotlin.math.abs(it) >= 0.25f })
    }
    val eqBandLabels = remember { listOf("60Hz", "230Hz", "910Hz", "3.6kHz", "14kHz") }
    val speedOptions = remember { listOf(0.75f, 1.0f, 1.25f, 1.5f) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("studio_parameters_control_card"),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tune),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = if (hasConnectedPeers) "Audio Tuning & Sync" else "Audio Tuning",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                AnimatedVisibility(
                    visible = hasConnectedPeers,
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Spacer(modifier = Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onRunNtpClockSync,
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("studio_resync_clock_button")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Sync Clocks",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            // 1. Play on This Host Device Too (Peer-streaming toggle only)
            AnimatedVisibility(
                visible = hasConnectedPeers,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Play on This Host Device Too",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = localSpeakerMonitorEnabled,
                            onCheckedChange = onSetLocalSpeakerMonitor,
                            modifier = Modifier.testTag("studio_local_monitor_switch")
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }

            // 2. Stream Quality & Latency Direct Selector (No nested popup, zero truncation)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_popup_quality_preset"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Stream Quality & Latency",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AudioQualityPreset.entries.forEach { preset ->
                        val shortLabel = when (preset) {
                            AudioQualityPreset.LOSSLESS_48KHZ -> "48 kHz Lossless"
                            AudioQualityPreset.BALANCED_24KHZ -> "24 kHz Balanced"
                            AudioQualityPreset.VOICE_BT_16KHZ -> "16 kHz Voice"
                        }
                        FilterChip(
                            selected = audioState.audioQualityPreset == preset,
                            onClick = { onSetAudioQualityPreset(preset) },
                            label = {
                                Text(
                                    text = shortLabel,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag("audio_quality_${preset.name.lowercase()}")
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // 3. Acoustic Equalizer (EQ) Direct Selector + 5-Band Custom EQ Sliders
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_popup_eq_preset"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Acoustic Equalizer (EQ)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    FilledTonalButton(
                        onClick = { showCustomEqSliders = !showCustomEqSliders },
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("studio_toggle_5band_eq")
                    ) {
                        Text(
                            text = if (showCustomEqSliders) "Hide 5-Band" else "5-Band EQ",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AudioEqPreset.entries.forEach { eq ->
                        FilterChip(
                            selected = audioState.audioEqPreset == eq,
                            onClick = { onSetAudioEqPreset(eq) },
                            label = {
                                Text(
                                    text = eq.label,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag("audio_eq_${eq.name.lowercase()}")
                        )
                    }
                }

                if (showCustomEqSliders) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .testTag("studio_custom_5band_eq_section")
                    ) {
                        eqBandLabels.forEachIndexed { idx, freqLabel ->
                            val gain = audioState.customEqBandsDb.getOrElse(idx) { 0f }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = freqLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.width(46.dp)
                                )
                                Slider(
                                    value = gain,
                                    onValueChange = { onSetCustomEqBandDb(idx, it.roundToInt().toFloat()) },
                                    valueRange = -6f..6f,
                                    steps = 11,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("studio_eq_band_$idx")
                                )
                                val rounded = gain.roundToInt()
                                Text(
                                    text = if (rounded > 0) "+${rounded}dB" else "${rounded}dB",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.width(42.dp)
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = onResetCustomEqBands,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .align(Alignment.End)
                                .testTag("studio_eq_reset_bands")
                        ) {
                            Text("Reset Bands", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            // 4. Playback Speed & Pitch Controls
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_speed_pitch_section"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Playback Speed & Pitch",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    speedOptions.forEach { spd ->
                        val isSelected = kotlin.math.abs(audioState.playbackSpeed - spd) < 0.03f
                        FilterChip(
                            selected = isSelected,
                            onClick = { onSetPlaybackSpeed(spd) },
                            label = { Text("${spd}x", maxLines = 1, softWrap = false) },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag("studio_speed_${(spd * 100).roundToInt()}")
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Pitch",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = String.format(Locale.US, "%.2fx", audioState.playbackPitch),
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = audioState.playbackPitch,
                    onValueChange = { raw ->
                        val snapped = (raw * 20f).roundToInt() / 20f
                        onSetPlaybackPitch(snapped)
                    },
                    valueRange = 0.75f..1.25f,
                    steps = 9,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("studio_pitch_slider")
                )
            }

            // 5. Live Mic Gain Boost Slider
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Live Mic Voice Gain Boost",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "+${audioState.micGainBoostDb.roundToInt()} dB",
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = audioState.micGainBoostDb,
                    onValueChange = onSetMicGainBoostDb,
                    valueRange = 0f..12f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("studio_mic_gain_slider")
                )
            }

            // 6. Host Permission: Allow Receivers to Start Broadcasts (Only when hosting peers)
            AnimatedVisibility(
                visible = topologyMode == TopologyMode.HOST && hasConnectedPeers,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Allow Receivers to Start Broadcasts",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = allowReceiverStudioBroadcast,
                            onCheckedChange = onSetAllowReceiverBroadcast,
                            modifier = Modifier.testTag("studio_allow_receiver_broadcast_switch")
                        )
                    }
                }
            }
        }
    }
}

/**
 * Studio Speaker & Spatial Audio Dashboard (replaces manual Play/Pause sync slider & preset chips):
 * - Automatic low-latency connection status & Wi-Fi recommendation hint.
 * - Per-device volume sliders (0% - 100%) + Mute toggle.
 * - Per-device L / C / R / Surround positioning pills + 1-tap "Auto Surround" preset.
 * - Interactive BeatSync (`beatsync.gg`) 2D Virtual Room Stage + 8D Orbit toggle!
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StudioSpeakerAndSpatialAudioCard(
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

            // Single-line FlowRow Mixer Action Pills: Sync Clocks, Calibrate, 8D Auto-Pan, 2D Stage, Reset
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

            // Host Speaker Row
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

            // Connected Secondary Speaker Rows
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

        // L / C / R / Surround Channel Selector Pills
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

        // Per-Device Volume Slider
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

        // Per-Device Acoustic Delay Offset Slider (ms)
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

/**
 * Interactive BeatSync (`beatsync.gg`) 2D Virtual Room Stage:
 * Drag the glowing center audio source around the room to dynamically pan volume across all devices.
 */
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

                // Room stage concentric rings
                drawCircle(color = outline.copy(alpha = 0.35f), radius = maxR, center = Offset(cx, cy), style = Stroke(width = 1.5.dp.toPx()))
                drawCircle(color = outline.copy(alpha = 0.2f), radius = maxR * 0.55f, center = Offset(cx, cy), style = Stroke(width = 1.dp.toPx()))

                // Speaker nodes around the perimeter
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

                // Draggable / Orbiting Virtual Audio Source Node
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

/**
 * Shared M3 ModalBottomSheet container for Studio Pro Tools (Speakers & 8D Mixer, Universal Cast, Audio Tuning).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StudioProToolModalSheet(
    title: String,
    closeDescription: String,
    testTag: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.testTag(testTag)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 4.dp)
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(Icons.Default.Close, contentDescription = closeDescription)
                }
            }
            content()
        }
    }
}

/**
 * Casual 3-preset EQ strip (Flat, Bass, Vocal) on the main Studio surface.
 */
@Composable
private fun StudioCasualEqPresetStrip(
    selectedPreset: AudioEqPreset,
    onSelectPreset: (AudioEqPreset) -> Unit
) {
    val casualPresets = remember {
        listOf(
            AudioEqPreset.FLAT to "Flat",
            AudioEqPreset.BASS_BOOST to "Bass",
            AudioEqPreset.VOCAL_CLARITY to "Vocal"
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("studio_casual_eq_strip"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        casualPresets.forEach { (preset, label) ->
            FilterChip(
                selected = selectedPreset == preset,
                onClick = { onSelectPreset(preset) },
                label = {
                    Text(
                        text = label,
                        maxLines = 1,
                        softWrap = false
                    )
                },
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .weight(1f)
                    .testTag("studio_casual_eq_${label.lowercase()}")
            )
        }
    }
}
