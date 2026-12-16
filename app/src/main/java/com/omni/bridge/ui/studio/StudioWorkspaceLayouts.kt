package com.omni.bridge.ui.studio

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.AudioEngineState
import com.omni.bridge.AudioEqPreset
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.StudioGroupSummary
import com.omni.bridge.cast.CastContentMode
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.cast.UniversalCastUiState
import com.omni.bridge.transport.StudioBroadcastCategory
import com.omni.bridge.transport.TempNearbyUiState
import com.omni.bridge.transport.UnifiedBroadcastSource
import com.omni.bridge.transport.UnifiedStudioScannerState
import com.omni.bridge.ui.SynchronizedTopMediaPlayerDeck
import com.omni.bridge.ui.cast.UniversalCastStudioCard
import com.omni.bridge.ui.components.StudioBroadcastScannerPanel

@Composable
fun StudioExpandedTwoPaneLayout(
    audioState: AudioEngineState,
    peers: List<PeerDeviceState>,
    localDeviceId: String,
    hostPermitsReceiverBroadcast: Boolean,
    autoPlayOpenGroupAudio: Boolean,
    statusStripSummary: String,
    exoPlayer: ExoPlayer?,
    tempNearbyState: TempNearbyUiState,
    ongoingGroupsList: List<StudioGroupSummary>,
    studioScannerState: UnifiedStudioScannerState,
    castState: UniversalCastUiState,
    developerDiagnosticsEnabled: Boolean,
    sendHubContent: @Composable () -> Unit,
    onOpenSpeakersSheet: () -> Unit,
    onOpenCastSheet: () -> Unit,
    onOpenTuneSheet: () -> Unit,
    onSetAutoPlayOpenGroupAudio: (Boolean) -> Unit,
    onRunNtpClockSync: () -> Unit,
    onDispatchMediaAction: (MediaSyncAction) -> Unit,
    onSeekToPositionMs: (Long) -> Unit,
    onSeekDeltaMs: (Long) -> Unit,
    onToggleAudioTrack: () -> Unit,
    onToggleSubtitles: () -> Unit,
    onStopAndCloseMedia: () -> Unit,
    onSetAudioEqPreset: (AudioEqPreset) -> Unit,
    onJoinGroupClick: (StudioGroupSummary) -> Unit,
    onRenameGroupClick: (StudioGroupSummary) -> Unit,
    onLeaveOrCloseGroupClick: () -> Unit,
    onToggleStudioScan: (Boolean) -> Unit,
    onRefreshStudioScan: () -> Unit,
    onSelectStudioScanCategory: (StudioBroadcastCategory) -> Unit,
    onConnectUnifiedSource: (UnifiedBroadcastSource, String) -> String?,
    onDisconnectUnifiedSource: (UnifiedBroadcastSource) -> Unit,
    onSelectCastProtocol: (CastProtocolType) -> Unit,
    onSelectCastContentMode: (CastContentMode) -> Unit,
    onToggleCastReceiverMode: (Boolean) -> Unit,
    onOpenCastReceiverFullScreen: () -> Unit,
    onAttachCastReceiverSurface: (android.view.Surface?) -> Unit,
    onStartCastDiscovery: () -> Unit,
    onStartCastSender: (String, Boolean) -> Unit,
    onStartAudioCast: () -> Unit,
    onStartCameraMicCast: (String) -> Unit,
    onStopCastSender: () -> Unit,
    onRequestPeerCastScreen: (String) -> Unit,
    onRespondCastConsent: (String, Boolean) -> Unit,
    onOpenRemoteScreenDialog: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxSize()
            .testTag("tablet_studio_split_pane")
    ) {
        LazyColumn(
            modifier = Modifier
                .weight(0.52f)
                .fillMaxSize()
                .testTag("audio_sync_screen_list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                StudioMinimalTopStatusStrip(
                    summaryText = statusStripSummary,
                    showSpeakersControl = peers.isNotEmpty() || audioState.is8dOrbitEnabled ||
                        tempNearbyState.isBroadcasting || tempNearbyState.activeGuestSession != null,
                    is8dActive = audioState.is8dOrbitEnabled,
                    onOpenSpeakersSheet = onOpenSpeakersSheet,
                    onOpenCastSheet = onOpenCastSheet,
                    onOpenTuneSheet = onOpenTuneSheet
                )
            }
            item {
                if (hostPermitsReceiverBroadcast || peers.isEmpty()) {
                    sendHubContent()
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
                        onStopAndClose = onStopAndCloseMedia,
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
            if (ongoingGroupsList.isNotEmpty()) {
                item {
                    OngoingGroupsSearchResultsSection(
                        groups = ongoingGroupsList,
                        activeGroupId = audioState.activeGroupId,
                        localDeviceId = localDeviceId,
                        isReceiving = audioState.isReceiving,
                        isListenerOnlyMode = !hostPermitsReceiverBroadcast,
                        onJoinGroupClick = onJoinGroupClick,
                        onRenameGroupClick = onRenameGroupClick,
                        onLeaveOrCloseGroupClick = onLeaveOrCloseGroupClick
                    )
                }
            }
        }

        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        LazyColumn(
            modifier = Modifier
                .weight(0.48f)
                .fillMaxSize()
                .testTag("tablet_studio_right_pane"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                StudioBroadcastScannerPanel(
                    state = studioScannerState,
                    onToggleScan = onToggleStudioScan,
                    onRefreshScan = onRefreshStudioScan,
                    onSelectCategory = onSelectStudioScanCategory,
                    onConnectSource = onConnectUnifiedSource,
                    onDisconnectSource = onDisconnectUnifiedSource
                )
            }
            item {
                UniversalCastStudioCard(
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
        }
    }
}

@Composable
fun StudioCompactSendReceiveLayout(
    audioState: AudioEngineState,
    peers: List<PeerDeviceState>,
    localDeviceId: String,
    hostPermitsReceiverBroadcast: Boolean,
    autoPlayOpenGroupAudio: Boolean,
    statusStripSummary: String,
    studioCompactTabIsReceive: Boolean,
    dismissedStatusMessage: Boolean,
    exoPlayer: ExoPlayer?,
    tempNearbyState: TempNearbyUiState,
    ongoingGroupsList: List<StudioGroupSummary>,
    studioScannerState: UnifiedStudioScannerState,
    sendHubContent: @Composable () -> Unit,
    onSelectCompactTab: (Boolean) -> Unit,
    onDismissStatusMessage: () -> Unit,
    onOpenSpeakersSheet: () -> Unit,
    onOpenCastSheet: () -> Unit,
    onOpenTuneSheet: () -> Unit,
    onSetAutoPlayOpenGroupAudio: (Boolean) -> Unit,
    onRunNtpClockSync: () -> Unit,
    onDispatchMediaAction: (MediaSyncAction) -> Unit,
    onSeekToPositionMs: (Long) -> Unit,
    onSeekDeltaMs: (Long) -> Unit,
    onToggleAudioTrack: () -> Unit,
    onToggleSubtitles: () -> Unit,
    onStopAndCloseMedia: () -> Unit,
    onSetAudioEqPreset: (AudioEqPreset) -> Unit,
    onJoinGroupClick: (StudioGroupSummary) -> Unit,
    onRenameGroupClick: (StudioGroupSummary) -> Unit,
    onLeaveOrCloseGroupClick: () -> Unit,
    onToggleStudioScan: (Boolean) -> Unit,
    onRefreshStudioScan: () -> Unit,
    onSelectStudioScanCategory: (StudioBroadcastCategory) -> Unit,
    onConnectUnifiedSource: (UnifiedBroadcastSource, String) -> String?,
    onDisconnectUnifiedSource: (UnifiedBroadcastSource) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("audio_sync_screen_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            StudioMinimalTopStatusStrip(
                summaryText = statusStripSummary,
                showSpeakersControl = peers.isNotEmpty() || audioState.is8dOrbitEnabled ||
                    tempNearbyState.isBroadcasting || tempNearbyState.activeGuestSession != null,
                is8dActive = audioState.is8dOrbitEnabled,
                onOpenSpeakersSheet = onOpenSpeakersSheet,
                onOpenCastSheet = onOpenCastSheet,
                onOpenTuneSheet = onOpenTuneSheet
            )
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_send_receive_switcher"),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !studioCompactTabIsReceive,
                    onClick = { onSelectCompactTab(false) },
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
                        onSelectCompactTab(true)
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

        item {
            if (studioCompactTabIsReceive) {
                StudioBroadcastScannerPanel(
                    state = studioScannerState,
                    onToggleScan = onToggleStudioScan,
                    onRefreshScan = onRefreshStudioScan,
                    onSelectCategory = onSelectStudioScanCategory,
                    onConnectSource = onConnectUnifiedSource,
                    onDisconnectSource = onDisconnectUnifiedSource
                )
            } else if (hostPermitsReceiverBroadcast || peers.isEmpty()) {
                sendHubContent()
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

        val statusMsg = audioState.statusMessage.replace(Regex("\\(https?://[^)]+\\)"), "").trim()
        val isRoutineReady = statusMsg.isBlank() ||
            statusMsg.equals("Ready", ignoreCase = true) ||
            statusMsg.equals("Audio Engine ready", ignoreCase = true)
        if (!isRoutineReady && !dismissedStatusMessage) {
            item {
                StudioStatusMessageBanner(
                    statusMsg = statusMsg,
                    onDismiss = onDismissStatusMessage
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
                    onStopAndClose = onStopAndCloseMedia,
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

        if (ongoingGroupsList.isNotEmpty()) {
            item {
                OngoingGroupsSearchResultsSection(
                    groups = ongoingGroupsList,
                    activeGroupId = audioState.activeGroupId,
                    localDeviceId = localDeviceId,
                    isReceiving = audioState.isReceiving,
                    isListenerOnlyMode = !hostPermitsReceiverBroadcast,
                    onJoinGroupClick = onJoinGroupClick,
                    onRenameGroupClick = onRenameGroupClick,
                    onLeaveOrCloseGroupClick = onLeaveOrCloseGroupClick
                )
            }
        }
    }
}

@Composable
private fun StudioStatusMessageBanner(
    statusMsg: String,
    onDismiss: () -> Unit
) {
    val isError = statusMsg.contains("expired", ignoreCase = true) ||
        statusMsg.contains("incorrect", ignoreCase = true) ||
        statusMsg.contains("rejected", ignoreCase = true) ||
        statusMsg.contains("required", ignoreCase = true) ||
        statusMsg.contains("restricted", ignoreCase = true)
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
                onClick = onDismiss,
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
