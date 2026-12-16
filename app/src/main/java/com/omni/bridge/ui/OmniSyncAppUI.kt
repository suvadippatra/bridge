package com.omni.bridge.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omni.bridge.AppErrorRecoveryAction
import com.omni.bridge.CallActionType
import com.omni.bridge.CallSyncState
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.QrTransportMode
import com.omni.bridge.R
import com.omni.bridge.network.CompanionInternetVpnService
import com.omni.bridge.ui.components.BackgroundStatusPill
import com.omni.bridge.ui.components.BackgroundStatusState
import com.omni.bridge.ui.components.resolveHighestPriorityBackgroundStatus
import com.omni.bridge.ui.onboarding.PermissionOnboardingScreen
import com.omni.bridge.ui.onboarding.PreConnectScope
import com.omni.bridge.ui.shell.AppModalHost
import com.omni.bridge.ui.shell.MiniPlayerBar
import com.omni.bridge.ui.shell.PrimaryTabCommsHost
import com.omni.bridge.ui.shell.PrimaryTabDevicesHost
import com.omni.bridge.ui.shell.PrimaryTabFilesHost
import com.omni.bridge.ui.shell.PrimaryTabSettingsHost
import com.omni.bridge.ui.shell.PrimaryTabStudioHost
import com.omni.bridge.ui.shell.UltraSlimTopAppBar
import com.omni.bridge.ui.shell.rememberAppActivityLaunchers
import com.omni.bridge.ui.shell.tabIcon
import com.omni.bridge.ui.viewmodel.CommsSourceTarget
import kotlinx.coroutines.delay

enum class PrimaryTab(val titleRes: Int, val tag: String) {
    DEVICES(R.string.nav_connect, "nav_connect"),
    STUDIO(R.string.nav_studio, "nav_studio"),
    COMMS(R.string.nav_comms, "nav_comms"),
    FILES(R.string.nav_files, "nav_files"),
    SETTINGS(R.string.nav_settings, "nav_settings")
}

private enum class BridgeFormFactor {
    COMPACT,
    MEDIUM,
    EXPANDED
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OmniSyncAppUI(
    windowSizeClass: WindowSizeClass? = null,
    viewModel: BridgeViewModel
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val connectedPeers by viewModel.connectedPeers.collectAsStateWithLifecycle()
    val activeErrorBanner by viewModel.activeErrorBanner.collectAsStateWithLifecycle()
    val pendingVpnIntent by CompanionInternetVpnService.pendingPrepareIntent.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val activeCommsSource by viewModel.activeCommsSource.collectAsStateWithLifecycle()
    var currentTab by remember { mutableStateOf(PrimaryTab.DEVICES) }
    val coroutineScope = rememberCoroutineScope()
    var showPeerQuickSheet by remember { mutableStateOf(false) }
    var showBackpackQuickSheet by remember { mutableStateOf(false) }
    var showQrPairingModal by remember { mutableStateOf(false) }
    var showNotificationAppFilterModal by remember { mutableStateOf(false) }
    var qrModalTransportMode by remember { mutableStateOf(QrTransportMode.WIFI) }
    var previousConnectedCount by remember { mutableIntStateOf(connectedPeers.size) }
    var offlineToastMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(offlineToastMessage) {
        if (offlineToastMessage != null) {
            delay(2200L)
            offlineToastMessage = null
        }
    }

    LaunchedEffect(connectedPeers.size) {
        if (showQrPairingModal && connectedPeers.size > previousConnectedCount) {
            showQrPairingModal = false
        }
        if (connectedPeers.isEmpty() && showBackpackQuickSheet) {
            showBackpackQuickSheet = false
        }
        previousConnectedCount = connectedPeers.size
    }

    val launchers = rememberAppActivityLaunchers(
        context = context,
        coroutineScope = coroutineScope,
        viewModel = viewModel,
        selectedCastProtocol = uiState.universalCast.selectedProtocol,
        isBluetoothEnabled = uiState.transportHealth.isBluetoothEnabled,
        pendingVpnIntent = pendingVpnIntent,
        onShowOfflineToast = { offlineToastMessage = it }
    )

    val activeTargetPeer: PeerDeviceState? = connectedPeers.singleOrNull()
        ?: connectedPeers.firstOrNull()

    val visibleTabs = remember {
        listOf(
            PrimaryTab.DEVICES,
            PrimaryTab.STUDIO,
            PrimaryTab.COMMS,
            PrimaryTab.FILES,
            PrimaryTab.SETTINGS
        )
    }

    LaunchedEffect(visibleTabs, currentTab) {
        if (!visibleTabs.contains(currentTab)) {
            currentTab = PrimaryTab.DEVICES
        }
    }

    LaunchedEffect(uiState.pendingOpenStudioTab, visibleTabs) {
        if (uiState.pendingOpenStudioTab && visibleTabs.contains(PrimaryTab.STUDIO)) {
            currentTab = PrimaryTab.STUDIO
            viewModel.consumeOpenStudioTabRequest()
        }
    }

    if (currentTab != PrimaryTab.DEVICES) {
        BackHandler {
            currentTab = PrimaryTab.DEVICES
        }
    }

    val activeCall = uiState.callBridge.activeCall
    val isCallActive = activeCall != null &&
        activeCall.state != CallSyncState.IDLE &&
        activeCall.state != CallSyncState.DISCONNECTED

    val isMediaActive = uiState.audioEngine.isPlayingLocalMedia ||
        uiState.audioEngine.isCapturing ||
        uiState.audioEngine.isReceiving

    val activeTransport = connectedPeers.firstOrNull()?.activeTransport
        ?: uiState.localNode.activeTransport

    if (!uiState.hasCompletedPermissionOnboarding) {
        PermissionOnboardingScreen(
            onPermissionsUpdated = { viewModel.refreshSystemStatus() },
            onCompleteOnboarding = { viewModel.completePermissionOnboarding() }
        )
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val formFactor = when (windowSizeClass?.widthSizeClass) {
            WindowWidthSizeClass.Compact -> BridgeFormFactor.COMPACT
            WindowWidthSizeClass.Medium -> BridgeFormFactor.MEDIUM
            WindowWidthSizeClass.Expanded -> BridgeFormFactor.EXPANDED
            else -> when {
                maxWidth < 600.dp -> BridgeFormFactor.COMPACT
                maxWidth < 840.dp -> BridgeFormFactor.MEDIUM
                else -> BridgeFormFactor.EXPANDED
            }
        }
        val isCompact = formFactor == BridgeFormFactor.COMPACT
        val isMedium = formFactor == BridgeFormFactor.MEDIUM
        val isExpanded = formFactor == BridgeFormFactor.EXPANDED
        val isInnerTabExpanded = formFactor != BridgeFormFactor.COMPACT
        val selectedWorkspacePeerId = uiState.selectedWorkspacePeerId
        val selectedAudioAccessoryMac = uiState.audioAccessoryHub.selectedAccessoryMac
        val isWorkspaceOpen = currentTab == PrimaryTab.DEVICES &&
            (selectedWorkspacePeerId != null || selectedAudioAccessoryMac != null)
        val isPhoneWorkspaceOpen = !isExpanded && isWorkspaceOpen

        val selectTabWithPermissions: (PrimaryTab) -> Unit = { tab ->
            when (tab) {
                PrimaryTab.DEVICES -> {
                    viewModel.closeDeviceWorkspace()
                    viewModel.closeAudioAccessoryWorkspace()
                    currentTab = tab
                }
                PrimaryTab.COMMS -> {
                    val openCommsAction: () -> Unit = {
                        currentTab = tab
                        viewModel.ensureDefaultWorkspacePeerSelected()
                    }
                    if (connectedPeers.isEmpty() && activeCommsSource is CommsSourceTarget.ThisDeviceLocalSim) {
                        viewModel.checkPermissionsOrRun(PreConnectScope.CALLS, openCommsAction)
                    } else {
                        openCommsAction()
                    }
                }
                PrimaryTab.FILES -> {
                    currentTab = tab
                    viewModel.ensureDefaultWorkspacePeerSelected()
                    if (connectedPeers.isNotEmpty()) {
                        viewModel.openFileExplorer()
                    }
                }
                else -> currentTab = tab
            }
        }

        val hideTopBar = isExpanded ||
            currentTab == PrimaryTab.SETTINGS ||
            isWorkspaceOpen ||
            uiState.isCastReceiverFullScreenOpen

        val backgroundStatus = resolveHighestPriorityBackgroundStatus(
            hasError = activeErrorBanner != null,
            isBankingPaused = uiState.isBankingCapturePaused,
            isConnectingAutoHeal = !uiState.isConnectingPeerId.isNullOrBlank() || uiState.transportHealth.isAutoHealing,
            isPocketModeActive = uiState.backpackScopeMode != BackpackScopeMode.OFF
        )

        var dismissedSmsPopupTimestamp by remember { mutableStateOf(System.currentTimeMillis() - 2_000L) }
        val latestMirroredSmsThread = remember(
            uiState.isHubRole,
            uiState.personalData.smsThreads,
            dismissedSmsPopupTimestamp
        ) {
            if (uiState.isHubRole) {
                null
            } else {
                uiState.personalData.smsThreads
                    .maxByOrNull { it.lastTimestampMs }
                    ?.takeIf { it.lastTimestampMs > dismissedSmsPopupTimestamp && it.snippet.isNotBlank() }
            }
        }
        val showBottomNavBar = isCompact && !isPhoneWorkspaceOpen && !uiState.isCastReceiverFullScreenOpen
        val showMiniPlayerBar = isMediaActive && !isPhoneWorkspaceOpen && !uiState.isCastReceiverFullScreenOpen
        val hasTopBarContent = !hideTopBar ||
            backgroundStatus != BackgroundStatusState.NONE ||
            isCallActive ||
            latestMirroredSmsThread != null
        val hasBottomBarContent = showMiniPlayerBar || showBottomNavBar

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.union(WindowInsets.captionBar),
            topBar = {
                if (hasTopBarContent) {
                    val topBarModifier = if (hideTopBar) {
                        Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing
                                    .union(WindowInsets.captionBar)
                                    .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                            )
                    } else {
                        Modifier.fillMaxWidth()
                    }
                    Column(modifier = topBarModifier) {
                        if (!hideTopBar) {
                            UltraSlimTopAppBar(
                                currentTabTitle = stringResource(currentTab.titleRes),
                                activeTransport = activeTransport,
                                peers = connectedPeers,
                                savedPeers = uiState.savedPeers,
                                onOpenPeerQuickSheet = { showPeerQuickSheet = true },
                                onOpenQuickShare = { viewModel.openQuickShareSheet() }
                            )
                        }

                        BackgroundStatusPill(
                            status = backgroundStatus,
                            errorDetail = activeErrorBanner?.let { err ->
                                if (err.detail.isNotBlank()) "${err.title}: ${err.detail}" else err.title
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            onClick = when (backgroundStatus) {
                                BackgroundStatusState.ERROR -> {
                                    {
                                        activeErrorBanner?.let { err ->
                                            when (err.recoveryAction) {
                                                AppErrorRecoveryAction.SWITCH_TO_WIFI -> viewModel.requestHighBandwidthP2p()
                                                AppErrorRecoveryAction.RECONNECT -> viewModel.startBluetoothDiscoveryScan()
                                                AppErrorRecoveryAction.RETRY_SYNC -> viewModel.syncContactsNow()
                                                AppErrorRecoveryAction.GRANT_PERMISSION -> currentTab = PrimaryTab.SETTINGS
                                                AppErrorRecoveryAction.OPEN_WEB_DROP -> viewModel.openQuickShareSheet()
                                                AppErrorRecoveryAction.NONE -> Unit
                                            }
                                            viewModel.dismissErrorBanner()
                                        }
                                    }
                                }
                                BackgroundStatusState.POCKET_MODE_ACTIVE -> {
                                    {
                                        if (connectedPeers.isNotEmpty()) {
                                            showBackpackQuickSheet = true
                                        } else {
                                            viewModel.setBackpackScopeMode(BackpackScopeMode.OFF)
                                        }
                                    }
                                }
                                else -> null
                            }
                        )

                        if (isCallActive) {
                            FloatingCallBannerAndSheet(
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
                                onToggleMute = {
                                    val cmd = if (uiState.callBridge.isMuted) CallActionType.UNMUTE else CallActionType.MUTE
                                    viewModel.sendCallAction(cmd)
                                },
                                onToggleHold = { viewModel.toggleCallHold() },
                                onSwapCalls = { viewModel.sendCallAction(CallActionType.SWAP_CALL) },
                                onMergeConference = { viewModel.sendCallAction(CallActionType.MERGE_CONFERENCE) },
                                onAddCall = { number -> viewModel.dialFromCompanion(number) },
                                onSelectAudioRoute = { route ->
                                    viewModel.sendCallAction(CallActionType.SWITCH_AUDIO_ROUTE, route)
                                },
                                onSendDtmf = { digit -> viewModel.sendCallDtmf(digit) },
                                onOpenFullOverlay = if (uiState.isHubRole && !uiState.callBridge.isRemoteMirroredCall) {
                                    { viewModel.reopenCallOverlay() }
                                } else {
                                    null
                                },
                                onSplitParticipant = { participantId ->
                                    viewModel.sendCallAction(
                                        CallActionType.SPLIT_CONFERENCE_PARTICIPANT,
                                        targetCallId = participantId
                                    )
                                },
                                onRemoveParticipant = { participantId ->
                                    viewModel.sendCallAction(
                                        CallActionType.DISCONNECT_CONFERENCE_PARTICIPANT,
                                        targetCallId = participantId
                                    )
                                }
                            )
                        }

                        if (latestMirroredSmsThread != null) {
                            FloatingIncomingSmsPopupBanner(
                                thread = latestMirroredSmsThread,
                                onQuickReply = { addr, body, threadId ->
                                    viewModel.sendSmsReply(addr, body, threadId)
                                    dismissedSmsPopupTimestamp = latestMirroredSmsThread.lastTimestampMs
                                },
                                onDismiss = {
                                    dismissedSmsPopupTimestamp = latestMirroredSmsThread.lastTimestampMs
                                }
                            )
                        }
                    }
                }
            },
            bottomBar = {
                if (hasBottomBarContent) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                            )
                    ) {
                        AnimatedVisibility(
                            visible = showMiniPlayerBar,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            MiniPlayerBar(
                                audioState = uiState.audioEngine,
                                onTogglePlayPause = {
                                    val action = if (uiState.audioEngine.isPlayingLocalMedia) {
                                        MediaSyncAction.PAUSE
                                    } else {
                                        MediaSyncAction.PLAY
                                    }
                                    viewModel.dispatchMediaSyncAction(action)
                                },
                                onStop = {
                                    when {
                                        uiState.audioEngine.isLiveMicCapturing -> viewModel.stopLiveMicCapture()
                                        uiState.audioEngine.isCapturing -> viewModel.stopSystemAudioCapture()
                                        uiState.audioEngine.isReceiving -> viewModel.toggleSecondaryReceiver()
                                        else -> viewModel.dispatchMediaSyncAction(MediaSyncAction.STOP)
                                    }
                                },
                                onOpenStudio = { currentTab = PrimaryTab.STUDIO }
                            )
                        }

                        if (showBottomNavBar) {
                            NavigationBar(
                                windowInsets = WindowInsets(0, 0, 0, 0),
                                modifier = Modifier.testTag("bottom_navigation_bar")
                            ) {
                                visibleTabs.forEach { tab ->
                                    NavigationBarItem(
                                        selected = currentTab == tab,
                                        onClick = { selectTabWithPermissions(tab) },
                                        icon = {
                                            Icon(
                                                painter = tabIcon(tab),
                                                contentDescription = stringResource(tab.titleRes)
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = stringResource(tab.titleRes),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        modifier = Modifier.testTag(tab.tag)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            val renderCurrentTabContent: @Composable () -> Unit = {
                when (currentTab) {
                    PrimaryTab.DEVICES -> PrimaryTabDevicesHost(
                        context = context,
                        uiState = uiState,
                        connectedPeers = connectedPeers,
                        viewModel = viewModel,
                        launchers = launchers,
                        isExpanded = isExpanded,
                        selectedWorkspacePeerId = selectedWorkspacePeerId,
                        selectedAudioAccessoryMac = selectedAudioAccessoryMac,
                        onOpenQrPairing = { showQrPairingModal = true },
                        onSelectQrTransportMode = { qrModalTransportMode = it },
                        onNavigateToTab = { currentTab = it },
                        onOpenNotificationAppFilterModal = { showNotificationAppFilterModal = true }
                    )

                    PrimaryTab.STUDIO -> PrimaryTabStudioHost(
                        context = context,
                        uiState = uiState,
                        connectedPeers = connectedPeers,
                        viewModel = viewModel,
                        launchers = launchers,
                        isInnerTabExpanded = isInnerTabExpanded,
                        onShowOfflineToast = { offlineToastMessage = it },
                        onNavigateToTab = { currentTab = it }
                    )

                    PrimaryTab.COMMS -> PrimaryTabCommsHost(
                        uiState = uiState,
                        viewModel = viewModel,
                        isExpanded = isExpanded,
                        isInnerTabExpanded = isInnerTabExpanded
                    )

                    PrimaryTab.FILES -> PrimaryTabFilesHost(
                        uiState = uiState,
                        connectedPeers = connectedPeers,
                        viewModel = viewModel,
                        launchers = launchers,
                        isExpanded = isExpanded,
                        isInnerTabExpanded = isInnerTabExpanded,
                        onNavigateToTab = { currentTab = it }
                    )

                    PrimaryTab.SETTINGS -> PrimaryTabSettingsHost(
                        uiState = uiState,
                        connectedPeers = connectedPeers,
                        activeTransport = activeTransport,
                        viewModel = viewModel,
                        launchers = launchers,
                        isCompact = isCompact,
                        isInnerTabExpanded = isInnerTabExpanded
                    )
                }
            }

            if (isExpanded) {
                AdaptiveTabletWorkspaceShell(
                    uiState = uiState,
                    connectedPeers = connectedPeers,
                    visibleTabs = visibleTabs,
                    currentTab = currentTab,
                    onSelectTab = selectTabWithPermissions,
                    onSelectPeerWorkspace = { peerId ->
                        viewModel.closeAudioAccessoryWorkspace()
                        viewModel.openDeviceWorkspace(peerId)
                    },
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
                    onStartBluetoothScan = {
                        viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                            viewModel.startBluetoothDiscoveryScan()
                        }
                    },
                    onInitiateStandaloneWifiDirect = {
                        viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                            viewModel.initiateStandaloneWifiDirectConnect()
                        }
                    },
                    onWakeRemoteHotspot = {
                        val wokeViaBt = viewModel.wakeRemoteHotspotViaBluetooth()
                        if (!wokeViaBt) {
                            viewModel.requestHighBandwidthP2p()
                        }
                    },
                    onOpenQrPairing = { showQrPairingModal = true },
                    onOpenQuickShare = { viewModel.openQuickShareSheet() },
                    onSyncClipboardNow = { viewModel.sendClipboardNow() },
                    onOpenBackpackSheet = {
                        if (connectedPeers.isNotEmpty()) {
                            showBackpackQuickSheet = true
                        }
                    },
                    onRefreshDataSync = { viewModel.syncAllPersonalDataAndNotificationsNow() },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding)
                ) {
                    renderCurrentTabContent()
                }
            } else if (isMedium && !isPhoneWorkspaceOpen && !uiState.isCastReceiverFullScreenOpen) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding)
                ) {
                    NavigationRail(
                        modifier = Modifier
                            .fillMaxHeight()
                            .testTag("medium_navigation_rail")
                    ) {
                        visibleTabs.forEach { tab ->
                            NavigationRailItem(
                                selected = currentTab == tab,
                                onClick = { selectTabWithPermissions(tab) },
                                icon = {
                                    Icon(
                                        painter = tabIcon(tab),
                                        contentDescription = stringResource(tab.titleRes)
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(tab.titleRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier.testTag(tab.tag)
                            )
                        }
                    }
                    VerticalDivider()
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    ) {
                        renderCurrentTabContent()
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding)
                ) {
                    renderCurrentTabContent()
                }
            }
        }

        AppModalHost(
            context = context,
            uiState = uiState,
            connectedPeers = connectedPeers,
            activeTargetPeer = activeTargetPeer,
            activeTransport = activeTransport,
            isCallActive = isCallActive,
            viewModel = viewModel,
            showQrPairingModal = showQrPairingModal,
            qrModalTransportMode = qrModalTransportMode,
            onDismissQrPairingModal = { showQrPairingModal = false },
            onOpenQrPairingModal = { showQrPairingModal = true },
            showNotificationAppFilterModal = showNotificationAppFilterModal,
            onDismissNotificationAppFilterModal = { showNotificationAppFilterModal = false },
            showPeerQuickSheet = showPeerQuickSheet,
            onDismissPeerQuickSheet = { showPeerQuickSheet = false },
            showBackpackQuickSheet = showBackpackQuickSheet,
            onDismissBackpackQuickSheet = { showBackpackQuickSheet = false },
            offlineToastMessage = offlineToastMessage,
            onShowOfflineToast = { offlineToastMessage = it },
            remoteHostMediaProjectionLauncher = launchers.remoteHostMediaProjectionLauncher
        )
    }
}
