package com.omni.bridge.ui.shell

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.CallActionType
import com.omni.bridge.CallSyncState
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.QrTransportMode
import com.omni.bridge.TransportType
import com.omni.bridge.ui.BackpackLockOverlay
import com.omni.bridge.ui.BackpackScopeMode
import com.omni.bridge.ui.BridgeUiState
import com.omni.bridge.ui.BridgeViewModel
import com.omni.bridge.ui.FullScreenCallOverlay
import com.omni.bridge.ui.NotificationMirroringDedicatedPage
import com.omni.bridge.ui.QrPairingModal
import com.omni.bridge.ui.cast.CastReceiverFullScreen
import com.omni.bridge.ui.comms.DeviceChatForwardAndExternalShareSheet
import com.omni.bridge.ui.modals.InstantDropAndClipboardSheet
import com.omni.bridge.ui.modals.RemoteActionRequestDialog
import com.omni.bridge.ui.modals.SecurityVerificationDialog
import com.omni.bridge.ui.onboarding.PreConnectPermissionSheet
import com.omni.bridge.ui.onboarding.PreConnectScope
import com.omni.bridge.ui.remote.RemoteHostAndConnectDialog
import com.omni.bridge.ui.remote.RemoteScreenViewerScreen

/**
 * Hosts all root-level modal bottom sheets, full-screen overlays, verification dialogs,
 * and floating toast banners for [com.omni.bridge.ui.OmniSyncAppUI].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoxScope.AppModalHost(
    context: Context,
    uiState: BridgeUiState,
    connectedPeers: List<PeerDeviceState>,
    activeTargetPeer: PeerDeviceState?,
    activeTransport: TransportType,
    isCallActive: Boolean,
    viewModel: BridgeViewModel,
    showQrPairingModal: Boolean,
    qrModalTransportMode: QrTransportMode,
    onDismissQrPairingModal: () -> Unit,
    onOpenQrPairingModal: () -> Unit,
    showNotificationAppFilterModal: Boolean,
    onDismissNotificationAppFilterModal: () -> Unit,
    showPeerQuickSheet: Boolean,
    onDismissPeerQuickSheet: () -> Unit,
    showBackpackQuickSheet: Boolean,
    onDismissBackpackQuickSheet: () -> Unit,
    offlineToastMessage: String?,
    onShowOfflineToast: (String) -> Unit,
    remoteHostMediaProjectionLauncher: ActivityResultLauncher<Intent>
) {
    val activeCall = uiState.callBridge.activeCall

    if (uiState.showQuickShareSheet) {
        InstantDropAndClipboardSheet(
            state = uiState.clipboardQuickShare,
            isLowBatteryGated = uiState.powerTaskGate.isLowBatteryGated,
            hasConnectedPeers = connectedPeers.isNotEmpty(),
            localIpv4 = uiState.localNode.ipAddress,
            webDropUrl = uiState.fileExplorer.webDropUrl,
            lanHttpPortalEnabled = uiState.lanHttpPortalEnabled,
            developerDiagnosticsEnabled = uiState.developerDiagnosticsEnabled,
            tempNearbyState = uiState.tempNearby,
            onStartTempBroadcast = { kind, title, passcode ->
                viewModel.startTempNearbyBroadcast(kind, title, passcode)
            },
            onStopTempBroadcast = { viewModel.stopTempNearbyBroadcast() },
            onToggleTempReceive = { enabled -> viewModel.setTempNearbyReceiving(enabled) },
            onJoinTempBroadcast = { broadcast, passcode ->
                viewModel.joinTempNearbyBroadcast(broadcast, passcode)
            },
            onLeaveTempGuestSession = { viewModel.leaveTempGuestSession() },
            connectAttempt = uiState.connectAttempt,
            onRefreshTempNearby = { viewModel.refreshNearbyDevices(null) },
            onCancelConnectAttempt = { viewModel.cancelActiveConnectAttempt() },
            onDismissConnectBanner = { viewModel.dismissConnectAttemptBanner() },
            onToggleLanHttpPortal = { enabled -> viewModel.setLanHttpPortalEnabled(enabled) },
            onDismiss = { viewModel.closeQuickShareSheet() },
            onPickQuickShareFiles = { uris -> viewModel.shareQuickFiles(uris) },
            onClearHostedQuickShare = { viewModel.clearQuickShareHosting() },
            onToggleFtpServer = { viewModel.toggleStandaloneFtpServer() },
            onShareViaBluetoothOpp = { uris -> viewModel.shareFilesViaBluetoothOpp(uris) },
            onShareViaSystemApp = { uris, text -> viewModel.shareViaSystemAppChooser(uris, text) },
            onSendClipboardNow = { text -> viewModel.sendClipboardNow(text) },
            onToggleAutoClipboardSync = { enabled -> viewModel.setAutoSyncClipboard(enabled) },
            onCopyHistoryItem = { text -> viewModel.copyClipboardHistoryEntry(text) }
        )
    }

    if (showQrPairingModal) {
        val initialConnectedCount = remember { connectedPeers.size }
        LaunchedEffect(connectedPeers.size) {
            if (connectedPeers.size > initialConnectedCount) {
                viewModel.stopCameraQrScanner()
                onDismissQrPairingModal()
            }
        }
        val activeQrPayload = uiState.localQrPairingPayload
            ?.takeIf { it.qrTransportMode == qrModalTransportMode }
            ?: viewModel.buildLocalQrPairingPayload(qrModalTransportMode)
        QrPairingModal(
            localPayload = activeQrPayload,
            isScanningCamera = uiState.isQrCameraScanning,
            scanStatus = uiState.qrScanStatus,
            isConnecting = uiState.isConnectingPeerId != null,
            isPreparingWifiGroup = uiState.isQrGroupPreparing,
            onStartCameraScan = {
                viewModel.startCameraQrScanner { payload ->
                    viewModel.stopCameraQrScanner()
                    viewModel.connectFromQrPayload(payload)
                }
            },
            onStopCameraScan = { viewModel.stopCameraQrScanner() },
            onConnectFromQrPayload = { payload ->
                viewModel.stopCameraQrScanner()
                viewModel.connectFromQrPayload(payload)
            },
            onDismiss = {
                viewModel.stopCameraQrScanner()
                onDismissQrPairingModal()
            },
            onPrepareWifiDirectQrGroup = { viewModel.prepareWifiDirectQrGroup() },
            onPrepareBluetoothQrHost = { viewModel.prepareBluetoothQrHost() },
            onBindPreviewTextureView = { viewModel.bindQrPreviewTextureView(it) },
            onRotateCameraPreview = { viewModel.rotateQrCameraPreview() },
            previewFrameBitmap = uiState.qrPreviewFrameBitmap,
            initialTransportMode = qrModalTransportMode,
            selectedRole = uiState.topologyMode
        )
    }

    if (showNotificationAppFilterModal) {
        ModalBottomSheet(
            onDismissRequest = onDismissNotificationAppFilterModal,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            NotificationMirroringDedicatedPage(
                filterMode = uiState.notificationFilterMode,
                installedApps = uiState.installedApps,
                allowedPackages = uiState.allowedNotificationPackages,
                hiddenPackages = uiState.hiddenNotificationPackages,
                isListenerConnected = uiState.isNotificationListenerConnected,
                isLoadingApps = uiState.isLoadingInstalledApps,
                isHubRole = uiState.isHubRole,
                onLoadApps = { viewModel.loadInstalledAppsForNotifications() },
                onSelectFilterMode = { viewModel.setNotificationFilterMode(it) },
                onSetAppAllowed = { pkg, allowed -> viewModel.setAppNotificationAllowed(pkg, allowed) },
                onSetAppExcluded = { pkg, excluded -> viewModel.setAppNotificationExcluded(pkg, excluded) },
                onBack = onDismissNotificationAppFilterModal
            )
        }
    }

    if (showPeerQuickSheet) {
        ModalBottomSheet(
            onDismissRequest = onDismissPeerQuickSheet,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            PeerAndBackpackQuickSheet(
                localNode = uiState.localNode,
                peers = connectedPeers,
                savedPeers = uiState.savedPeers,
                activeTransport = activeTransport,
                autoSwitchSameWifiEnabled = uiState.autoSwitchSameWifiEnabled,
                backpackScopeMode = uiState.backpackScopeMode,
                selectedHotspotBand = uiState.selectedHotspotBand,
                networkTelemetry = uiState.networkTelemetry,
                onClose = onDismissPeerQuickSheet,
                onSwitchToWifi = { targetPeerId ->
                    viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                        viewModel.switchPeerToWifi(targetPeerId, preferWifiDirect = false)
                    }
                },
                onSwitchToBluetooth = { targetPeerId ->
                    viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                        viewModel.switchPeerToBluetooth(targetPeerId)
                    }
                },
                onAutoSwitchSameWifiChange = { enabled ->
                    viewModel.setAutoSwitchSameWifiEnabled(enabled)
                },
                onWakeOrReconnectPeer = { peerId ->
                    viewModel.wakeDefaultPeerNow(peerId)
                    onDismissPeerQuickSheet()
                },
                onOpenQuickShare = {
                    onDismissPeerQuickSheet()
                    viewModel.openQuickShareSheet()
                },
                onOpenQrPairing = {
                    onDismissPeerQuickSheet()
                    onOpenQrPairingModal()
                },
                onScanNearbyDevices = {
                    onDismissPeerQuickSheet()
                    viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                        viewModel.startBluetoothDiscoveryScan()
                    }
                    viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                        viewModel.startWifiDiscoveryScan()
                    }
                },
                onSelectHotspotBand = { viewModel.setHotspotBand(it) },
                onSelectBackpackScope = { mode ->
                    if (mode == BackpackScopeMode.REMOTE && connectedPeers.isEmpty()) {
                        onShowOfflineToast("Connect a device first")
                    } else {
                        viewModel.setBackpackScopeMode(mode)
                        onDismissPeerQuickSheet()
                    }
                },
                onWakeHotspot = {
                    if (connectedPeers.isEmpty()) {
                        onShowOfflineToast("Connect a device first")
                    } else {
                        val wokeViaBt = viewModel.controlRemoteHotspotViaBluetooth(
                            enable = true,
                            band = uiState.selectedHotspotBand
                        )
                        if (!wokeViaBt) {
                            viewModel.requestHighBandwidthP2p()
                        }
                        onDismissPeerQuickSheet()
                    }
                },
                onStopHotspot = {
                    if (connectedPeers.isEmpty()) {
                        onShowOfflineToast("Connect a device first")
                    } else {
                        viewModel.controlRemoteHotspotViaBluetooth(
                            enable = false,
                            band = uiState.selectedHotspotBand
                        )
                        onDismissPeerQuickSheet()
                    }
                }
            )
        }
    }

    if (showBackpackQuickSheet && connectedPeers.isNotEmpty()) {
        ModalBottomSheet(
            onDismissRequest = onDismissBackpackQuickSheet,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            modifier = Modifier.testTag("backpack_mode_quick_sheet")
        ) {
            BackpackModeQuickSheet(
                peers = connectedPeers,
                backpackScopeMode = uiState.backpackScopeMode,
                speakerFirewallEnabled = uiState.backpackSpeakerFirewallEnabled,
                onSelectBackpackScope = { mode ->
                    viewModel.setBackpackScopeMode(mode)
                    onDismissBackpackQuickSheet()
                },
                onToggleSpeakerFirewall = { enabled ->
                    viewModel.setBackpackSpeakerFirewallEnabled(enabled)
                },
                onClose = onDismissBackpackQuickSheet
            )
        }
    }

    val shouldShowFullScreenCallOverlay = isCallActive &&
        !uiState.isCallOverlayDismissed &&
        uiState.isHubRole &&
        !uiState.callBridge.isRemoteMirroredCall
    if (shouldShowFullScreenCallOverlay) {
        FullScreenCallOverlay(
            callState = uiState.callBridge,
            onAnswer = { viewModel.sendCallAction(CallActionType.ANSWER) },
            onRejectOrHangup = {
                val cmd = if (activeCall?.state == CallSyncState.RINGING) {
                    CallActionType.REJECT
                } else {
                    CallActionType.HANGUP
                }
                viewModel.sendCallAction(cmd)
            },
            onSelectAudioRoute = { route ->
                viewModel.sendCallAction(CallActionType.SWITCH_AUDIO_ROUTE, route)
            },
            onToggleMute = {
                val cmd = if (uiState.callBridge.isMuted) CallActionType.UNMUTE else CallActionType.MUTE
                viewModel.sendCallAction(cmd)
            },
            onMinimize = { viewModel.dismissCallOverlay() },
            onToggleHold = { viewModel.toggleCallHold() },
            onSendDtmf = { digit -> viewModel.sendCallDtmf(digit) },
            onSwapCalls = { viewModel.sendCallAction(CallActionType.SWAP_CALL) },
            onMergeConference = { viewModel.sendCallAction(CallActionType.MERGE_CONFERENCE) },
            onSplitParticipant = { participantId ->
                viewModel.sendCallAction(CallActionType.SPLIT_CONFERENCE_PARTICIPANT, targetCallId = participantId)
            },
            onRemoveParticipant = { participantId ->
                viewModel.sendCallAction(CallActionType.DISCONNECT_CONFERENCE_PARTICIPANT, targetCallId = participantId)
            }
        )
    }

    val preConnectScope = uiState.preConnectScope
    if (uiState.missingPreConnectItems.isNotEmpty() && preConnectScope != null) {
        PreConnectPermissionSheet(
            scopeTitle = preConnectScope.title,
            missingItems = uiState.missingPreConnectItems,
            onRecheckRequirements = { viewModel.recheckPreConnectRequirements() },
            onContinueAnyway = { viewModel.dismissPreConnectSheet(proceedAnyway = true) },
            onDismiss = { viewModel.dismissPreConnectSheet(proceedAnyway = false) }
        )
    }

    if (uiState.backpackScopeMode == BackpackScopeMode.LOCAL || uiState.localNode.isBackpackMode) {
        val liveTelemetryPeer = activeTargetPeer?.takeIf { it.hasLiveTelemetry }
        BackpackLockOverlay(
            batteryPercent = liveTelemetryPeer?.batteryPct,
            temperatureCelsius = liveTelemetryPeer?.tempCelsius,
            peerName = activeTargetPeer?.customAliasName?.takeIf { it.isNotBlank() }
                ?: activeTargetPeer?.deviceName,
            onExitBackpackMode = { viewModel.setBackpackScopeMode(BackpackScopeMode.OFF) }
        )
    }

    if (uiState.isCastReceiverFullScreenOpen) {
        CastReceiverFullScreen(
            castState = uiState.universalCast,
            isAudioReceiverActive = uiState.audioEngine.isReceiving,
            onAttachReceiverSurface = { surface -> viewModel.attachCastReceiverSurface(surface) },
            onRespondCastConsent = { sessionId, accepted -> viewModel.respondToCastConsent(sessionId, accepted) },
            onClose = { viewModel.openCastReceiverFullScreen(false) }
        )
    }

    if (uiState.showRemoteHostDialog) {
        val defaultPeerIp = activeTargetPeer?.ipAddress
            ?: connectedPeers.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
            ?: uiState.savedPeers.firstOrNull { !it.lastIp.isNullOrBlank() }?.lastIp
            ?: ""
        RemoteHostAndConnectDialog(
            hostState = uiState.remoteScreenHost,
            defaultPeerIp = defaultPeerIp,
            onStartHost = {
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                if (mgr != null) {
                    runCatching { remoteHostMediaProjectionLauncher.launch(mgr.createScreenCaptureIntent()) }
                        .onFailure { viewModel.startRemoteScreenHost(null) }
                } else {
                    viewModel.startRemoteScreenHost(null)
                }
            },
            onStopHost = { viewModel.stopRemoteScreenHost() },
            onConnectToPeer = { ip, code ->
                viewModel.connectNativeRemoteViewer(ip, code, activeTargetPeer?.deviceName ?: ip)
            },
            onDismiss = { viewModel.setRemoteHostDialogVisible(false) }
        )
    }

    if (uiState.remoteScreenViewer.isOpen) {
        RemoteScreenViewerScreen(
            viewerState = uiState.remoteScreenViewer,
            onAttachSurface = { viewModel.attachRemoteViewerSurface(it) },
            onTap = { x, y -> viewModel.sendRemoteViewerTap(x, y) },
            onTouch = { act, x, y -> viewModel.sendRemoteViewerTouch(act, x, y) },
            onKey = { viewModel.sendRemoteViewerKey(it) },
            onSendText = { viewModel.sendRemoteViewerText(it) },
            onRequestKeyframe = { viewModel.requestRemoteViewerKeyframe() },
            onToggleMute = { viewModel.toggleRemoteViewerMute(it) },
            onClose = { viewModel.closeNativeRemoteViewer() }
        )
    }

    if (uiState.deviceChatHub.forwardCandidateItem != null || uiState.deviceChatHub.pendingExternalShare != null) {
        val forwardSourcePeerId = uiState.deviceChatHub.forwardCandidateItem?.peerDeviceId.orEmpty()
        val forwardSourceName = connectedPeers.firstOrNull { it.deviceId == forwardSourcePeerId }
            ?.let { it.customAliasName?.takeIf { n -> n.isNotBlank() } ?: it.deviceName }
            ?: uiState.savedPeers.firstOrNull { it.deviceId == forwardSourcePeerId }?.customName
            ?: "Device"
        DeviceChatForwardAndExternalShareSheet(
            forwardCandidate = uiState.deviceChatHub.forwardCandidateItem,
            pendingExternalShare = uiState.deviceChatHub.pendingExternalShare,
            connectedPeers = connectedPeers,
            savedPeers = uiState.savedPeers,
            discoveredBtDevices = uiState.discoveredBtDevices,
            discoveredLanPeers = uiState.discoveredLanPeers,
            discoveredWifiDirectPeers = uiState.discoveredWifiDirectPeers,
            onConfirmForwardToPeer = { targetPeerId, targetDisplayName ->
                viewModel.confirmForwardDeviceChatItem(
                    targetPeerId = targetPeerId,
                    targetDisplayName = targetDisplayName,
                    sourceDisplayName = forwardSourceName
                )
            },
            onConfirmExternalShareToPeers = { targets ->
                viewModel.confirmExternalShareToPeers(targets)
            },
            onDismiss = { viewModel.dismissExternalShareAndForwardSheet() }
        )
    }

    val securityTargetPeerId = uiState.securityTrust.mitmAlertPeerId ?: uiState.securityDialogPeerId
    if (securityTargetPeerId != null) {
        val pinnedRec = uiState.securityTrust.pinnedPeers[securityTargetPeerId]
        val peerDisplay = uiState.securityTrust.mitmAlertPeerName
            ?: connectedPeers.firstOrNull { it.deviceId == securityTargetPeerId }?.deviceName
            ?: uiState.savedPeers.firstOrNull { it.deviceId == securityTargetPeerId }?.customName
            ?: pinnedRec?.peerName
            ?: securityTargetPeerId
        val mitmObserved = uiState.securityTrust.mitmAlertObservedFp.takeIf {
            uiState.securityTrust.mitmAlertPeerId != null && it.isNotBlank()
        }
        SecurityVerificationDialog(
            peerName = peerDisplay,
            localCertFingerprint = uiState.securityTrust.localCertFingerprintSha256,
            peerRecord = pinnedRec,
            isHardwareBacked = uiState.securityTrust.isHardwareKeystoreBacked,
            mitmObservedFingerprint = mitmObserved,
            onToggleVerified = { verified ->
                viewModel.togglePeerManuallyVerified(securityTargetPeerId, verified)
            },
            onAcceptNewKey = if (mitmObserved != null) {
                {
                    viewModel.acceptChangedPeerCertificate(
                        peerId = securityTargetPeerId,
                        peerName = peerDisplay,
                        newFingerprint = mitmObserved
                    )
                }
            } else null,
            onDismiss = { viewModel.dismissMitmSecurityAlert() }
        )
    }

    uiState.pendingRemoteActionRequest?.let { pendingReq ->
        RemoteActionRequestDialog(
            request = pendingReq,
            onGrant = { reqId -> viewModel.respondToRemoteAction(reqId, granted = true) },
            onDeny = { reqId -> viewModel.respondToRemoteAction(reqId, granted = false) }
        )
    }

    AnimatedVisibility(
        visible = offlineToastMessage != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(bottom = 88.dp, start = 20.dp, end = 20.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.inverseSurface,
            tonalElevation = 6.dp,
            shadowElevation = 6.dp,
            modifier = Modifier.testTag("offline_toast_banner")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.inverseOnSurface,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = offlineToastMessage.orEmpty(),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
