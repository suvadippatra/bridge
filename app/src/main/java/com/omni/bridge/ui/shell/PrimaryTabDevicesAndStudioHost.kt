package com.omni.bridge.ui.shell

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import androidx.compose.runtime.Composable
import androidx.core.content.ContextCompat
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.QrTransportMode
import com.omni.bridge.TransportType
import com.omni.bridge.service.AudioCaptureForegroundService
import com.omni.bridge.ui.AudioSyncScreen
import com.omni.bridge.ui.BridgeUiState
import com.omni.bridge.ui.BridgeViewModel
import com.omni.bridge.ui.OverviewScreen
import com.omni.bridge.ui.PrimaryTab
import com.omni.bridge.ui.audioaccessory.AudioAccessoryWorkspaceScreen
import com.omni.bridge.ui.onboarding.PreConnectScope

@Composable
fun PrimaryTabDevicesHost(
    context: Context,
    uiState: BridgeUiState,
    connectedPeers: List<PeerDeviceState>,
    viewModel: BridgeViewModel,
    launchers: AppActivityLaunchersState,
    isExpanded: Boolean,
    selectedWorkspacePeerId: String?,
    selectedAudioAccessoryMac: String?,
    onOpenQrPairing: () -> Unit,
    onSelectQrTransportMode: (QrTransportMode) -> Unit,
    onNavigateToTab: (PrimaryTab) -> Unit,
    onOpenNotificationAppFilterModal: () -> Unit
) {
    val openBattery: () -> Unit = {
        runCatching {
            context.startActivity(
                viewModel.buildBatteryOptimizationIntent().apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
    }
    val openHotspot: () -> Unit = {
        runCatching {
            context.startActivity(
                viewModel.buildHotspotSettingsIntent().apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
    }

    if (selectedAudioAccessoryMac != null) {
        val activeAudioLive = uiState.audioAccessoryHub.liveStatesByMac[selectedAudioAccessoryMac.uppercase()]
        if (activeAudioLive != null) {
            AudioAccessoryWorkspaceScreen(
                liveState = activeAudioLive,
                showBackButton = true,
                onBack = { viewModel.closeAudioAccessoryWorkspace() },
                onConnect = { viewModel.connectAudioAccessory(activeAudioLive.macAddress) },
                onDisconnect = { viewModel.disconnectAudioAccessory(activeAudioLive.macAddress) },
                onRefresh = { viewModel.refreshAudioAccessory(activeAudioLive.macAddress) },
                onSetAncMode = { viewModel.setAccessoryAncMode(activeAudioLive.macAddress, it) },
                onToggleWindNoise = { viewModel.setAccessoryWindNoise(activeAudioLive.macAddress, it) },
                onToggleVocalBoost = { viewModel.setAccessoryVocalBoost(activeAudioLive.macAddress, it) },
                onSelectEqPreset = { viewModel.setAccessoryEqPreset(activeAudioLive.macAddress, it) },
                onApplyCustom10BandEq = { viewModel.setAccessoryCustom10BandEq(activeAudioLive.macAddress, it) },
                onToggleSpatialAudio = { viewModel.setAccessorySpatialAudio(activeAudioLive.macAddress, it) },
                onSetDynamicBass = { en, lv -> viewModel.setAccessoryDynamicBass(activeAudioLive.macAddress, en, lv) },
                onToggleVolumeEnhancer = { viewModel.setAccessoryVolumeEnhancer(activeAudioLive.macAddress, it) },
                onToggleDualConnection = { viewModel.setAccessoryDualConnection(activeAudioLive.macAddress, it) },
                onRefreshPairedHosts = { viewModel.refreshAccessoryPairedHosts(activeAudioLive.macAddress) },
                onConnectSecondaryHost = { viewModel.connectAccessorySecondaryHost(activeAudioLive.macAddress, it) },
                onDisconnectSecondaryHost = { viewModel.disconnectAccessorySecondaryHost(activeAudioLive.macAddress, it) },
                onSwapSecondaryHost = { cur, tgt -> viewModel.swapAccessorySecondaryHost(activeAudioLive.macAddress, cur, tgt) },
                onUpdateControlMapping = { viewModel.setAccessoryControlMapping(activeAudioLive.macAddress, it) },
                onToggleDualTouchGameMode = { viewModel.setAccessoryDualTouchGameMode(activeAudioLive.macAddress, it) },
                onToggleGameMode = { viewModel.setAccessoryGameMode(activeAudioLive.macAddress, it) },
                onToggleAutoAnswer = { viewModel.setAccessoryAutoAnswer(activeAudioLive.macAddress, it) },
                onToggleFindMyPhone = { viewModel.setAccessoryFindMyPhone(activeAudioLive.macAddress, it) },
                onToggleInEarDetection = { viewModel.setAccessoryInEarDetection(activeAudioLive.macAddress, it) },
                onStartFitTest = { viewModel.startAccessoryFitTest(activeAudioLive.macAddress) },
                onToggleFindEarbuds = { viewModel.setAccessoryFindEarbuds(activeAudioLive.macAddress, it) },
                onDismissFindMyPhone = { viewModel.dismissAccessoryFindMyPhone() },
                onOpenSystemMediaOutput = { viewModel.openSystemMediaOutputSwitcher() },
                onRenameAccessory = { newName -> viewModel.renameAudioAccessory(activeAudioLive.macAddress, newName) }
            )
        } else {
            viewModel.closeAudioAccessoryWorkspace()
        }
    } else if (selectedWorkspacePeerId != null) {
        WorkspacePaneForPeer(
            peerId = selectedWorkspacePeerId,
            uiState = uiState,
            connectedPeers = connectedPeers,
            viewModel = viewModel,
            showBackButton = true,
            isExpanded = isExpanded,
            onBack = { viewModel.closeDeviceWorkspace() },
            onRequestUploadFile = { launchers.fileUploadPickerLauncher.launch("*/*") },
            onCastEntryToStudio = { entry ->
                viewModel.castFileEntryToStudio(entry)
                onNavigateToTab(PrimaryTab.STUDIO)
            },
            onOpenSettingsForNotifApps = {
                viewModel.loadInstalledAppsForNotifications()
                onOpenNotificationAppFilterModal()
            }
        )
    } else {
        OverviewScreen(
            uiState = uiState,
            connectedPeers = connectedPeers,
            onTriggerPeerScan = {
                viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                    viewModel.startBluetoothDiscoveryScan()
                }
            },
            onTriggerWifiScan = {
                viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                    viewModel.startWifiDiscoveryScan()
                }
            },
            onConnectBluetoothDevice = { mac ->
                viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                    viewModel.connectBluetoothDevice(mac)
                }
            },
            onDisconnectBluetoothDevice = { viewModel.disconnectBluetoothDevice(it) },
            onConnectLanPeer = { lanPeer ->
                viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                    viewModel.connectLanPeer(lanPeer)
                }
            },
            onTriggerHotspotWake = { viewModel.openQuickShareSheet() },
            onDismissPreFlightBanner = { viewModel.setDismissedPreFlightBanner(true) },
            onOpenBatteryOptimizationSettings = openBattery,
            onOpenHotspotSettings = openHotspot,
            onSetTopologyMode = { viewModel.setTopologyMode(it) },
            onOpenQrPairing = onOpenQrPairing,
            onOpenDeviceWorkspace = { viewModel.openDeviceWorkspace(it) },
            onRenamePeer = { id, name -> viewModel.renameSavedPeer(id, name) },
            onDisconnectPeerKeepSaved = { viewModel.disconnectPeerKeepSaved(it) },
            onRemoveSavedPeer = { viewModel.removeSavedPeer(it) },
            onReconnectSavedPeer = { id ->
                val saved = uiState.savedPeers.firstOrNull { it.deviceId == id }
                val scope = if (saved?.btMac.isNullOrBlank() && !saved?.lastIp.isNullOrBlank()) {
                    PreConnectScope.CONNECT_WIFI
                } else {
                    PreConnectScope.CONNECT_BLUETOOTH
                }
                viewModel.checkPermissionsOrRun(scope) {
                    viewModel.connectSavedOrScannedPeer(id)
                }
            },
            onInitiateBtPairing = { btDev ->
                viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                    viewModel.initiatePairingWithBtPeer(btDev)
                }
            },
            onInitiateLanPairing = { lanPeer ->
                viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                    viewModel.initiatePairingWithLanPeer(lanPeer)
                }
            },
            onConnectWifiDirectPeer = { p2pPeer ->
                viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                    viewModel.connectWifiDirectPeer(p2pPeer)
                }
            },
            onAcceptPairing = { viewModel.acceptIncomingPairing() },
            onDeclinePairing = { viewModel.declineIncomingPairing() },
            onOpenQrWithMode = { mode ->
                val scope = if (mode == QrTransportMode.BLUETOOTH) {
                    PreConnectScope.CONNECT_BLUETOOTH
                } else {
                    PreConnectScope.CONNECT_WIFI
                }
                viewModel.checkPermissionsOrRun(scope) {
                    onSelectQrTransportMode(mode)
                    onOpenQrPairing()
                }
            },
            activityLogEntries = uiState.activityLogEntries,
            onClearActivityLog = { viewModel.clearActivityLog() },
            onStartAudioAccessoryScan = {
                viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                    viewModel.startBluetoothAudioAccessoryScan()
                }
            },
            onAddAudioAccessory = { candidate -> viewModel.addBluetoothAudioAccessory(candidate) },
            onOpenAudioAccessoryWorkspace = { mac -> viewModel.openAudioAccessoryWorkspace(mac) },
            onRemoveAudioAccessory = { mac -> viewModel.removeAudioAccessory(mac) },
            onRefreshRemoteApps = { viewModel.requestRemoteAppCatalog() },
            onLaunchRemoteApp = { app -> viewModel.launchRemoteAppOnPeer(app) },
            isBluetoothDiscoverable = launchers.isBtDiscoverable,
            onRequestBtDiscoverable = launchers.requestBtDiscoverable,
            onSwitchPeerTransport = { peerId, transport ->
                when (transport) {
                    TransportType.BLUETOOTH_RFCOMM -> {
                        viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                            viewModel.switchPeerToBluetooth(peerId)
                        }
                    }
                    TransportType.LAN_MDNS -> {
                        viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                            viewModel.switchPeerToWifi(peerId, preferWifiDirect = false)
                        }
                    }
                    TransportType.WIFI_DIRECT -> {
                        viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                            viewModel.switchPeerToWifi(peerId, preferWifiDirect = true)
                        }
                    }
                    TransportType.HOTSPOT_AP -> {
                        viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                            viewModel.escalateToSystemHotspot(
                                band = uiState.selectedHotspotBand,
                                targetPeerKey = peerId
                            )
                        }
                    }
                    else -> {
                        viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                            viewModel.switchPeerToWifi(peerId, preferWifiDirect = false)
                        }
                    }
                }
            },
            onSetConnectionPriority = { priority -> viewModel.setConnectionPriority(priority) },
            onOpenTempConnect = { onNavigateToTab(PrimaryTab.STUDIO) },
            onRefreshDevices = { mode ->
                val scope = if (mode == QrTransportMode.BLUETOOTH) {
                    PreConnectScope.CONNECT_BLUETOOTH
                } else {
                    PreConnectScope.CONNECT_WIFI
                }
                viewModel.checkPermissionsOrRun(scope) {
                    viewModel.refreshNearbyDevices(mode)
                }
            },
            onCancelConnect = { viewModel.cancelActiveConnectAttempt() },
            onDismissConnectBanner = { viewModel.dismissConnectAttemptBanner() },
            onToggleShowAllRoles = { enabled -> viewModel.setShowAllDiscoveryRoles(enabled) },
            onSetDefaultAccessPermissions = { perms -> viewModel.setDefaultAccessPermissions(perms) },
            onSetPeerAccessPermissions = { peerId, perms -> viewModel.setPeerAccessPermissions(peerId, perms) }
        )
    }
}

@Composable
fun PrimaryTabStudioHost(
    context: Context,
    uiState: BridgeUiState,
    connectedPeers: List<PeerDeviceState>,
    viewModel: BridgeViewModel,
    launchers: AppActivityLaunchersState,
    isInnerTabExpanded: Boolean,
    onShowOfflineToast: (String) -> Unit,
    onNavigateToTab: (PrimaryTab) -> Unit
) {
    AudioSyncScreen(
        audioState = uiState.audioEngine,
        peers = connectedPeers,
        localDeviceId = uiState.localNode.deviceId,
        localDeviceName = uiState.localNode.deviceName,
        isHubRole = uiState.isHubRole,
        topologyMode = uiState.topologyMode,
        allowReceiverStudioBroadcast = uiState.allowReceiverStudioBroadcast,
        localSpeakerMonitorEnabled = uiState.localSpeakerMonitorEnabled,
        autoPlayOpenGroupAudio = uiState.autoPlayOpenGroupAudio,
        isExpanded = isInnerTabExpanded,
        exoPlayer = viewModel.getExoPlayerOrNull(),
        onRequestMediaProjection = {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            if (mgr != null) {
                launchers.mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
            }
        },
        onStopCapture = {
            viewModel.stopSystemAudioCapture()
            if (!uiState.walkieTalkie.isActive && !uiState.audioEngine.isLiveMicCapturing) {
                runCatching { AudioCaptureForegroundService.stop(context) }
            }
        },
        onToggleLiveMic = {
            if (uiState.audioEngine.isLiveMicCapturing) {
                viewModel.stopLiveMicCapture()
                if (!uiState.walkieTalkie.isActive && !uiState.audioEngine.isCapturing) {
                    runCatching { AudioCaptureForegroundService.stop(context) }
                }
            } else {
                val hasMicPerm = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMicPerm) {
                    AudioCaptureForegroundService.startMicrophone(context)
                    viewModel.startLiveMicCapture()
                } else {
                    launchers.liveMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        },
        onToggleReceiver = { viewModel.toggleSecondaryReceiver() },
        onRunNtpClockSync = { viewModel.syncAudioClocks() },
        onPickLocalMedia = {
            launchers.localMediaPickerLauncher.launch(arrayOf("audio/*", "video/*"))
        },
        onCreateBroadcastGroup = { streamType -> viewModel.createStudioBroadcastGroup(streamType) },
        onCreateBroadcastGroupWithPeers = { streamType, peerIds ->
            viewModel.createStudioBroadcastGroup(streamType = streamType, targetPeerIds = peerIds)
        },
        onCreatePasswordBroadcastGroup = { streamType, peerIds, isLocked, password ->
            viewModel.createStudioBroadcastGroup(
                streamType = streamType,
                targetPeerIds = peerIds,
                isPasswordProtected = isLocked,
                groupPassword = password
            )
        },
        onCreateNamedBroadcastGroup = { streamType, peerIds, isLocked, password, groupName ->
            viewModel.createStudioBroadcastGroup(
                streamType = streamType,
                targetPeerIds = peerIds,
                isPasswordProtected = isLocked,
                groupPassword = password,
                customGroupName = groupName
            )
        },
        onRenameBroadcastGroup = { newName -> viewModel.renameStudioBroadcastGroup(newName) },
        onLeaveOrCloseGroup = { viewModel.leaveOrCloseBroadcastGroup() },
        onRespondToGroupInvite = { accepted -> viewModel.respondToStudioGroupInvite(accepted) },
        onRespondToGroupInviteWithPassword = { accepted, password ->
            viewModel.respondToStudioGroupInvite(accepted, password)
        },
        onToggleSpeakerMember = { peerId, enabled -> viewModel.toggleGroupMemberAudio(peerId, enabled) },
        onSetSpeakerVolume = { peerId, volume -> viewModel.setGroupMemberVolume(peerId, volume) },
        onSetSpeakerPosition = { peerId, position -> viewModel.setGroupMemberPosition(peerId, position) },
        onApplyAutoSurround = { viewModel.applyAutoSurroundLayout() },
        onUpdateSpatialStagePosition = { x, y -> viewModel.setSpatialSourcePosition(x, y) },
        onToggle8dOrbit = { enabled -> viewModel.set8dOrbitEnabled(enabled) },
        onDispatchMediaAction = { viewModel.dispatchMediaSyncAction(it) },
        onSeekToPositionMs = { viewModel.seekToPositionMs(it) },
        onSeekDeltaMs = { viewModel.seekLocalMediaDelta(it) },
        onToggleAudioTrack = { viewModel.cycleAudioTrack() },
        onToggleSubtitles = { viewModel.toggleSubtitles() },
        onCloseMediaPlayer = { viewModel.closeMediaPlayer() },
        onSetActionDelayMs = { viewModel.setActionDelayMs(it) },
        onSetSpeakerDelayMs = { viewModel.setMasterSpeakerDelayMs(it) },
        onSetPeerSpeakerDelayMs = { peerId, delayMs -> viewModel.setPerDeviceAcousticOffsetMs(peerId, delayMs) },
        onSetLocalSpeakerMonitor = { viewModel.setLocalSpeakerMonitorEnabled(it) },
        onSetAudioQualityPreset = { viewModel.setAudioQualityPreset(it) },
        onSetAudioEqPreset = { viewModel.setAudioEqPreset(it) },
        onSetCustomEqBandDb = { idx, db -> viewModel.setCustomEqBandDb(idx, db) },
        onResetCustomEqBands = { viewModel.resetCustomEqBands() },
        onSetPlaybackSpeed = { viewModel.setPlaybackSpeed(it) },
        onSetPlaybackPitch = { viewModel.setPlaybackPitch(it) },
        onSetMicGainBoostDb = { viewModel.setMicGainBoostDb(it) },
        onSetAllowReceiverBroadcast = { viewModel.setAllowReceiverStudioBroadcast(it) },
        onSetAutoPlayOpenGroupAudio = { viewModel.setAutoPlayOpenGroupAudio(it) },
        castState = uiState.universalCast,
        onSelectCastProtocol = { viewModel.setCastProtocol(it) },
        onSelectCastContentMode = { viewModel.setCastContentMode(it) },
        onToggleCastReceiverMode = { enabled -> viewModel.setCastReceiverEnabled(enabled) },
        onOpenCastReceiverFullScreen = { viewModel.openCastReceiverFullScreen(true) },
        onAttachCastReceiverSurface = { viewModel.attachCastReceiverSurface(it) },
        onStartCastDiscovery = { viewModel.startCastDiscovery() },
        onStartCastSender = { ip, desktop ->
            launchers.setPendingCastTargetIp(ip)
            if (desktop) {
                viewModel.startCastSenderSession(
                    targetIp = ip,
                    protocol = uiState.universalCast.selectedProtocol,
                    enableDesktopMode = true
                )
            } else {
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                if (mgr != null) {
                    runCatching { launchers.castMediaProjectionLauncher.launch(mgr.createScreenCaptureIntent()) }
                }
            }
        },
        onStartAudioCast = { viewModel.startAudioCastToPeers() },
        onStartCameraMicCast = { ip ->
            viewModel.startCameraAndMicCast(ip, enableLocalMonitor = uiState.localSpeakerMonitorEnabled)
        },
        onStopCastSender = { viewModel.stopCastSenderSession() },
        onRequestPeerCastScreen = { ip -> viewModel.requestPeerCastScreen(ip) },
        onRespondCastConsent = { sessionId, accepted -> viewModel.respondToCastConsent(sessionId, accepted) },
        onOpenRemoteScreenDialog = { viewModel.setRemoteHostDialogVisible(true) },
        onShowOfflineToast = onShowOfflineToast,
        developerDiagnosticsEnabled = uiState.developerDiagnosticsEnabled,
        onOpenQuickDrop = { viewModel.openQuickShareSheet() },
        onOpenDocsAndPdfs = { onNavigateToTab(PrimaryTab.FILES) },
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
        studioScannerState = uiState.studioScannerState,
        onToggleStudioScan = { enabled -> viewModel.setStudioScannerActive(enabled) },
        onRefreshStudioScan = { viewModel.refreshStudioBroadcastScan() },
        onSelectStudioScanCategory = { cat -> viewModel.selectStudioBroadcastCategory(cat) },
        onConnectUnifiedSource = { src, passcode -> viewModel.connectUnifiedBroadcastSource(src, passcode) },
        onDisconnectUnifiedSource = { src -> viewModel.disconnectUnifiedBroadcastSource(src) },
        onSelectAudioShareMode = { mode -> viewModel.setAudioShareMode(mode) },
        onStartBluetoothSpeakerMode = { viewModel.startBluetoothSpeakerMode() },
        onStopBluetoothSpeakerMode = { viewModel.stopBluetoothSpeakerMode() }
    )
}
