package com.omni.bridge.ui.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.TransportType
import com.omni.bridge.ui.BridgeUiState
import com.omni.bridge.ui.BridgeViewModel
import com.omni.bridge.ui.CommsHubScreen
import com.omni.bridge.ui.FileExplorerScreen
import com.omni.bridge.ui.PrimaryTab
import com.omni.bridge.ui.SettingsAndHelpScreen
import com.omni.bridge.ui.onboarding.PreConnectScope
import com.omni.bridge.ui.viewmodel.CommsSourceTarget

@Composable
fun PrimaryTabCommsHost(
    uiState: BridgeUiState,
    viewModel: BridgeViewModel,
    isExpanded: Boolean,
    isInnerTabExpanded: Boolean
) {
    LaunchedEffect(uiState.localNode.hasSimCard) {
        if (uiState.localNode.hasSimCard) {
            viewModel.refreshLocalSimPersonalData()
        }
    }
    if (!uiState.localNode.hasSimCard) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .testTag("local_no_sim_card_notice")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Call,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(36.dp)
                    )
                    Text(
                        text = "No SIM card on this device",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    } else {
        CommsHubScreen(
            callState = uiState.callBridge,
            personalData = uiState.localPersonalData,
            peerName = uiState.localNode.deviceName.ifBlank { "This Device" },
            isExpanded = isInnerTabExpanded,
            forceSingleColumnInRightPane = isExpanded,
            dismissedCapabilityNotice = uiState.dismissedCommsCapabilityNotice,
            onDismissCapabilityNotice = { viewModel.dismissCommsCapabilityNotice() },
            onDialNumber = { number, simSlot ->
                viewModel.checkPermissionsOrRun(PreConnectScope.CALLS) {
                    viewModel.dialLocalSimNumber(number, simSlot)
                }
            },
            onSendSms = { addr, body, threadId, simSlot ->
                viewModel.checkPermissionsOrRun(PreConnectScope.CALLS) {
                    viewModel.sendLocalSimSms(addr, body, threadId, simSlot)
                }
            },
            onSelectSmsThread = { threadId, _ ->
                viewModel.loadLocalSmsThreadMessages(threadId)
            },
            onSyncContacts = { viewModel.refreshLocalSimPersonalData() },
            onSyncCallHistory = { viewModel.refreshLocalSimPersonalData() },
            onSyncSmsThreads = { viewModel.refreshLocalSimPersonalData() },
            onLoadOlderPage = { _ -> viewModel.refreshLocalSimPersonalData() },
            onCopyOtp = { viewModel.copyOtpToClipboard(it) },
            onMutateContact = { cmd -> viewModel.mutateLocalContact(cmd) },
            onDeleteCallLog = { id -> viewModel.deleteLocalCallLog(id) },
            activeCommsSource = CommsSourceTarget.ThisDeviceLocalSim,
            hasConnectedPeer = false,
            isLocalDefaultDialerOrSms = true,
            topologyMode = uiState.topologyMode,
            onSelectCommsSource = { _ -> },
            simSlotLabels = uiState.localNode.capabilities.simSlotLabels,
            preferredSimSlot = uiState.preferredOutgoingSimSlot,
            onSelectPreferredSimSlot = { viewModel.setPreferredOutgoingSimSlot(it) },
            onSendDtmf = { digit -> viewModel.sendCallDtmf(digit) },
            activeSpeakingSmsMessageId = uiState.activeSpeakingSmsMessageId,
            onSpeakSmsMessage = { msgId, sender, body ->
                viewModel.toggleSpeakSmsMessage(msgId, sender, body)
            },
            onStopSpeakingSms = { viewModel.stopVoiceAnnouncement() }
        )
    }
}

@Composable
fun PrimaryTabFilesHost(
    uiState: BridgeUiState,
    connectedPeers: List<PeerDeviceState>,
    viewModel: BridgeViewModel,
    launchers: AppActivityLaunchersState,
    isExpanded: Boolean,
    isInnerTabExpanded: Boolean,
    onNavigateToTab: (PrimaryTab) -> Unit
) {
    FileExplorerScreen(
        fileState = uiState.fileExplorer.copy(
            requireFileAcceptConfirmation = uiState.requireFileAcceptConfirmation
        ),
        peers = connectedPeers,
        isExpanded = isInnerTabExpanded,
        forceSingleColumnInRightPane = isExpanded,
        exoPlayer = viewModel.getRemoteStreamExoPlayer(),
        playbackProgressFraction = uiState.audioEngine.playbackProgressFraction,
        onToggleRequireFileAcceptConfirmation = { viewModel.setRequireFileAcceptConfirmation(it) },
        onApproveIncomingTransfer = { viewModel.approveIncomingFileTransfer(it) },
        onCancelOrRemoveTransfer = { viewModel.cancelOrRemoveFileTransfer(it) },
        onClearCompletedTransfers = { viewModel.clearCompletedFileTransfers() },
        onRefreshDirectory = {
            viewModel.navigateRemotePath(uiState.fileExplorer.currentPath)
        },
        onOpenDirectory = { viewModel.navigateRemotePath(it) },
        onNavigateUp = {
            val parent = uiState.fileExplorer.parentPath
            if (parent != null) {
                viewModel.navigateRemotePath(parent)
            }
        },
        onSelectBucketFilter = { filter -> viewModel.selectRemoteBucketFilter(filter) },
        onPlayStreamEntry = { viewModel.streamRemoteMedia(it) },
        onCloseStreamEntry = { viewModel.clearRemoteMediaStream() },
        onDownloadEntry = { viewModel.downloadRemoteFile(it) },
        onRequestUploadFile = { launchers.fileUploadPickerLauncher.launch("*/*") },
        onTriggerTransportElevation = {
            val wokeViaBt = viewModel.wakeRemoteHotspotViaBluetooth()
            if (!wokeViaBt) {
                viewModel.requestHighBandwidthP2p()
            }
        },
        onGoToDevicesTab = { onNavigateToTab(PrimaryTab.DEVICES) },
        onOpenQuickDrop = { viewModel.openQuickShareSheet() },
        onCastEntryToStudio = { entry ->
            viewModel.castFileEntryToStudio(entry)
            onNavigateToTab(PrimaryTab.STUDIO)
        },
        onRequestHostStorageAccess = { viewModel.requestHostStoragePermission() },
        dismissedFilesStorageNotice = uiState.dismissedFilesStorageNotice,
        onDismissFilesStorageNotice = { viewModel.dismissFilesStorageNotice() }
    )
}

@Composable
fun PrimaryTabSettingsHost(
    uiState: BridgeUiState,
    connectedPeers: List<PeerDeviceState>,
    activeTransport: TransportType,
    viewModel: BridgeViewModel,
    launchers: AppActivityLaunchersState,
    isCompact: Boolean,
    isInnerTabExpanded: Boolean
) {
    SettingsAndHelpScreen(
        uiState = uiState,
        hotspotWarning = viewModel.hotspotWarningText(),
        batteryOptimizationIntent = viewModel.buildBatteryOptimizationIntent(),
        hotspotSettingsIntent = viewModel.buildHotspotSettingsIntent(),
        dndPolicyIntent = viewModel.buildDndPolicyIntent(),
        isCompact = isCompact,
        isExpanded = isInnerTabExpanded,
        onThemeModeChange = { viewModel.setThemeMode(it) },
        onFontPresetChange = { viewModel.setFontPreset(it) },
        onDynamicColorChange = { viewModel.setDynamicColor(it) },
        onMaterialPaletteChange = { viewModel.setMaterialPalette(it) },
        onTopologyModeChange = { viewModel.setTopologyMode(it) },
        onConnectionPriorityChange = { viewModel.setConnectionPriority(it) },
        onHotspotAutoWakeChange = { viewModel.setHotspotAutoWakeEnabled(it) },
        onAllowHotspotPasswordSharingChange = { viewModel.setAllowHotspotPasswordSharing(it) },
        onLanHttpPortalChange = { viewModel.setLanHttpPortalEnabled(it) },
        onBackpackFirewallChange = { viewModel.setBackpackSpeakerFirewallEnabled(it) },
        onRoutingModeChange = { viewModel.setHeadphoneRoutingMode(it) },
        onSelectHeadphone = { mac, name -> viewModel.selectTargetHeadphone(mac, name) },
        onRefreshHeadphones = { viewModel.refreshBondedHeadphones() },
        onToggleModule = { mod, enabled -> viewModel.togglePowerModule(mod, enabled) },
        onMasterDelayChange = { viewModel.setMasterSpeakerDelayMs(it) },
        onActionDelayChange = { viewModel.setActionDelayMs(it) },
        onDismissPreFlightChange = { viewModel.setDismissedPreFlightBanner(it) },
        onDeveloperDiagnosticsChange = { viewModel.setDeveloperDiagnosticsEnabled(it) },
        onSelectPacketKind = { viewModel.inspectPacket(it) },
        onRequestRuntimePermissions = {
            val missing = viewModel.runtimePermissionsToRequest()
            if (missing.isNotEmpty()) {
                launchers.runtimePermissionsLauncher.launch(missing)
            } else {
                viewModel.refreshSystemStatus()
            }
        },
        onRequestCapabilityPermissions = { capId ->
            val perms = viewModel.permissionsForCapability(capId)
            if (perms.isNotEmpty()) {
                launchers.runtimePermissionsLauncher.launch(perms)
            } else {
                viewModel.refreshSystemStatus()
            }
        },
        onRefreshReadiness = { viewModel.sendHeartbeatPulseAndRefreshStatus() },
        onLoadNotificationApps = { viewModel.loadInstalledAppsForNotifications() },
        onSelectNotifFilterMode = { viewModel.setNotificationFilterMode(it) },
        onSetNotifAppAllowed = { pkg, allowed -> viewModel.setAppNotificationAllowed(pkg, allowed) },
        onSetNotifAppExcluded = { pkg, excluded -> viewModel.setAppNotificationExcluded(pkg, excluded) },
        onPauseForBankingAppsChange = { enabled -> viewModel.setPauseForBankingAppsEnabled(enabled) },
        onAllowReceiverStudioBroadcastChange = { allowed -> viewModel.setAllowReceiverStudioBroadcast(allowed) },
        onAutoCopyIncomingOtpChange = { enabled -> viewModel.setAutoCopyIncomingOtp(enabled) },
        onTwoWayNotificationDismissSyncChange = { enabled -> viewModel.setTwoWayNotificationDismissSync(enabled) },
        onRequireFileAcceptConfirmationChange = { required -> viewModel.setRequireFileAcceptConfirmation(required) },
        onAutoPlayOpenGroupAudioChange = { enabled -> viewModel.setAutoPlayOpenGroupAudio(enabled) },
        onLowBatteryGateChange = { enabled -> viewModel.setLowBatteryAutoGateEnabled(enabled) },
        onBackgroundAutoReconnectChange = { enabled -> viewModel.setBackgroundAutoReconnectDefault(enabled) },
        onWakeOnDemandCommandsChange = { enabled -> viewModel.setWakeOnDemandCommandsEnabled(enabled) },
        onShowDeviceLatencyTelemetryChange = { enabled -> viewModel.setShowDeviceLatencyTelemetry(enabled) },
        onAnnounceCallerIdOnReceiverChange = { enabled -> viewModel.setAnnounceCallerIdOnReceiver(enabled) },
        onAnnounceCallerIdOnHostAccessoriesChange = { enabled -> viewModel.setAnnounceCallerIdOnHostAccessories(enabled) },
        onAutoReadIncomingSmsAloudChange = { enabled -> viewModel.setAutoReadIncomingSmsAloud(enabled) },
        connectedPeers = connectedPeers,
        activeTransport = activeTransport,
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
        onAutoSwitchSameWifiChange = { enabled -> viewModel.setAutoSwitchSameWifiEnabled(enabled) },
        onChatAutoSwitchWifiForFilesChange = { enabled -> viewModel.setChatAutoSwitchWifiForFiles(enabled) },
        onChatAutoDownloadIncomingFilesChange = { enabled -> viewModel.setChatAutoDownloadIncomingFiles(enabled) },
        onConnectByIp = { ip ->
            viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                viewModel.connectByIp(ip)
            }
        },
        onClearSavedDevices = { viewModel.clearAllSavedDevices() },
        onShutDownApp = { viewModel.shutDownAppCompletely() },
        onShowAllDiscoveryRolesChange = { enabled -> viewModel.setShowAllDiscoveryRoles(enabled) },
        onDefaultAccessPermissionsChange = { perms -> viewModel.setDefaultAccessPermissions(perms) }
    )
}
