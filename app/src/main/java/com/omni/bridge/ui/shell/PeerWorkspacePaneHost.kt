package com.omni.bridge.ui.shell

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.service.AudioCaptureForegroundService
import com.omni.bridge.ui.BridgeUiState
import com.omni.bridge.ui.BridgeViewModel
import com.omni.bridge.ui.DeviceWorkspaceScreen
import com.omni.bridge.ui.onboarding.PreConnectScope

/**
 * Connects a per-peer [DeviceWorkspaceScreen] instance to [BridgeViewModel] state and actions.
 */
@Composable
fun WorkspacePaneForPeer(
    peerId: String,
    uiState: BridgeUiState,
    connectedPeers: List<PeerDeviceState>,
    viewModel: BridgeViewModel,
    showBackButton: Boolean,
    isExpanded: Boolean = false,
    onBack: () -> Unit,
    onRequestUploadFile: () -> Unit,
    onCastEntryToStudio: (RemoteFileEntry) -> Unit,
    onOpenSettingsForNotifApps: () -> Unit
) {
    val peer = connectedPeers.firstOrNull { it.deviceId == peerId }
    val savedPeer = uiState.savedPeers.firstOrNull { it.deviceId == peerId }
    val workspaces by viewModel.workspacesByPeerId.collectAsStateWithLifecycle()
    val workspace = workspaces[peerId] ?: viewModel.workspaceController.getWorkspace(peerId)
    val combinedNotifications = remember(workspace.mirroredNotifications, uiState.mirroredNotifications, peerId) {
        (workspace.mirroredNotifications + uiState.mirroredNotifications)
            .filter { !it.isRemoved && (it.sourceDeviceId.isBlank() || it.sourceDeviceId == peerId) }
            .distinctBy { it.notifKey }
            .sortedByDescending { it.timestamp }
    }
    val peerNotifications = combinedNotifications.filter { notif ->
        when (uiState.notificationFilterMode) {
            NotificationFilterMode.ALL_APPS -> true
            NotificationFilterMode.CHOOSE_APPS ->
                uiState.allowedNotificationPackages.isEmpty() ||
                    uiState.allowedNotificationPackages.contains(notif.packageName)
            NotificationFilterMode.EXCLUDE_FROM_CHOSEN ->
                !uiState.hiddenNotificationPackages.contains(notif.packageName)
            NotificationFilterMode.DISABLED -> false
        }
    }
    val peerTransfers = uiState.fileExplorer.transferRecords.filter {
        it.peerId == peerId || it.peerId.isBlank() || it.peerId == "remote"
    }
    val workspaceContext = LocalContext.current
    val walkieMicLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            runCatching { AudioCaptureForegroundService.startMicrophone(workspaceContext) }
            viewModel.toggleWalkieTalkieForPeer(peerId, hasMicPermission = true)
        }
    }

    DeviceWorkspaceScreen(
        peerId = peerId,
        peer = peer,
        savedPeer = savedPeer,
        isHubRole = uiState.isHubRole,
        topologyMode = uiState.topologyMode,
        isExpanded = isExpanded,
        health = uiState.transportHealth,
        hotspotState = uiState.transportHealth.hotspotWakeState,
        allowHotspotPasswordSharing = uiState.allowHotspotPasswordSharing,
        allowReceiverStudioBroadcast = uiState.allowReceiverStudioBroadcast,
        selectedSimSlotIndex = uiState.preferredOutgoingSimSlot,
        callState = uiState.callBridge,
        personalData = workspace.personalData,
        dismissedCommsCapabilityNotice = uiState.dismissedCommsCapabilityNotice,
        fileState = workspace.fileState.copy(
            transferRecords = peerTransfers,
            requireFileAcceptConfirmation = uiState.requireFileAcceptConfirmation
        ),
        peers = connectedPeers,
        exoPlayer = viewModel.getRemoteStreamExoPlayer(),
        playbackProgressFraction = uiState.audioEngine.playbackProgressFraction,
        mirroredNotifications = peerNotifications,
        hostFilterMode = uiState.notificationFilterMode,
        showBackButton = showBackButton,
        onBack = onBack,
        onDismissCommsNotice = { viewModel.dismissCommsCapabilityNotice() },
        onDialNumber = { num, simSlot -> viewModel.dialNumberForPeer(peerId, num, simSlot) },
        onSendSms = { addr, body, threadId, simSlot -> viewModel.sendSmsForPeer(peerId, addr, body, threadId, simSlot) },
        onSelectSmsThread = { threadId, addr -> viewModel.selectSmsThreadForPeer(peerId, threadId, addr) },
        onSyncContacts = { viewModel.syncContactsForPeer(peerId) },
        onSyncCallHistory = { viewModel.syncCallHistoryForPeer(peerId) },
        onSyncSmsThreads = { viewModel.syncSmsThreadsForPeer(peerId) },
        onLoadOlderCommsPage = { scope -> viewModel.loadOlderCommsPage(scope) },
        onCopyOtp = { viewModel.copyOtpToClipboard(it) },
        onMutateContact = { cmd -> viewModel.mutateContactForPeer(peerId, cmd) },
        onDeleteCallLog = { id -> viewModel.deleteCallLogForPeer(peerId, id) },
        onSelectSimSlotIndex = { viewModel.setPreferredOutgoingSimSlot(it) },
        onRefreshDirectory = { viewModel.openDirectoryForPeer(peerId, workspace.currentDirectoryPath) },
        onOpenDirectory = { path -> viewModel.openDirectoryForPeer(peerId, path) },
        onNavigateUp = {
            val parent = workspace.parentDirectoryPath
            if (!parent.isNullOrBlank()) {
                viewModel.openDirectoryForPeer(peerId, parent)
            }
        },
        onSelectBucketFilter = { filter -> viewModel.selectBucketFilterForPeer(peerId, filter) },
        onPlayStreamEntry = { viewModel.streamRemoteMedia(it) },
        onCloseStreamEntry = { viewModel.clearRemoteMediaStream() },
        onDownloadEntry = { entry -> viewModel.downloadEntryForPeer(peerId, entry) },
        onRequestUploadFile = onRequestUploadFile,
        onToggleRequireFileAcceptConfirmation = { viewModel.setRequireFileAcceptConfirmation(it) },
        onApproveIncomingTransfer = { viewModel.approveIncomingFileTransfer(it) },
        onCancelOrRemoveTransfer = { viewModel.cancelOrRemoveFileTransfer(it) },
        onClearCompletedTransfers = { viewModel.clearCompletedFileTransfers() },
        onTriggerTransportElevation = {
            val wokeViaBt = viewModel.wakeRemoteHotspotViaBluetooth(targetPeerKey = peerId)
            if (!wokeViaBt) {
                viewModel.requestHighBandwidthP2p()
            }
        },
        onCastEntryToStudio = onCastEntryToStudio,
        onDismissNotification = { notifKey ->
            viewModel.dismissMirroredNotification(notifKey, peerId)
        },
        onReplyNotification = { notifKey, replyText ->
            viewModel.replyMirroredNotification(notifKey, replyText, peerId)
        },
        onClearAllNotifications = {
            viewModel.clearMirroredNotificationsForPeer(peerId)
        },
        onConnectBluetooth = {
            viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                if (peer != null) {
                    viewModel.switchPeerToBluetooth(peerId)
                } else {
                    viewModel.connectSavedOrScannedPeer(peerId)
                }
            }
        },
        onEscalateWifiDirect = {
            viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                viewModel.switchPeerToWifi(peerId, preferWifiDirect = false)
            }
        },
        onEscalateHotspot = { band -> viewModel.escalateToSystemHotspot(band, peerId) },
        onAskHostHotspotPassword = { viewModel.requestHotspotPasswordFromHost(peerId) },
        onToggleBtOnHotspot = { enabled -> viewModel.setBluetoothEnabledWhileOnHotspot(enabled, peerId) },
        onToggleRemoteBackpackMode = { enabled -> viewModel.toggleRemoteBackpackMode(peerId, enabled) },
        onSetAllowHotspotPasswordSharing = { allowed -> viewModel.setAllowHotspotPasswordSharing(allowed) },
        onSetAllowReceiverStudioBroadcast = { allowed -> viewModel.setAllowReceiverStudioBroadcast(allowed) },
        onRenamePeer = { alias -> viewModel.renameSavedPeer(peerId, alias) },
        onDisconnectKeepSaved = { viewModel.disconnectPeerKeepSaved(peerId) },
        onRemovePeerPermanently = { viewModel.removeSavedPeer(peerId) },
        onSetTopologyMode = { mode -> viewModel.setTopologyMode(mode) },
        onOpenSettingsForNotifApps = onOpenSettingsForNotifApps,
        onCheckScopePermissions = { scope, action ->
            if (scope == PreConnectScope.FILES && !uiState.isHubRole) {
                action()
            } else {
                viewModel.checkPermissionsOrRun(scope, action)
            }
        },
        walkieTalkieState = uiState.walkieTalkie,
        onToggleWalkieTalkie = {
            val isStopping = uiState.walkieTalkie.isActive && uiState.walkieTalkie.activePeerId == peerId
            val isDismissingError = !uiState.walkieTalkie.isActive &&
                !uiState.walkieTalkie.isPeerTransmitting &&
                !uiState.walkieTalkie.lastError.isNullOrBlank()
            if (isStopping) {
                viewModel.toggleWalkieTalkieForPeer(peerId, hasMicPermission = true)
                if (!uiState.audioEngine.isCapturing && !uiState.audioEngine.isLiveMicCapturing) {
                    runCatching { AudioCaptureForegroundService.stop(workspaceContext) }
                }
            } else if (isDismissingError) {
                viewModel.stopWalkieTalkie()
            } else {
                val hasMicPerm = ContextCompat.checkSelfPermission(
                    workspaceContext,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMicPerm) {
                    runCatching { AudioCaptureForegroundService.startMicrophone(workspaceContext) }
                    viewModel.toggleWalkieTalkieForPeer(peerId, hasMicPermission = true)
                } else {
                    walkieMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        },
        isPeerSecurityVerified = uiState.securityTrust.pinnedPeers[peerId]?.isManuallyVerified == true,
        onOpenSecurityVerification = { viewModel.openSecurityVerificationDialog(peerId) },
        onOpenRemoteScreenDialog = { viewModel.setRemoteHostDialogVisible(true) },
        onSendRemoteInputJson = { json -> viewModel.sendRemoteInputJsonForPeer(peerId, json) },
        onSendDtmf = { digit -> viewModel.sendCallDtmf(digit) },
        onRequestHostStorageAccess = { viewModel.requestHostStoragePermission(peerId) },
        onRequestHostAccessibility = { targetPeerId -> viewModel.requestRemoteAccessibilityPermission(targetPeerId) },
        showDeviceLatencyTelemetry = uiState.showDeviceLatencyTelemetry,
        networkTelemetry = uiState.networkTelemetry,
        activeSpeakingSmsMessageId = uiState.activeSpeakingSmsMessageId,
        onSpeakSmsMessage = { msgId, sender, body ->
            viewModel.toggleSpeakSmsMessage(msgId, sender, body)
        },
        onStopSpeakingSms = { viewModel.stopVoiceAnnouncement() },
        chatHubState = uiState.deviceChatHub,
        onSelectChatFilter = { filter -> viewModel.setDeviceChatFilter(filter) },
        onReadClipboardForChat = { viewModel.readClipboardForDeviceChat() },
        onCopyChatText = { text -> viewModel.copyDeviceChatText(text) },
        onSendChatText = { text -> viewModel.sendDeviceChatText(peerId, text) },
        onSendChatMediaUris = { uris ->
            val peerName = peer?.customAliasName?.takeIf { it.isNotBlank() }
                ?: savedPeer?.customName?.takeIf { it.isNotBlank() }
                ?: peer?.deviceName
                ?: "Device"
            viewModel.sendDeviceChatMediaUris(peerId, peerName, uris)
        },
        onStartChatVoiceRecording = { viewModel.startDeviceChatVoiceRecording(peerId) },
        onStopChatVoiceRecording = { sendToPeer ->
            val peerName = peer?.customAliasName?.takeIf { it.isNotBlank() }
                ?: savedPeer?.customName?.takeIf { it.isNotBlank() }
                ?: peer?.deviceName
                ?: "Device"
            viewModel.stopDeviceChatVoiceRecording(sendToPeer, peerName)
        },
        onPlayOrPauseChatAudio = { item -> viewModel.togglePlayDeviceChatAudio(item) },
        onSaveChatItemToDownloads = { item -> viewModel.saveDeviceChatItemToDownloads(item) },
        onOpenChatForwardSheet = { item -> viewModel.requestForwardDeviceChatItem(item) },
        onDeleteChatItem = { msgId -> viewModel.deleteDeviceChatItem(peerId, msgId) },
        onDismissChatStatusBanner = { viewModel.clearDeviceChatBanner() },
        chatAutoSwitchWifiForFiles = uiState.chatAutoSwitchWifiForFiles,
        onToggleChatAutoSwitchWifi = { enabled -> viewModel.setChatAutoSwitchWifiForFiles(enabled) },
        onPulseConnectionNow = { viewModel.sendHeartbeatPulseAndRefreshStatus() },
        onSyncNotificationsNow = { viewModel.requestInstantNotificationSync(peerId) },
        appThemeMode = uiState.themeMode,
        appFontPreset = uiState.fontPreset,
        dynamicColor = uiState.dynamicColor,
        materialPalette = uiState.materialPalette
    )
}
