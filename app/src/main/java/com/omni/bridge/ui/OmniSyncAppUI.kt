package com.omni.bridge.ui

import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omni.bridge.AudioEngineState
import com.omni.bridge.CallActionType
import com.omni.bridge.CallSyncState
import com.omni.bridge.HotspotBand
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportType
import com.omni.bridge.network.CompanionInternetVpnService
import com.omni.bridge.service.AudioCaptureForegroundService
import com.omni.bridge.transport.NetworkTelemetryDashboardState
import com.omni.bridge.ui.cast.CastReceiverFullScreen
import com.omni.bridge.ui.components.BackgroundStatusPill
import com.omni.bridge.ui.components.BackgroundStatusState
import com.omni.bridge.ui.components.TelemetryChartDashboardCard
import com.omni.bridge.ui.components.ResizableSplitPane
import com.omni.bridge.ui.components.resolveHighestPriorityBackgroundStatus
import com.omni.bridge.ui.onboarding.PermissionOnboardingScreen
import com.omni.bridge.ui.onboarding.PreConnectPermissionSheet
import com.omni.bridge.ui.onboarding.PreConnectScope
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import androidx.compose.material3.Switch
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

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

    val isLocalDefaultDialerOrSms by viewModel.isLocalDefaultDialerOrSms.collectAsStateWithLifecycle()
    val activeCommsSource by viewModel.activeCommsSource.collectAsStateWithLifecycle()
    var currentTab by remember {
        mutableStateOf(PrimaryTab.DEVICES)
    }
    val coroutineScope = rememberCoroutineScope()
    var showPeerQuickSheet by remember { mutableStateOf(false) }
    var showBackpackQuickSheet by remember { mutableStateOf(false) }
    var showQrPairingModal by remember { mutableStateOf(false) }
    var showNotificationAppFilterModal by remember { mutableStateOf(false) }
    var qrModalTransportMode by remember { mutableStateOf(com.omni.bridge.QrTransportMode.WIFI) }
    var previousConnectedCount by remember { mutableIntStateOf(connectedPeers.size) }
    var offlineToastMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(offlineToastMessage) {
        if (offlineToastMessage != null) {
            delay(2200L)
            offlineToastMessage = null
        }
    }

    // Auto-dismiss QR pairing modal when a new peer connects, and auto-close Backpack sheet on disconnect
    LaunchedEffect(connectedPeers.size) {
        if (showQrPairingModal && connectedPeers.size > previousConnectedCount) {
            showQrPairingModal = false
        }
        if (connectedPeers.isEmpty() && showBackpackQuickSheet) {
            showBackpackQuickSheet = false
        }
        previousConnectedCount = connectedPeers.size
    }

    val vpnConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        CompanionInternetVpnService.onVpnConsentResult(
            context = context,
            granted = result.resultCode == Activity.RESULT_OK
        )
    }

    LaunchedEffect(pendingVpnIntent) {
        val intent = pendingVpnIntent
        if (intent != null) {
            runCatching { vpnConsentLauncher.launch(intent) }
        }
    }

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

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AudioCaptureForegroundService.start(context)
            coroutineScope.launch {
                val ready = AudioCaptureForegroundService.awaitForegroundReady()
                if (!ready) {
                    offlineToastMessage = "Foreground media service timed out"
                    return@launch
                }
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                val projection = mgr?.getMediaProjection(result.resultCode, data)
                if (projection != null) {
                    viewModel.startSystemAudioCapture(projection)
                }
            }
        }
    }

    var pendingCastTargetIp by remember { mutableStateOf("") }
    val castMediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AudioCaptureForegroundService.start(context)
            coroutineScope.launch {
                val ready = AudioCaptureForegroundService.awaitForegroundReady()
                if (!ready) {
                    offlineToastMessage = "Foreground cast service timed out"
                    return@launch
                }
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                val projection = mgr?.getMediaProjection(result.resultCode, data)
                viewModel.startCastSenderSession(
                    targetIp = pendingCastTargetIp,
                    protocol = uiState.universalCast.selectedProtocol,
                    enableDesktopMode = false,
                    mediaProjection = projection
                )
            }
        }
    }

    val remoteHostMediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AudioCaptureForegroundService.start(context)
            coroutineScope.launch {
                val ready = AudioCaptureForegroundService.awaitForegroundReady()
                if (!ready) {
                    viewModel.startRemoteScreenHost(null)
                    return@launch
                }
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                val projection = mgr?.getMediaProjection(result.resultCode, data)
                viewModel.startRemoteScreenHost(projection)
            }
        } else {
            viewModel.startRemoteScreenHost(null)
        }
    }

    val localMediaPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            viewModel.prepareLocalMedia(uri)
        }
    }

    val fileUploadPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.uploadLocalUriToPeer(uri)
        }
    }

    val runtimePermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshSystemStatus()
    }

    val liveMicPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            AudioCaptureForegroundService.startMicrophone(context)
            viewModel.startLiveMicCapture()
        }
    }

    var btDiscoverableStateTick by remember { mutableIntStateOf(0) }
    val isBtDiscoverable = remember(btDiscoverableStateTick, uiState.transportHealth.isBluetoothEnabled) {
        viewModel.isBluetoothDiscoverable()
    }
    val btDiscoverableLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        btDiscoverableStateTick++
    }
    val requestBtDiscoverable: () -> Unit = {
        viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
            runCatching {
                val intent = Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
                }
                btDiscoverableLauncher.launch(intent)
            }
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
                    if (connectedPeers.isEmpty() && activeCommsSource is com.omni.bridge.ui.viewmodel.CommsSourceTarget.ThisDeviceLocalSim) {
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

        // Compact Floating SMS Popup Banner state hoisted so Scaffold topBar stays truly empty when nothing is shown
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
                                                com.omni.bridge.AppErrorRecoveryAction.SWITCH_TO_WIFI ->
                                                    viewModel.requestHighBandwidthP2p()
                                                com.omni.bridge.AppErrorRecoveryAction.RECONNECT ->
                                                    viewModel.startBluetoothDiscoveryScan()
                                                com.omni.bridge.AppErrorRecoveryAction.RETRY_SYNC ->
                                                    viewModel.syncContactsNow()
                                                com.omni.bridge.AppErrorRecoveryAction.GRANT_PERMISSION ->
                                                    currentTab = PrimaryTab.SETTINGS
                                                com.omni.bridge.AppErrorRecoveryAction.OPEN_WEB_DROP ->
                                                    viewModel.openQuickShareSheet()
                                                com.omni.bridge.AppErrorRecoveryAction.NONE -> Unit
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
                                    viewModel.sendCallAction(CallActionType.SPLIT_CONFERENCE_PARTICIPANT, targetCallId = participantId)
                                },
                                onRemoveParticipant = { participantId ->
                                    viewModel.sendCallAction(CallActionType.DISCONNECT_CONFERENCE_PARTICIPANT, targetCallId = participantId)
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
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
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
                    PrimaryTab.DEVICES -> {
                        val openQr: () -> Unit = { showQrPairingModal = true }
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
                                        com.omni.bridge.ui.audioaccessory.AudioAccessoryWorkspaceScreen(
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
                                        onBack = { viewModel.closeDeviceWorkspace() },
                                        onRequestUploadFile = { fileUploadPickerLauncher.launch("*/*") },
                                        onCastEntryToStudio = { entry ->
                                            viewModel.castFileEntryToStudio(entry)
                                            currentTab = PrimaryTab.STUDIO
                                        },
                                        onOpenSettingsForNotifApps = {
                                            viewModel.loadInstalledAppsForNotifications()
                                            showNotificationAppFilterModal = true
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
                                        onOpenQrPairing = openQr,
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
                                            val scope = if (mode == com.omni.bridge.QrTransportMode.BLUETOOTH) {
                                                PreConnectScope.CONNECT_BLUETOOTH
                                            } else {
                                                PreConnectScope.CONNECT_WIFI
                                            }
                                            viewModel.checkPermissionsOrRun(scope) {
                                                qrModalTransportMode = mode
                                                openQr()
                                            }
                                        },
                                        activityLogEntries = uiState.activityLogEntries,
                                        onClearActivityLog = { viewModel.clearActivityLog() },
                                        onStartAudioAccessoryScan = {
                                            viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
                                                viewModel.startBluetoothAudioAccessoryScan()
                                            }
                                        },
                                        onAddAudioAccessory = { candidate ->
                                            viewModel.addBluetoothAudioAccessory(candidate)
                                        },
                                        onOpenAudioAccessoryWorkspace = { mac ->
                                            viewModel.openAudioAccessoryWorkspace(mac)
                                        },
                                        onRemoveAudioAccessory = { mac ->
                                            viewModel.removeAudioAccessory(mac)
                                        },
                                        onRefreshRemoteApps = {
                                            viewModel.requestRemoteAppCatalog()
                                        },
                                        onLaunchRemoteApp = { app ->
                                            viewModel.launchRemoteAppOnPeer(app)
                                        },
                                        isBluetoothDiscoverable = isBtDiscoverable,
                                        onRequestBtDiscoverable = requestBtDiscoverable,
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
                                        onSetConnectionPriority = { priority ->
                                            viewModel.setConnectionPriority(priority)
                                        },
                                        onOpenTempConnect = {
                                            currentTab = PrimaryTab.STUDIO
                                        }
                                    )
                                }
                            }

                            PrimaryTab.STUDIO -> AudioSyncScreen(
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
                                        mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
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
                                        val hasMicPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.RECORD_AUDIO
                                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                        if (hasMicPerm) {
                                            AudioCaptureForegroundService.startMicrophone(context)
                                            viewModel.startLiveMicCapture()
                                        } else {
                                            liveMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                        }
                                    }
                                },
                                onToggleReceiver = { viewModel.toggleSecondaryReceiver() },
                                onRunNtpClockSync = { viewModel.syncAudioClocks() },
                                onPickLocalMedia = {
                                    localMediaPickerLauncher.launch(arrayOf("audio/*", "video/*"))
                                },
                                onCreateBroadcastGroup = { streamType ->
                                    viewModel.createStudioBroadcastGroup(streamType)
                                },
                                onCreateBroadcastGroupWithPeers = { streamType, peerIds ->
                                    viewModel.createStudioBroadcastGroup(
                                        streamType = streamType,
                                        targetPeerIds = peerIds
                                    )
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
                                onRenameBroadcastGroup = { newName ->
                                    viewModel.renameStudioBroadcastGroup(newName)
                                },
                                onLeaveOrCloseGroup = {
                                    viewModel.leaveOrCloseBroadcastGroup()
                                },
                                onRespondToGroupInvite = { accepted ->
                                    viewModel.respondToStudioGroupInvite(accepted)
                                },
                                onRespondToGroupInviteWithPassword = { accepted, password ->
                                    viewModel.respondToStudioGroupInvite(accepted, password)
                                },
                                onToggleSpeakerMember = { peerId, enabled ->
                                    viewModel.toggleGroupMemberAudio(peerId, enabled)
                                },
                                onSetSpeakerVolume = { peerId, volume ->
                                    viewModel.setGroupMemberVolume(peerId, volume)
                                },
                                onSetSpeakerPosition = { peerId, position ->
                                    viewModel.setGroupMemberPosition(peerId, position)
                                },
                                onApplyAutoSurround = {
                                    viewModel.applyAutoSurroundLayout()
                                },
                                onUpdateSpatialStagePosition = { x, y ->
                                    viewModel.setSpatialSourcePosition(x, y)
                                },
                                onToggle8dOrbit = { enabled ->
                                    viewModel.set8dOrbitEnabled(enabled)
                                },
                                onDispatchMediaAction = { viewModel.dispatchMediaSyncAction(it) },
                                onSeekToPositionMs = { viewModel.seekToPositionMs(it) },
                                onSeekDeltaMs = { viewModel.seekLocalMediaDelta(it) },
                                onToggleAudioTrack = { viewModel.cycleAudioTrack() },
                                onToggleSubtitles = { viewModel.toggleSubtitles() },
                                onCloseMediaPlayer = { viewModel.closeMediaPlayer() },
                                onSetActionDelayMs = { viewModel.setActionDelayMs(it) },
                                onSetSpeakerDelayMs = { viewModel.setMasterSpeakerDelayMs(it) },
                                onSetPeerSpeakerDelayMs = { peerId, delayMs ->
                                    viewModel.setPerDeviceAcousticOffsetMs(peerId, delayMs)
                                },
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
                                    pendingCastTargetIp = ip
                                    if (desktop) {
                                        viewModel.startCastSenderSession(
                                            targetIp = ip,
                                            protocol = uiState.universalCast.selectedProtocol,
                                            enableDesktopMode = true
                                        )
                                    } else {
                                        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                                        if (mgr != null) {
                                            runCatching { castMediaProjectionLauncher.launch(mgr.createScreenCaptureIntent()) }
                                        }
                                    }
                                },
                                onStartAudioCast = { viewModel.startAudioCastToPeers() },
                                onStartCameraMicCast = { ip ->
                                    viewModel.startCameraAndMicCast(ip, enableLocalMonitor = uiState.localSpeakerMonitorEnabled)
                                },
                                onStopCastSender = { viewModel.stopCastSenderSession() },
                                onRequestPeerCastScreen = { ip -> viewModel.requestPeerCastScreen(ip) },
                                onRespondCastConsent = { sessionId, accepted ->
                                    viewModel.respondToCastConsent(sessionId, accepted)
                                },
                                onOpenRemoteScreenDialog = { viewModel.setRemoteHostDialogVisible(true) },
                                onShowOfflineToast = { msg -> offlineToastMessage = msg },
                                developerDiagnosticsEnabled = uiState.developerDiagnosticsEnabled,
                                onOpenQuickDrop = { viewModel.openQuickShareSheet() },
                                onOpenDocsAndPdfs = { currentTab = PrimaryTab.FILES },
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
                                onConnectUnifiedSource = { src, passcode ->
                                    viewModel.connectUnifiedBroadcastSource(src, passcode)
                                },
                                onDisconnectUnifiedSource = { src ->
                                    viewModel.disconnectUnifiedBroadcastSource(src)
                                },
                                onSelectAudioShareMode = { mode -> viewModel.setAudioShareMode(mode) },
                                onStartBluetoothSpeakerMode = { viewModel.startBluetoothSpeakerMode() },
                                onStopBluetoothSpeakerMode = { viewModel.stopBluetoothSpeakerMode() }
                            )

                            PrimaryTab.COMMS -> {
                                // Homepage Dialer/Comms strictly represents THIS device's own SIM card.
                                // Remote peer calls/SMS live exclusively inside that peer's Device Workspace.
                                androidx.compose.runtime.LaunchedEffect(uiState.localNode.hasSimCard) {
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
                                        activeCommsSource = com.omni.bridge.ui.viewmodel.CommsSourceTarget.ThisDeviceLocalSim,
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

                            PrimaryTab.FILES -> FileExplorerScreen(
                                fileState = uiState.fileExplorer.copy(
                                    requireFileAcceptConfirmation = uiState.requireFileAcceptConfirmation
                                ),
                                peers = connectedPeers,
                                isExpanded = isInnerTabExpanded,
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
                                onRequestUploadFile = { fileUploadPickerLauncher.launch("*/*") },
                                onTriggerTransportElevation = {
                                    val wokeViaBt = viewModel.wakeRemoteHotspotViaBluetooth()
                                    if (!wokeViaBt) {
                                        viewModel.requestHighBandwidthP2p()
                                    }
                                },
                                onGoToDevicesTab = { currentTab = PrimaryTab.DEVICES },
                                onOpenQuickDrop = { viewModel.openQuickShareSheet() },
                                onCastEntryToStudio = { entry ->
                                    viewModel.castFileEntryToStudio(entry)
                                    currentTab = PrimaryTab.STUDIO
                                },
                                onRequestHostStorageAccess = { viewModel.requestHostStoragePermission() },
                                dismissedFilesStorageNotice = uiState.dismissedFilesStorageNotice,
                                onDismissFilesStorageNotice = { viewModel.dismissFilesStorageNotice() }
                            )

                            PrimaryTab.SETTINGS -> SettingsAndHelpScreen(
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
                                        runtimePermissionsLauncher.launch(missing)
                                    } else {
                                        viewModel.refreshSystemStatus()
                                    }
                                },
                                onRequestCapabilityPermissions = { capId ->
                                    val perms = viewModel.permissionsForCapability(capId)
                                    if (perms.isNotEmpty()) {
                                        runtimePermissionsLauncher.launch(perms)
                                    } else {
                                        viewModel.refreshSystemStatus()
                                    }
                                },
                                onRefreshReadiness = { viewModel.sendHeartbeatPulseAndRefreshStatus() },
                                onLoadNotificationApps = { viewModel.loadInstalledAppsForNotifications() },
                                onSelectNotifFilterMode = { viewModel.setNotificationFilterMode(it) },
                                onSetNotifAppAllowed = { pkg, allowed ->
                                    viewModel.setAppNotificationAllowed(pkg, allowed)
                                },
                                onSetNotifAppExcluded = { pkg, excluded ->
                                    viewModel.setAppNotificationExcluded(pkg, excluded)
                                },
                                onPauseForBankingAppsChange = { enabled ->
                                    viewModel.setPauseForBankingAppsEnabled(enabled)
                                },
                                onAllowReceiverStudioBroadcastChange = { allowed ->
                                    viewModel.setAllowReceiverStudioBroadcast(allowed)
                                },
                                onAutoCopyIncomingOtpChange = { enabled ->
                                    viewModel.setAutoCopyIncomingOtp(enabled)
                                },
                                onTwoWayNotificationDismissSyncChange = { enabled ->
                                    viewModel.setTwoWayNotificationDismissSync(enabled)
                                },
                                onRequireFileAcceptConfirmationChange = { required ->
                                    viewModel.setRequireFileAcceptConfirmation(required)
                                },
                                onAutoPlayOpenGroupAudioChange = { enabled ->
                                    viewModel.setAutoPlayOpenGroupAudio(enabled)
                                },
                                onLowBatteryGateChange = { enabled ->
                                    viewModel.setLowBatteryAutoGateEnabled(enabled)
                                },
                                onBackgroundAutoReconnectChange = { enabled ->
                                    viewModel.setBackgroundAutoReconnectDefault(enabled)
                                },
                                onWakeOnDemandCommandsChange = { enabled ->
                                    viewModel.setWakeOnDemandCommandsEnabled(enabled)
                                },
                                onShowDeviceLatencyTelemetryChange = { enabled ->
                                    viewModel.setShowDeviceLatencyTelemetry(enabled)
                                },
                                onAnnounceCallerIdOnReceiverChange = { enabled ->
                                    viewModel.setAnnounceCallerIdOnReceiver(enabled)
                                },
                                onAnnounceCallerIdOnHostAccessoriesChange = { enabled ->
                                    viewModel.setAnnounceCallerIdOnHostAccessories(enabled)
                                },
                                onAutoReadIncomingSmsAloudChange = { enabled ->
                                    viewModel.setAutoReadIncomingSmsAloud(enabled)
                                },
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
                                onAutoSwitchSameWifiChange = { enabled ->
                                    viewModel.setAutoSwitchSameWifiEnabled(enabled)
                                },
                                onChatAutoSwitchWifiForFilesChange = { enabled ->
                                    viewModel.setChatAutoSwitchWifiForFiles(enabled)
                                },
                                onChatAutoDownloadIncomingFilesChange = { enabled ->
                                    viewModel.setChatAutoDownloadIncomingFiles(enabled)
                                },
                                onConnectByIp = { ip ->
                                    viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_WIFI) {
                                        viewModel.connectByIp(ip)
                                    }
                                },
                                onClearSavedDevices = {
                                    viewModel.clearAllSavedDevices()
                                },
                                onShutDownApp = {
                                    viewModel.shutDownAppCompletely()
                                }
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
                    onRefreshDataSync = {
                        viewModel.syncAllPersonalDataAndNotificationsNow()
                    },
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

        if (uiState.showQuickShareSheet) {
            com.omni.bridge.ui.modals.InstantDropAndClipboardSheet(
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
                    showQrPairingModal = false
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
                    showQrPairingModal = false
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
                onDismissRequest = { showNotificationAppFilterModal = false },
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
                    onBack = { showNotificationAppFilterModal = false }
                )
            }
        }

        if (showPeerQuickSheet) {
            ModalBottomSheet(
                onDismissRequest = { showPeerQuickSheet = false },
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
                    onClose = { showPeerQuickSheet = false },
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
                        showPeerQuickSheet = false
                    },
                    onOpenQuickShare = {
                        showPeerQuickSheet = false
                        viewModel.openQuickShareSheet()
                    },
                    onOpenQrPairing = {
                        showPeerQuickSheet = false
                        showQrPairingModal = true
                    },
                    onScanNearbyDevices = {
                        showPeerQuickSheet = false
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
                            offlineToastMessage = "Connect a device first"
                        } else {
                            viewModel.setBackpackScopeMode(mode)
                            showPeerQuickSheet = false
                        }
                    },
                    onWakeHotspot = {
                        if (connectedPeers.isEmpty()) {
                            offlineToastMessage = "Connect a device first"
                        } else {
                            val wokeViaBt = viewModel.controlRemoteHotspotViaBluetooth(
                                enable = true,
                                band = uiState.selectedHotspotBand
                            )
                            if (!wokeViaBt) {
                                viewModel.requestHighBandwidthP2p()
                            }
                            showPeerQuickSheet = false
                        }
                    },
                    onStopHotspot = {
                        if (connectedPeers.isEmpty()) {
                            offlineToastMessage = "Connect a device first"
                        } else {
                            viewModel.controlRemoteHotspotViaBluetooth(
                                enable = false,
                                band = uiState.selectedHotspotBand
                            )
                            showPeerQuickSheet = false
                        }
                    }
                )
            }
        }

        if (showBackpackQuickSheet && connectedPeers.isNotEmpty()) {
            ModalBottomSheet(
                onDismissRequest = { showBackpackQuickSheet = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                modifier = Modifier.testTag("backpack_mode_quick_sheet")
            ) {
                BackpackModeQuickSheet(
                    peers = connectedPeers,
                    backpackScopeMode = uiState.backpackScopeMode,
                    speakerFirewallEnabled = uiState.backpackSpeakerFirewallEnabled,
                    onSelectBackpackScope = { mode ->
                        viewModel.setBackpackScopeMode(mode)
                        showBackpackQuickSheet = false
                    },
                    onToggleSpeakerFirewall = { enabled ->
                        viewModel.setBackpackSpeakerFirewallEnabled(enabled)
                    },
                    onClose = { showBackpackQuickSheet = false }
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
                onExitBackpackMode = {
                    viewModel.setBackpackScopeMode(BackpackScopeMode.OFF)
                }
            )
        }

        if (uiState.isCastReceiverFullScreenOpen) {
            CastReceiverFullScreen(
                castState = uiState.universalCast,
                isAudioReceiverActive = uiState.audioEngine.isReceiving,
                onAttachReceiverSurface = { surface ->
                    viewModel.attachCastReceiverSurface(surface)
                },
                onRespondCastConsent = { sessionId, accepted ->
                    viewModel.respondToCastConsent(sessionId, accepted)
                },
                onClose = {
                    viewModel.openCastReceiverFullScreen(false)
                }
            )
        }

        if (uiState.showRemoteHostDialog) {
            val defaultPeerIp = activeTargetPeer?.ipAddress
                ?: connectedPeers.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
                ?: uiState.savedPeers.firstOrNull { !it.lastIp.isNullOrBlank() }?.lastIp
                ?: ""
            com.omni.bridge.ui.remote.RemoteHostAndConnectDialog(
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
            com.omni.bridge.ui.remote.RemoteScreenViewerScreen(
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
            com.omni.bridge.ui.comms.DeviceChatForwardAndExternalShareSheet(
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
                onDismiss = {
                    viewModel.dismissExternalShareAndForwardSheet()
                }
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
            com.omni.bridge.ui.modals.SecurityVerificationDialog(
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
            com.omni.bridge.ui.modals.RemoteActionRequestDialog(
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
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UltraSlimTopAppBar(
    currentTabTitle: String,
    activeTransport: TransportType,
    peers: List<PeerDeviceState>,
    savedPeers: List<SavedPeerRecord>,
    onOpenPeerQuickSheet: () -> Unit,
    onOpenQuickShare: () -> Unit
) {
    val singleOrPrimaryPeer: PeerDeviceState? = remember(peers) {
        peers.singleOrNull()
    }
    val primarySavedPeer: SavedPeerRecord? = remember(savedPeers) {
        savedPeers.firstOrNull()
    }
    val semanticColors = LocalBridgeSemanticColors.current
    val statusDotColor = when {
        peers.isNotEmpty() && (
            activeTransport == TransportType.HOTSPOT_AP ||
                activeTransport == TransportType.WIFI_DIRECT ||
                activeTransport == TransportType.LAN_MDNS
            ) -> semanticColors.statusOnline
        peers.isNotEmpty() ||
            activeTransport == TransportType.BLUETOOTH_RFCOMM ||
            activeTransport == TransportType.BLE_GATT -> semanticColors.statusBluetooth
        primarySavedPeer != null -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.outline
    }

    TopAppBar(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("persistent_status_bar"),
        expandedHeight = 56.dp,
        windowInsets = WindowInsets.safeDrawing
            .union(WindowInsets.captionBar)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusDotColor)
                        .testTag("top_bar_status_dot")
                )
                Text(
                    text = currentTabTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        actions = {
            val showPeerStatusChip = singleOrPrimaryPeer != null || peers.size > 1 || primarySavedPeer != null
            AnimatedVisibility(
                visible = showPeerStatusChip,
                enter = fadeIn() + expandHorizontally(),
                exit = fadeOut() + shrinkHorizontally()
            ) {
                if (singleOrPrimaryPeer != null) {
                    val isTablet = singleOrPrimaryPeer.isTablet
                    val displayName = singleOrPrimaryPeer.customAliasName?.takeIf { it.isNotBlank() }
                        ?: singleOrPrimaryPeer.deviceName
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .widthIn(max = 148.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onOpenPeerQuickSheet() }
                            .testTag("connected_peer_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                painter = if (isTablet) painterResource(R.drawable.ic_tablet_mac) else painterResource(R.drawable.ic_phone_android),
                                contentDescription = if (isTablet) "Tablet" else "Phone",
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = displayName,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else if (peers.size > 1) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .widthIn(max = 148.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onOpenPeerQuickSheet() }
                            .testTag("connected_peer_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_hub),
                                contentDescription = "Multiple Devices",
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = "${peers.size} Linked",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else if (primarySavedPeer != null) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .widthIn(max = 148.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onOpenPeerQuickSheet() }
                            .testTag("standby_peer_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_bolt),
                                contentDescription = "Reconnect Saved Device",
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            val savedPeerLabel = primarySavedPeer.customName?.takeIf { it.isNotBlank() }
                                ?: primarySavedPeer.deviceId
                            Text(
                                text = savedPeerLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            IconButton(
                onClick = onOpenQuickShare,
                modifier = Modifier.testTag("top_bar_quick_share_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Share,
                    contentDescription = "Quick Share & Clipboard Sync",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    )
}

@Composable
private fun MiniPlayerBar(
    audioState: AudioEngineState,
    onTogglePlayPause: () -> Unit,
    onStop: () -> Unit,
    onOpenStudio: () -> Unit
) {
    val title = when {
        audioState.isCapturing -> "Live App Audio (${audioState.activeAudioTransportLabel})"
        audioState.isReceiving -> "Receiving Multi-Speaker Stream"
        !audioState.currentMediaTitle.isNullOrBlank() -> audioState.currentMediaTitle
        else -> "Multi-Speaker Audio Active"
    }

    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        tonalElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clickable { onOpenStudio() }
            .testTag("floating_mini_player_bar")
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_graphic_eq),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Offset ${audioState.syncedClockOffsetMs}ms · Tap to open Studio",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.75f),
                        maxLines = 1
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (!audioState.isCapturing && !audioState.isReceiving) {
                    IconButton(
                        onClick = onTogglePlayPause,
                        modifier = Modifier.testTag("mini_player_play_pause_button")
                    ) {
                        Icon(
                            painter = if (audioState.isPlayingLocalMedia) painterResource(R.drawable.ic_pause) else rememberVectorPainter(Icons.Default.PlayArrow),
                            contentDescription = if (audioState.isPlayingLocalMedia) "Pause" else "Play"
                        )
                    }
                }
                IconButton(
                    onClick = onStop,
                    modifier = Modifier.testTag("mini_player_stop_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_stop),
                        contentDescription = "Stop"
                    )
                }
            }
        }
    }
}

@Composable
private fun PeerAndBackpackQuickSheet(
    localNode: PeerDeviceState,
    peers: List<PeerDeviceState>,
    savedPeers: List<SavedPeerRecord>,
    activeTransport: TransportType,
    autoSwitchSameWifiEnabled: Boolean = true,
    backpackScopeMode: BackpackScopeMode,
    selectedHotspotBand: HotspotBand,
    networkTelemetry: NetworkTelemetryDashboardState = NetworkTelemetryDashboardState(),
    onClose: () -> Unit,
    onSwitchToWifi: (String?) -> Unit = {},
    onSwitchToBluetooth: (String?) -> Unit = {},
    onAutoSwitchSameWifiChange: (Boolean) -> Unit = {},
    onWakeOrReconnectPeer: (String?) -> Unit,
    onOpenQuickShare: () -> Unit,
    onOpenQrPairing: () -> Unit = {},
    onScanNearbyDevices: () -> Unit = {},
    onSelectHotspotBand: (HotspotBand) -> Unit,
    onSelectBackpackScope: (BackpackScopeMode) -> Unit,
    onWakeHotspot: () -> Unit,
    onStopHotspot: () -> Unit
) {
    val primaryPeer = peers.firstOrNull()
    val primarySavedPeer = savedPeers.firstOrNull()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .testTag("peer_and_backpack_quick_sheet"),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = primaryPeer?.customAliasName?.takeIf { it.isNotBlank() }
                        ?: primaryPeer?.deviceName
                        ?: primarySavedPeer?.customName?.takeIf { it.isNotBlank() }
                        ?: primarySavedPeer?.deviceId
                        ?: localNode.deviceName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        primaryPeer != null -> "Connected · ${transportLabel(activeTransport)}"
                        primarySavedPeer != null -> "Offline · Saved"
                        else -> "Standby · Ready to Pair"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (primaryPeer != null && primaryPeer.hasLiveTelemetry) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.testTag("quick_sheet_live_telemetry")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_battery_charging_full),
                            contentDescription = "Peer Battery",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "${primaryPeer.batteryPct}%",
                            style = MaterialTheme.typography.labelLarge,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_thermostat),
                            contentDescription = "Peer Temperature",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.secondary
                        )
                        Text(
                            text = String.format(Locale.US, "%.1f°C", primaryPeer.tempCelsius),
                            style = MaterialTheme.typography.labelLarge,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.testTag("quick_sheet_close_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close"
                )
            }
        }

        // Instant Wi-Fi / Bluetooth Transport Switcher inside Quick Menu Sheet
        com.omni.bridge.ui.components.TransportSwitchMenuCard(
            peers = peers,
            activeTransport = activeTransport,
            autoSwitchSameWifiEnabled = autoSwitchSameWifiEnabled,
            onSwitchToWifi = onSwitchToWifi,
            onSwitchToBluetooth = onSwitchToBluetooth,
            onAutoSwitchSameWifiChange = onAutoSwitchSameWifiChange
        )

        // Embedded Interactive Live Throughput & Latency Chart (only when connected or WebSocket active)
        if (peers.isNotEmpty() || networkTelemetry.isWebSocketSessionActive) {
            TelemetryChartDashboardCard(
                telemetry = networkTelemetry,
                compactMode = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Primary Quick Actions Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledTonalButton(
                onClick = { onWakeOrReconnectPeer(primarySavedPeer?.deviceId) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("quick_sheet_wake_default_peer_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_bolt),
                    contentDescription = null,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (primaryPeer != null) "Refresh Link" else "Reconnect",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            FilledTonalButton(
                onClick = onOpenQuickShare,
                modifier = Modifier
                    .weight(1f)
                    .testTag("quick_sheet_open_quick_share_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Share,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Quick Share",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (peers.isEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onOpenQrPairing,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_sheet_pair_qr_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_qr_code_2),
                        contentDescription = null,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Pair via QR",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = onScanNearbyDevices,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_sheet_scan_nearby_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_hub),
                        contentDescription = null,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Scan Nearby",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        if (savedPeers.isNotEmpty()) {
            HorizontalDivider()
            Text(
                text = "Saved Devices",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                savedPeers.forEach { saved ->
                    val isConnected = peers.any { it.deviceId == saved.deviceId }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isConnected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable {
                                if (!isConnected) {
                                    onWakeOrReconnectPeer(saved.deviceId)
                                }
                            }
                            .testTag("quick_sheet_saved_peer_${saved.deviceId}")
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
                                Icon(
                                    painter = painterResource(R.drawable.ic_phone_android),
                                    contentDescription = null,
                                    tint = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = saved.customName?.takeIf { it.isNotBlank() } ?: saved.deviceId,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isConnected) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = if (isConnected) "Active" else "Connect",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        if (peers.isNotEmpty()) {
            HorizontalDivider()

            Text(
                text = "Remote Hotspot Control & Network Band (via Bluetooth)",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HotspotBand.entries.forEach { band ->
                    val selected = selectedHotspotBand == band
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectHotspotBand(band) },
                        label = {
                            Text(
                                text = band.label,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1
                            )
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("quick_sheet_band_${band.name.lowercase()}")
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onWakeHotspot,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_sheet_wake_hotspot_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_wifi_tethering),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Turn On (${selectedHotspotBand.label})",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = onStopHotspot,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_sheet_stop_hotspot_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = "Turn Off Hotspot",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun BackpackModeQuickSheet(
    peers: List<PeerDeviceState>,
    backpackScopeMode: BackpackScopeMode,
    speakerFirewallEnabled: Boolean,
    onSelectBackpackScope: (BackpackScopeMode) -> Unit,
    onToggleSpeakerFirewall: (Boolean) -> Unit,
    onClose: () -> Unit
) {
    val primaryPeer = peers.firstOrNull()
    val peerDisplayName = primaryPeer?.customAliasName?.takeIf { it.isNotBlank() }
        ?: primaryPeer?.deviceName
        ?: "Connected Peer"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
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
                Icon(
                    painter = painterResource(R.drawable.ic_backpack),
                    contentDescription = "Backpack Mode",
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Backpack & Thermal Guard",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.testTag("backpack_sheet_close_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close Backpack Sheet"
                )
            }
        }

        if (primaryPeer != null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = peerDisplayName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_battery_charging_full),
                                contentDescription = "Battery",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "${primaryPeer.batteryPct}%",
                                style = MaterialTheme.typography.labelLarge,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_thermostat),
                                contentDescription = "Thermal",
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = String.format(Locale.US, "%.1f°C", primaryPeer.tempCelsius),
                                style = MaterialTheme.typography.labelLarge,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            BackpackScopeMode.entries.forEach { mode ->
                val selected = backpackScopeMode == mode
                val label = when (mode) {
                    BackpackScopeMode.LOCAL -> "Local Bag Lock"
                    BackpackScopeMode.REMOTE -> "Remote Bag"
                    BackpackScopeMode.OFF -> "Off"
                }
                FilledTonalButton(
                    onClick = { onSelectBackpackScope(mode) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("backpack_scope_${mode.name.lowercase()}"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    if (selected) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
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
                    Icon(
                        painter = painterResource(R.drawable.ic_shield),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Silent Speaker Firewall",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(
                    checked = speakerFirewallEnabled,
                    onCheckedChange = onToggleSpeakerFirewall,
                    modifier = Modifier.testTag("backpack_firewall_switch")
                )
            }
        }
    }
}

private fun transportLabel(transport: TransportType): String = when (transport) {
    TransportType.HOTSPOT_AP -> "Wi-Fi Hotspot 5GHz"
    TransportType.WIFI_DIRECT -> "Wi-Fi Direct P2P"
    TransportType.LAN_MDNS -> "Wi-Fi LAN"
    TransportType.BLUETOOTH_RFCOMM -> "Bluetooth RFCOMM"
    TransportType.BLE_GATT -> "Bluetooth LE"
    TransportType.NONE -> "Standby"
}

@Composable
private fun tabIcon(tab: PrimaryTab): Painter = when (tab) {
    PrimaryTab.DEVICES -> painterResource(R.drawable.ic_hub)
    PrimaryTab.STUDIO -> painterResource(R.drawable.ic_graphic_eq)
    PrimaryTab.COMMS -> rememberVectorPainter(Icons.Default.Call)
    PrimaryTab.FILES -> painterResource(R.drawable.ic_folder)
    PrimaryTab.SETTINGS -> rememberVectorPainter(Icons.Default.Settings)
}

@Composable
private fun WorkspacePaneForPeer(
    peerId: String,
    uiState: BridgeUiState,
    connectedPeers: List<PeerDeviceState>,
    viewModel: BridgeViewModel,
    showBackButton: Boolean,
    onBack: () -> Unit,
    onRequestUploadFile: () -> Unit,
    onCastEntryToStudio: (com.omni.bridge.RemoteFileEntry) -> Unit,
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
            com.omni.bridge.data.NotificationFilterMode.ALL_APPS -> true
            com.omni.bridge.data.NotificationFilterMode.CHOOSE_APPS ->
                uiState.allowedNotificationPackages.isEmpty() ||
                    uiState.allowedNotificationPackages.contains(notif.packageName)
            com.omni.bridge.data.NotificationFilterMode.EXCLUDE_FROM_CHOSEN ->
                !uiState.hiddenNotificationPackages.contains(notif.packageName)
            com.omni.bridge.data.NotificationFilterMode.DISABLED -> false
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
                val hasMicPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                    workspaceContext,
                    Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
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
