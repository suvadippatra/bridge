package com.omni.bridge.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Surface
import android.view.TextureView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.*
import com.omni.bridge.audioaccessory.AccessoryEqPreset
import com.omni.bridge.audioaccessory.AncMode
import com.omni.bridge.audioaccessory.BluetoothAudioCandidate
import com.omni.bridge.audioaccessory.ButtonConfigEntry
import com.omni.bridge.cast.CastContentMode
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.data.*
import com.omni.bridge.desktop.DesktopWorkspaceState
import com.omni.bridge.desktop.TouchpadAction
import com.omni.bridge.files.MediaBucketFilter
import com.omni.bridge.security.BankingAppPauseGuard
import com.omni.bridge.telephony.OmniContactsAndCallsEngine
import com.omni.bridge.telephony.OmniSmsMmsEngine
import com.omni.bridge.transport.DiscoveredTempBroadcast
import com.omni.bridge.transport.RealHardwareTelemetryProvider
import com.omni.bridge.transport.StudioBroadcastCategory
import com.omni.bridge.transport.StudioBroadcastDiscoveryCoordinator
import com.omni.bridge.transport.TempBroadcastKind
import com.omni.bridge.transport.TransportRouter
import com.omni.bridge.transport.UnifiedBroadcastSource
import com.omni.bridge.ui.onboarding.PermissionRequirementChecker
import com.omni.bridge.ui.onboarding.PreConnectScope
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.MaterialThemePalette
import com.omni.bridge.ui.viewmodel.BridgeFilesAndPeerLifecycleFacade
import com.omni.bridge.ui.viewmodel.BridgeLocalSimAndCommsHelper
import com.omni.bridge.ui.viewmodel.BridgeQrAndDiscoveryHelper
import com.omni.bridge.ui.viewmodel.BridgeRemoteAndDesktopFacade
import com.omni.bridge.ui.viewmodel.BridgeSettingsAndAudioFacade
import com.omni.bridge.ui.viewmodel.BridgeStudioAndScannerHelper
import com.omni.bridge.ui.viewmodel.BridgeSubsystemRegistry
import com.omni.bridge.ui.viewmodel.CommsSourceTarget
import com.omni.bridge.ui.viewmodel.ConnectionController
import com.omni.bridge.ui.viewmodel.DualPersonaDialerController
import com.omni.bridge.ui.viewmodel.PeerWorkspaceUiState
import com.omni.bridge.ui.viewmodel.PerPeerWorkspaceController
import com.omni.bridge.ui.viewmodel.StudioController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.io.File

/**
 * Slim Facade ViewModel delegating to modular domain controllers and facades:
 * [BridgeSubsystemRegistry], [BridgeRemoteAndDesktopFacade], [BridgeFilesAndPeerLifecycleFacade],
 * [BridgeSettingsAndAudioFacade], [PerPeerWorkspaceController], [DualPersonaDialerController],
 * [ConnectionController], [StudioController].
 */
class BridgeViewModel(application: Application) : AndroidViewModel(application) {
    val settingsStore = BridgeSettingsStore(application)
    private val hardwareTelemetryProvider = RealHardwareTelemetryProvider(application.applicationContext)
    private var boundRouter: TransportRouter? = null
    private var serviceBound = false
    private var routerJob: Job? = null
    private var fallbackCollectorJob: Job? = null
    private var pendingQrConnectPayload: ControlPacket.QrPairingPayload? = null

    private val localContactsCallsEngine by lazy { OmniContactsAndCallsEngine(application) }
    private val localSmsMmsEngine by lazy { OmniSmsMmsEngine(application) }

    private val _connectedPeers = MutableStateFlow<List<PeerDeviceState>>(emptyList())
    val connectedPeers: StateFlow<List<PeerDeviceState>> = _connectedPeers.asStateFlow()

    private val _incomingPackets = MutableSharedFlow<ControlPacket>(extraBufferCapacity = 64)
    val incomingPackets: SharedFlow<ControlPacket> = _incomingPackets.asSharedFlow()

    private val _uiState = MutableStateFlow(
        BridgeUiState(
            localNode = PeerDeviceState(
                deviceId = "node-local",
                deviceName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "This Device" },
                batteryPct = 0,
                tempCelsius = 0f,
                isCharging = false,
                isBackpackMode = false,
                activeTransport = TransportType.NONE,
                isTablet = application.resources.configuration.smallestScreenWidthDp >= 600,
                hasLiveTelemetry = false
            ),
            isHubRole = settingsStore.resolveIsHubRole(),
            topologyMode = settingsStore.topologyMode.value,
            deviceFormFactor = BridgeSettingsStore.detectFormFactor(application.resources.configuration.smallestScreenWidthDp),
            connectionPriority = settingsStore.connectionPriority.value,
            hotspotAutoWakeEnabled = settingsStore.hotspotAutoWakeEnabled.value,
            allowHotspotPasswordSharing = settingsStore.allowHotspotPasswordSharing.value,
            lanHttpPortalEnabled = settingsStore.lanHttpPortalEnabled.value,
            autoSwitchSameWifiEnabled = settingsStore.autoSwitchSameWifiEnabled.value,
            chatAutoSwitchWifiForFiles = settingsStore.chatAutoSwitchWifiForFiles.value,
            chatAutoDownloadIncomingFiles = settingsStore.chatAutoDownloadIncomingFiles.value,
            savedPeers = settingsStore.savedPeers.value,
            mirrorAllNotifications = settingsStore.mirrorAllNotifications.value,
            notificationFilterMode = settingsStore.notificationFilterMode.value,
            allowedNotificationPackages = settingsStore.allowedNotificationPackages.value,
            hiddenNotificationPackages = settingsStore.hiddenNotificationPackages.value,
            isNotificationListenerConnected = CallNotificationListener.isConnected.value,
            backpackSpeakerFirewallEnabled = settingsStore.backpackSpeakerFirewallEnabled.value,
            dismissedPreFlightBanner = settingsStore.dismissedPreFlightBanner.value,
            dismissedCommsCapabilityNotice = settingsStore.dismissedCommsCapabilityNotice.value,
            dismissedFilesStorageNotice = settingsStore.dismissedFilesStorageNotice.value,
            dismissedDialerInfoNotice = settingsStore.dismissedDialerInfoNotice.value,
            dismissedNotificationsInfoNotice = settingsStore.dismissedNotificationsInfoNotice.value,
            dismissedAudioInfoNotice = settingsStore.dismissedAudioInfoNotice.value,
            developerDiagnosticsEnabled = settingsStore.developerDiagnosticsEnabled.value,
            themeMode = settingsStore.themeMode.value,
            fontPreset = settingsStore.fontPreset.value,
            dynamicColor = settingsStore.dynamicColor.value,
            materialPalette = settingsStore.materialPalette.value,
            capabilities = emptyList(),
            hasCompletedPermissionOnboarding = settingsStore.hasCompletedPermissionOnboarding.value,
            pauseForBankingAppsEnabled = settingsStore.pauseForBankingAppsEnabled.value,
            allowReceiverStudioBroadcast = settingsStore.allowReceiverStudioBroadcast.value,
            requireFileAcceptConfirmation = settingsStore.requireFileAcceptConfirmation.value,
            autoCopyIncomingOtp = settingsStore.autoCopyIncomingOtp.value,
            twoWayNotificationDismissSync = settingsStore.twoWayNotificationDismissSync.value,
            preferredOutgoingSimSlot = settingsStore.preferredOutgoingSimSlot.value,
            autoPlayOpenGroupAudio = settingsStore.autoPlayOpenGroupAudio.value,
            localSpeakerMonitorEnabled = settingsStore.localSpeakerMonitorEnabled.value,
            backgroundAutoReconnectDefault = settingsStore.backgroundAutoReconnectDefault.value,
            wakeOnDemandCommandsEnabled = settingsStore.wakeOnDemandCommandsEnabled.value,
            showDeviceLatencyTelemetry = settingsStore.showDeviceLatencyTelemetry.value,
            announceCallerIdOnReceiver = settingsStore.announceCallerIdOnReceiver.value,
            announceCallerIdOnHostAccessories = settingsStore.announceCallerIdOnHostAccessories.value,
            autoReadIncomingSmsAloud = settingsStore.autoReadIncomingSmsAloud.value
        )
    )
    val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()

    private val registry: BridgeSubsystemRegistry = BridgeSubsystemRegistry(
        application = application,
        scope = viewModelScope,
        settingsStore = settingsStore,
        uiState = _uiState,
        connectedPeers = _connectedPeers,
        routerProvider = { boundRouter },
        onTriggerBackgroundReconnect = { targetPeerId ->
            startBluetoothDiscoveryScan()
            startWifiDiscoveryScan()
            connectSavedOrScannedPeer(targetPeerId)
        }
    )

    val deviceChatHubStore: DeviceChatAndMediaHubStore
        get() = registry.activeDeviceChatHubStore()

    val workspaceController: PerPeerWorkspaceController = PerPeerWorkspaceController(
        viewModelScope,
        { registry.activeRouter() },
        { registry.activePersonalDataManager() },
        { registry.activeFileServer() }
    )
    val dualPersonaController: DualPersonaDialerController = DualPersonaDialerController(application, viewModelScope)
    val connectionController: ConnectionController = ConnectionController(viewModelScope, { registry.activeRouter() }, settingsStore)
    val studioController: StudioController = StudioController(viewModelScope) { registry.activeAudioEngine() }
    val studioBroadcastDiscoveryCoordinator: StudioBroadcastDiscoveryCoordinator = StudioBroadcastDiscoveryCoordinator(
        scope = viewModelScope,
        radioLeaseManagerProvider = { registry.activeRouter()?.radioLeaseManager },
        onStartTempScan = { setTempNearbyReceiving(true) },
        onStopTempScan = { setTempNearbyReceiving(false) },
        onStartCastDiscovery = { startCastDiscovery() }
    )

    val workspacesByPeerId: StateFlow<Map<String, PeerWorkspaceUiState>> = workspaceController.workspacesByPeerId
    val activeWorkspace: StateFlow<PeerWorkspaceUiState?> = workspaceController.activeWorkspace
    val isLocalDefaultDialerOrSms: StateFlow<Boolean> = dualPersonaController.isLocalDefaultDialerOrSms
    val activeCommsSource: StateFlow<CommsSourceTarget> = dualPersonaController.activeCommsSource
    val activeErrorBanner: StateFlow<AppErrorEvent?> = AppErrorReporter.activeBanner

    private val qrAndDiscoveryHelper: BridgeQrAndDiscoveryHelper by lazy {
        BridgeQrAndDiscoveryHelper(
            app = application,
            scope = viewModelScope,
            uiState = _uiState,
            settingsStore = settingsStore,
            activeRouterProvider = { registry.activeRouter() },
            fallbackQrPairingManager = registry.fallbackQrPairingManager,
            onSetPendingQrConnectPayload = { pendingQrConnectPayload = it }
        )
    }

    private val localSimAndCommsHelper: BridgeLocalSimAndCommsHelper by lazy {
        BridgeLocalSimAndCommsHelper(
            app = application,
            scope = viewModelScope,
            uiState = _uiState,
            connectedPeers = _connectedPeers,
            workspaceController = workspaceController,
            localContactsCallsEngine = localContactsCallsEngine,
            localSmsMmsEngine = localSmsMmsEngine,
            activeRouterProvider = { registry.activeRouter() },
            activeFileServerProvider = { registry.activeFileServer() }
        )
    }

    private val studioAndScannerHelper: BridgeStudioAndScannerHelper by lazy {
        BridgeStudioAndScannerHelper(
            app = application,
            uiState = _uiState,
            connectedPeers = _connectedPeers,
            studioController = studioController,
            activeRouterProvider = { registry.activeRouter() },
            activeUniversalCastEngineProvider = { registry.activeUniversalCastEngine() },
            activeAudioEngineProvider = { registry.activeAudioEngine() },
            activeTempNearbyEngineProvider = { registry.activeTempNearbyEngine() },
            onRespondToStudioGroupInvite = { accept, passcode -> respondToStudioGroupInvite(accept, passcode) },
            onLeaveOrCloseBroadcastGroup = { leaveOrCloseBroadcastGroup() }
        )
    }

    private val remoteAndDesktopFacade: BridgeRemoteAndDesktopFacade by lazy {
        BridgeRemoteAndDesktopFacade(
            app = application,
            scope = viewModelScope,
            uiState = _uiState,
            connectedPeers = _connectedPeers,
            registry = registry,
            onStartBtAndWifiDiscovery = {
                startBluetoothDiscoveryScan()
                startWifiDiscoveryScan()
            }
        )
    }

    private val filesAndPeerFacade: BridgeFilesAndPeerLifecycleFacade by lazy {
        BridgeFilesAndPeerLifecycleFacade(
            app = application,
            scope = viewModelScope,
            settingsStore = settingsStore,
            hardwareTelemetryProvider = hardwareTelemetryProvider,
            uiState = _uiState,
            connectedPeers = _connectedPeers,
            registry = registry,
            workspaceController = workspaceController,
            dualPersonaController = dualPersonaController,
            localSimAndCommsHelper = localSimAndCommsHelper,
            isLocalDefaultDialerOrSms = isLocalDefaultDialerOrSms,
            activeCommsSource = activeCommsSource
        )
    }

    private val settingsAndAudioFacade: BridgeSettingsAndAudioFacade by lazy {
        BridgeSettingsAndAudioFacade(
            app = application,
            scope = viewModelScope,
            settingsStore = settingsStore,
            uiState = _uiState,
            connectedPeers = _connectedPeers,
            registry = registry
        )
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val router = (service as? HybridTransportService.LocalBinder)?.getRouter() ?: return
            attachRouter(router)
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            boundRouter = null
            routerJob?.cancel()
            _connectedPeers.value = emptyList()
            startFallbackCollectorsIfUnbound()
        }
    }

    init {
        BankingAppPauseGuard.setEnabled(settingsStore.pauseForBankingAppsEnabled.value)
        val existingRouter = HybridTransportService.activeRouter
        if (existingRouter != null) {
            attachRouter(existingRouter)
            runCatching {
                application.bindService(
                    Intent(application, HybridTransportService::class.java),
                    serviceConn,
                    Context.BIND_AUTO_CREATE
                ).also { serviceBound = it }
            }
        } else {
            viewModelScope.launch {
                delay(150L)
                HybridTransportService.activeRouter?.let { attachRouter(it) }
                val bindSucceeded = runCatching {
                    application.bindService(
                        Intent(application, HybridTransportService::class.java),
                        serviceConn,
                        Context.BIND_AUTO_CREATE
                    ).also { serviceBound = it }
                }.getOrDefault(false)
                if (boundRouter == null) {
                    if (!bindSucceeded) {
                        startFallbackCollectorsIfUnbound()
                    } else {
                        delay(140L)
                        if (boundRouter == null) {
                            val active = HybridTransportService.activeRouter
                            if (active != null) attachRouter(active) else startFallbackCollectorsIfUnbound()
                        }
                    }
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val localSnap = filesAndPeerFacade.readLocalDeviceState(false)
            val capsList = PermissionRequirementChecker.buildCapabilityStatusList(application)
            _uiState.update { it.copy(localNode = localSnap, capabilities = capsList) }
            refreshSystemStatus()
            refreshLocalSimPersonalData()
        }
        viewModelScope.launch {
            combine(BankingAppPauseGuard.isPaused, BankingAppPauseGuard.activeBankingAppLabel) { paused, label ->
                _uiState.update { it.copy(isBankingCapturePaused = paused, activeBankingAppLabel = label) }
            }.collect()
        }
        viewModelScope.launch {
            CallNotificationListener.isConnected.collect { connected ->
                _uiState.update { it.copy(isNotificationListenerConnected = connected) }
            }
        }
        viewModelScope.launch {
            studioBroadcastDiscoveryCoordinator.state.collect { scannerState ->
                _uiState.update { it.copy(studioScannerState = scannerState) }
            }
        }
        viewModelScope.launch {
            _uiState
                .map { st ->
                    listOf(
                        st.audioEngine.ongoingGroups,
                        st.tempNearby.discoveredBroadcasts,
                        st.universalCast.discoveredSinks,
                        st.audioEngine.activeGroupId,
                        st.tempNearby.activeGuestSession?.sessionId,
                        st.universalCast.activeSink?.id,
                        st.savedPeers.map { it.deviceId }.toSet()
                    )
                }
                .distinctUntilChanged()
                .collect {
                    val st = _uiState.value
                    studioBroadcastDiscoveryCoordinator.updateInputs(
                        ongoingGroups = st.audioEngine.ongoingGroups,
                        tempBroadcasts = st.tempNearby.discoveredBroadcasts,
                        castSinks = st.universalCast.discoveredSinks,
                        activeGroupId = st.audioEngine.activeGroupId,
                        activeGuestSessionId = st.tempNearby.activeGuestSession?.sessionId,
                        activeCastSinkId = st.universalCast.activeSink?.id,
                        savedPeerIds = st.savedPeers.map { it.deviceId }.toSet()
                    )
                }
        }
        viewModelScope.launch {
            settingsStore.savedPeers.collect { peers -> _uiState.update { it.copy(savedPeers = peers) } }
        }
    }

    private fun startFallbackCollectorsIfUnbound() {
        if (boundRouter != null) return
        fallbackCollectorJob?.cancel()
        fallbackCollectorJob = registry.launchFallbackCollectors(workspaceController)
    }

    fun attachRouter(router: TransportRouter) {
        boundRouter = router
        fallbackCollectorJob?.cancel()
        fallbackCollectorJob = null
        routerJob?.cancel()
        pendingQrConnectPayload?.let { queued ->
            pendingQrConnectPayload = null
            router.connectFromQrPayload(queued)
        }
        routerJob = registry.launchRouterCollectors(
            router = router,
            workspaceController = workspaceController,
            dualPersonaController = dualPersonaController,
            isLocalDefaultDialerOrSms = isLocalDefaultDialerOrSms,
            activeCommsSource = activeCommsSource,
            onSetBackpackScopeOff = { setBackpackScopeMode(BackpackScopeMode.OFF) },
            onHandleIncomingPacket = { handleIncomingPacket(it) }
        )
    }

    override fun onCleared() {
        studioBroadcastDiscoveryCoordinator.stopScan()
        routerJob?.cancel()
        fallbackCollectorJob?.cancel()
        registry.fallbackWalkieTalkieController.destroy()
        if (serviceBound) {
            serviceBound = false
            runCatching { getApplication<Application>().unbindService(serviceConn) }
        }
        super.onCleared()
    }

    private fun handleIncomingPacket(packet: ControlPacket) {
        _incomingPackets.tryEmit(packet)
        if (packet is ControlPacket.MirroredNotificationPacket) {
            workspaceController.onNotificationReceived(packet)
        }
        when (packet) {
            is ControlPacket.ContactsSyncPacket -> {
                val peerId = packet.sourceDeviceId.ifBlank { _uiState.value.selectedWorkspacePeerId.orEmpty() }
                if (peerId.isNotBlank()) workspaceController.onPersonalDataUpdated(peerId, registry.activePersonalDataManager().state.value)
            }
            is ControlPacket.CallHistorySyncPacket -> {
                val peerId = packet.sourceDeviceId.ifBlank { _uiState.value.selectedWorkspacePeerId.orEmpty() }
                if (peerId.isNotBlank()) workspaceController.onPersonalDataUpdated(peerId, registry.activePersonalDataManager().state.value)
            }
            is ControlPacket.SmsSyncPacket -> {
                val peerId = packet.sourceDeviceId.ifBlank { _uiState.value.selectedWorkspacePeerId.orEmpty() }
                if (peerId.isNotBlank()) workspaceController.onPersonalDataUpdated(peerId, registry.activePersonalDataManager().state.value)
            }
            is ControlPacket.BtFileListPacket -> {
                val listing = packet.listing
                val peerId = _uiState.value.selectedWorkspacePeerId ?: _connectedPeers.value.firstOrNull()?.deviceId
                if (listing != null && !peerId.isNullOrBlank()) workspaceController.onDirectoryListingUpdated(peerId, listing)
            }
            is ControlPacket.DirectChatMessagePacket -> {
                val senderPeerId = packet.senderDeviceId.ifBlank {
                    _uiState.value.selectedWorkspacePeerId ?: _connectedPeers.value.firstOrNull()?.deviceId.orEmpty()
                }
                val peer = _connectedPeers.value.firstOrNull { it.deviceId == senderPeerId }
                deviceChatHubStore.onIncomingDirectChatPacket(
                    packet = packet,
                    fallbackPeerId = senderPeerId,
                    peerIp = peer?.ipAddress,
                    peerHttpPort = peer?.httpStreamPort ?: RemoteFileAndStreamServer.HTTP_PORT
                )
            }
            is ControlPacket.DirectChatDeletePacket -> {
                val senderPeerId = packet.senderDeviceId.ifBlank {
                    _uiState.value.selectedWorkspacePeerId ?: _connectedPeers.value.firstOrNull()?.deviceId.orEmpty()
                }
                deviceChatHubStore.onIncomingDirectChatDelete(packet, senderPeerId)
            }
            else -> Unit
        }
    }

    // Error Banner & Remote App Catalog
    fun dismissErrorBanner() = AppErrorReporter.dismissActiveBanner()
    fun requestRemoteAppCatalog(targetPeerId: String? = null) { registry.activeRouter()?.requestRemoteAppCatalog(targetPeerId) }
    fun launchRemoteAppOnPeer(app: RemoteAppEntry, targetPeerId: String? = null) { registry.activeRouter()?.launchRemoteAppOnPeer(app, targetPeerId) }
    fun ensureQuickDropWebAndFtpStarted() = Unit

    // Security & Offline Mesh
    fun openSecurityVerificationDialog(peerId: String?) = remoteAndDesktopFacade.openSecurityVerificationDialog(peerId)
    fun togglePeerManuallyVerified(peerId: String, verified: Boolean) = remoteAndDesktopFacade.togglePeerManuallyVerified(peerId, verified)
    fun acceptChangedPeerCertificate(peerId: String, peerName: String, newFingerprint: String) = remoteAndDesktopFacade.acceptChangedPeerCertificate(peerId, peerName, newFingerprint)
    fun dismissMitmSecurityAlert() = remoteAndDesktopFacade.dismissMitmSecurityAlert()
    fun sendOfflineMeshMessage(text: String, targetDeviceId: String = "*") = remoteAndDesktopFacade.sendOfflineMeshMessage(text, targetDeviceId)
    fun sendOfflineMeshTyping(isTyping: Boolean) = remoteAndDesktopFacade.sendOfflineMeshTyping(isTyping)
    fun sendOfflineMeshVoiceMarker(targetDeviceId: String = "*") = remoteAndDesktopFacade.sendOfflineMeshVoiceMarker(targetDeviceId)
    fun playOfflineMeshVoiceClip(adpcmBase64: String) = remoteAndDesktopFacade.playOfflineMeshVoiceClip(adpcmBase64)

    // Remote Screen Control & Desktop Trackpad
    fun setRemoteHostDialogVisible(visible: Boolean) = remoteAndDesktopFacade.setRemoteHostDialogVisible(visible)
    fun startRemoteScreenHost(mediaProjection: MediaProjection?) = remoteAndDesktopFacade.startRemoteScreenHost(mediaProjection)
    fun stopRemoteScreenHost() = remoteAndDesktopFacade.stopRemoteScreenHost()
    fun connectNativeRemoteViewer(hostIp: String, pairingCode: String, deviceName: String = hostIp) = remoteAndDesktopFacade.connectNativeRemoteViewer(hostIp, pairingCode, deviceName)
    fun closeNativeRemoteViewer() = remoteAndDesktopFacade.closeNativeRemoteViewer()
    fun attachRemoteViewerSurface(surface: Surface?) = remoteAndDesktopFacade.attachRemoteViewerSurface(surface)
    fun sendRemoteViewerTap(normX: Float, normY: Float) = remoteAndDesktopFacade.sendRemoteViewerTap(normX, normY)
    fun sendRemoteViewerTouch(action: String, normX: Float, normY: Float) = remoteAndDesktopFacade.sendRemoteViewerTouch(action, normX, normY)
    fun sendRemoteViewerKey(key: String) = remoteAndDesktopFacade.sendRemoteViewerKey(key)
    fun sendRemoteViewerText(text: String) = remoteAndDesktopFacade.sendRemoteViewerText(text)
    fun requestRemoteViewerKeyframe() = remoteAndDesktopFacade.requestRemoteViewerKeyframe()
    fun toggleRemoteViewerMute(muted: Boolean) = remoteAndDesktopFacade.toggleRemoteViewerMute(muted)
    fun updateDesktopWorkspace(next: DesktopWorkspaceState) = remoteAndDesktopFacade.updateDesktopWorkspace(next)
    fun moveDesktopTrackpadCursor(dx: Float, dy: Float) = remoteAndDesktopFacade.moveDesktopTrackpadCursor(dx, dy)
    fun sendDesktopTrackpadTap() = remoteAndDesktopFacade.sendDesktopTrackpadTap()
    fun sendDesktopTrackpadSecondaryTap() = remoteAndDesktopFacade.sendDesktopTrackpadSecondaryTap()
    fun sendDesktopTrackpadScroll(dx: Float, dy: Float) = remoteAndDesktopFacade.sendDesktopTrackpadScroll(dx, dy)
    fun handleDesktopTrackpadPinchZoom(scaleFactor: Float) = remoteAndDesktopFacade.handleDesktopTrackpadPinchZoom(scaleFactor)
    fun sendDesktopTrackpadThreeFingerAction(action: TouchpadAction) = remoteAndDesktopFacade.sendDesktopTrackpadThreeFingerAction(action)
    fun startCableDesktopPresentation(activityContext: Context) = remoteAndDesktopFacade.startCableDesktopPresentation(activityContext)
    fun stopCableDesktopPresentation() = remoteAndDesktopFacade.stopCableDesktopPresentation()
    fun refreshExternalDisplays() = remoteAndDesktopFacade.refreshExternalDisplays()
    fun openDeveloperOptionsForDesktop(ctx: Context) = remoteAndDesktopFacade.openDeveloperOptionsForDesktop(ctx)

    // Audio Accessory Hub
    fun startBluetoothAudioAccessoryScan() = remoteAndDesktopFacade.startBluetoothAudioAccessoryScan()
    fun stopBluetoothAudioAccessoryScan() = remoteAndDesktopFacade.stopBluetoothAudioAccessoryScan()
    fun refreshDetectedAudioAccessories() = remoteAndDesktopFacade.refreshDetectedAudioAccessories()
    fun addBluetoothAudioAccessory(candidate: BluetoothAudioCandidate) = remoteAndDesktopFacade.addBluetoothAudioAccessory(candidate)
    fun removeAudioAccessory(macAddress: String) = remoteAndDesktopFacade.removeAudioAccessory(macAddress)
    fun renameAudioAccessory(macAddress: String, newAlias: String) = remoteAndDesktopFacade.renameAudioAccessory(macAddress, newAlias)
    fun openAudioAccessoryWorkspace(macAddress: String) = remoteAndDesktopFacade.openAudioAccessoryWorkspace(macAddress)
    fun closeAudioAccessoryWorkspace() = remoteAndDesktopFacade.closeAudioAccessoryWorkspace()
    fun connectAudioAccessory(macAddress: String) = remoteAndDesktopFacade.connectAudioAccessory(macAddress)
    fun disconnectAudioAccessory(macAddress: String) = remoteAndDesktopFacade.disconnectAudioAccessory(macAddress)
    fun refreshAudioAccessory(macAddress: String) = remoteAndDesktopFacade.refreshAudioAccessory(macAddress)
    fun setAccessoryAncMode(macAddress: String, mode: AncMode) = remoteAndDesktopFacade.setAccessoryAncMode(macAddress, mode)
    fun setAccessoryWindNoise(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessoryWindNoise(macAddress, enabled)
    fun setAccessoryVocalBoost(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessoryVocalBoost(macAddress, enabled)
    fun setAccessoryEqPreset(macAddress: String, preset: AccessoryEqPreset) = remoteAndDesktopFacade.setAccessoryEqPreset(macAddress, preset)
    fun setAccessoryCustom10BandEq(macAddress: String, gainsDb: List<Int>) = remoteAndDesktopFacade.setAccessoryCustom10BandEq(macAddress, gainsDb)
    fun setAccessorySpatialAudio(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessorySpatialAudio(macAddress, enabled)
    fun setAccessoryDynamicBass(macAddress: String, enabled: Boolean, level: Int) = remoteAndDesktopFacade.setAccessoryDynamicBass(macAddress, enabled, level)
    fun setAccessoryVolumeEnhancer(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessoryVolumeEnhancer(macAddress, enabled)
    fun setAccessoryDualConnection(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessoryDualConnection(macAddress, enabled)
    fun refreshAccessoryPairedHosts(macAddress: String) = remoteAndDesktopFacade.refreshAccessoryPairedHosts(macAddress)
    fun connectAccessorySecondaryHost(macAddress: String, hostMac: ByteArray) = remoteAndDesktopFacade.connectAccessorySecondaryHost(macAddress, hostMac)
    fun disconnectAccessorySecondaryHost(macAddress: String, hostMac: ByteArray) = remoteAndDesktopFacade.disconnectAccessorySecondaryHost(macAddress, hostMac)
    fun swapAccessorySecondaryHost(macAddress: String, currentMac: ByteArray, targetMac: ByteArray) = remoteAndDesktopFacade.swapAccessorySecondaryHost(macAddress, currentMac, targetMac)
    fun setAccessoryControlMapping(macAddress: String, entries: List<ButtonConfigEntry>) = remoteAndDesktopFacade.setAccessoryControlMapping(macAddress, entries)
    fun setAccessoryDualTouchGameMode(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessoryDualTouchGameMode(macAddress, enabled)
    fun setAccessoryGameMode(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessoryGameMode(macAddress, enabled)
    fun setAccessoryAutoAnswer(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessoryAutoAnswer(macAddress, enabled)
    fun setAccessoryFindMyPhone(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessoryFindMyPhone(macAddress, enabled)
    fun setAccessoryInEarDetection(macAddress: String, enabled: Boolean) = remoteAndDesktopFacade.setAccessoryInEarDetection(macAddress, enabled)
    fun startAccessoryFitTest(macAddress: String) = remoteAndDesktopFacade.startAccessoryFitTest(macAddress)
    fun setAccessoryFindEarbuds(macAddress: String, ringing: Boolean) = remoteAndDesktopFacade.setAccessoryFindEarbuds(macAddress, ringing)
    fun dismissAccessoryFindMyPhone() = remoteAndDesktopFacade.dismissAccessoryFindMyPhone()
    fun openSystemMediaOutputSwitcher() = remoteAndDesktopFacade.openSystemMediaOutputSwitcher()

    // Walkie-Talkie, Quick Share, Clipboard & Device Chat Hub
    fun toggleWalkieTalkieForPeer(peerId: String, hasMicPermission: Boolean): Boolean = remoteAndDesktopFacade.toggleWalkieTalkieForPeer(peerId, hasMicPermission)
    fun stopWalkieTalkie() = remoteAndDesktopFacade.stopWalkieTalkie()
    fun openQuickShareSheet() = remoteAndDesktopFacade.openQuickShareSheet()
    fun closeQuickShareSheet() = remoteAndDesktopFacade.closeQuickShareSheet()
    fun requestOpenStudioVideoTab() = remoteAndDesktopFacade.requestOpenStudioVideoTab()
    fun consumeOpenStudioTabRequest() { _uiState.update { it.copy(pendingOpenStudioTab = false) } }
    fun shareQuickFiles(uris: List<Uri>) = remoteAndDesktopFacade.shareQuickFiles(uris)
    fun onExternalShareUrisReceived(uris: List<Uri>) = remoteAndDesktopFacade.onExternalShareReceived(uris, "")
    fun onExternalShareReceived(uris: List<Uri>, sharedText: String = "") = remoteAndDesktopFacade.onExternalShareReceived(uris, sharedText)
    fun confirmExternalShareToPeers(targets: List<Pair<String, String>>) = remoteAndDesktopFacade.confirmExternalShareToPeers(targets)
    fun dismissExternalShareAndForwardSheet() = remoteAndDesktopFacade.dismissExternalShareAndForwardSheet()
    fun setDeviceChatFilter(filter: DeviceChatFilter) = remoteAndDesktopFacade.setDeviceChatFilter(filter)
    fun readClipboardForDeviceChat(): String = remoteAndDesktopFacade.readClipboardForDeviceChat()
    fun copyDeviceChatText(text: String) = remoteAndDesktopFacade.copyDeviceChatText(text)
    fun sendDeviceChatText(peerId: String, text: String) = remoteAndDesktopFacade.sendDeviceChatText(peerId, text)
    fun sendDeviceChatMediaUris(peerId: String, peerDisplayName: String, uris: List<Uri>) = remoteAndDesktopFacade.sendDeviceChatMediaUris(peerId, peerDisplayName, uris)
    fun startDeviceChatVoiceRecording(peerId: String): Boolean = remoteAndDesktopFacade.startDeviceChatVoiceRecording(peerId)
    fun stopDeviceChatVoiceRecording(sendToPeer: Boolean, peerDisplayName: String) = remoteAndDesktopFacade.stopDeviceChatVoiceRecording(sendToPeer, peerDisplayName)
    fun togglePlayDeviceChatAudio(item: DeviceChatItem) = remoteAndDesktopFacade.togglePlayDeviceChatAudio(item)
    fun saveDeviceChatItemToDownloads(item: DeviceChatItem) = remoteAndDesktopFacade.saveDeviceChatItemToDownloads(item)
    fun requestForwardDeviceChatItem(item: DeviceChatItem) = remoteAndDesktopFacade.requestForwardDeviceChatItem(item)
    fun confirmForwardDeviceChatItem(targetPeerId: String, targetDisplayName: String, sourceDisplayName: String) = remoteAndDesktopFacade.confirmForwardDeviceChatItem(targetPeerId, targetDisplayName, sourceDisplayName)
    fun deleteDeviceChatItem(peerId: String, messageId: String) = remoteAndDesktopFacade.deleteDeviceChatItem(peerId, messageId)
    fun clearDeviceChatBanner() = remoteAndDesktopFacade.clearDeviceChatBanner()
    fun clearQuickShareHosting() = remoteAndDesktopFacade.clearQuickShareHosting()
    fun toggleStandaloneFtpServer(): Boolean = remoteAndDesktopFacade.toggleStandaloneFtpServer()
    fun setStandaloneFtpServerEnabled(enabled: Boolean): Boolean = remoteAndDesktopFacade.setStandaloneFtpServerEnabled(enabled)
    fun shareFilesViaBluetoothOpp(uris: List<Uri>): Boolean = remoteAndDesktopFacade.shareFilesViaBluetoothOpp(uris)
    fun shareViaSystemAppChooser(uris: List<Uri> = emptyList(), text: String? = null): Boolean = remoteAndDesktopFacade.shareViaSystemAppChooser(uris, text)
    fun sendClipboardNow(customText: String? = null): Boolean = remoteAndDesktopFacade.sendClipboardNow(customText)
    fun setAutoSyncClipboard(enabled: Boolean) = remoteAndDesktopFacade.setAutoSyncClipboard(enabled)
    fun copyClipboardHistoryEntry(text: String) = remoteAndDesktopFacade.copyClipboardHistoryEntry(text)

    // Universal Cast & Studio Scanner
    fun setCastProtocol(protocol: CastProtocolType) = studioAndScannerHelper.setCastProtocol(protocol)
    fun setCastContentMode(mode: CastContentMode) = studioAndScannerHelper.setCastContentMode(mode)
    fun setCastReceiverEnabled(enabled: Boolean) = studioAndScannerHelper.setCastReceiverEnabled(enabled)
    fun openCastReceiverFullScreen(open: Boolean) = studioAndScannerHelper.openCastReceiverFullScreen(open)
    fun attachCastReceiverSurface(surface: Surface?) = studioAndScannerHelper.attachCastReceiverSurface(surface)
    fun startCastDiscovery() = studioAndScannerHelper.startCastDiscovery()
    fun startCastSenderSession(targetIp: String, protocol: CastProtocolType = _uiState.value.universalCast.selectedProtocol, enableDesktopMode: Boolean = false, mediaProjection: MediaProjection? = null) =
        studioAndScannerHelper.startCastSenderSession(targetIp, protocol, enableDesktopMode, mediaProjection)
    fun startAudioCastToPeers() = studioAndScannerHelper.startAudioCastToPeers()
    fun startCameraAndMicCast(targetIp: String, enableLocalMonitor: Boolean = false) = studioAndScannerHelper.startCameraAndMicCast(targetIp, enableLocalMonitor)
    fun stopCastSenderSession() = studioAndScannerHelper.stopCastSenderSession()
    fun respondToCastConsent(sessionId: String, accepted: Boolean) = studioAndScannerHelper.respondToCastConsent(sessionId, accepted)
    fun requestPeerCastScreen(targetIp: String) = studioAndScannerHelper.requestPeerCastScreen(targetIp)
    fun setLowBatteryAutoGateEnabled(enabled: Boolean) = registry.activePowerTaskGateMonitor().setAutoGateEnabled(enabled)
    fun clearActivityLog() { (registry.activeRouter()?.activityLogStore ?: registry.fallbackActivityLogStore).clearAll() }

    // Per-Peer Workspace, Local SIM & Comms
    fun openDeviceWorkspace(peerId: String) {
        val clean = peerId.trim().ifEmpty { return }
        val peer = _connectedPeers.value.firstOrNull { it.deviceId == clean }
        val saved = _uiState.value.savedPeers.firstOrNull { it.deviceId == clean }
        workspaceController.openDeviceWorkspace(clean, peer, saved)
        _uiState.update { it.copy(selectedWorkspacePeerId = clean) }
    }
    fun closeDeviceWorkspace() { workspaceController.closeDeviceWorkspace(); _uiState.update { it.copy(selectedWorkspacePeerId = null) } }
    fun ensureDefaultWorkspacePeerSelected(): String? {
        val resolved = _uiState.value.selectedWorkspacePeerId
            ?: _connectedPeers.value.firstOrNull()?.deviceId
            ?: _uiState.value.savedPeers.firstOrNull()?.deviceId
        if (!resolved.isNullOrBlank()) openDeviceWorkspace(resolved)
        return resolved
    }
    fun dialNumberForPeer(peerId: String, number: String, simSlotIndex: Int = -1) = workspaceController.dialNumber(peerId, number, simSlotIndex)
    fun sendSmsForPeer(peerId: String, addr: String, body: String, threadId: Long? = null, simSlotIndex: Int = -1) = workspaceController.sendSms(peerId, addr, body, threadId, simSlotIndex)
    fun selectSmsThreadForPeer(peerId: String, threadId: Long, addr: String? = null) = workspaceController.selectSmsThread(peerId, threadId, addr)
    fun syncContactsForPeer(peerId: String) = workspaceController.requestSync(peerId, DataSyncScope.CONTACTS)
    fun syncCallHistoryForPeer(peerId: String) = workspaceController.requestSync(peerId, DataSyncScope.CALL_HISTORY)
    fun syncSmsThreadsForPeer(peerId: String) = workspaceController.requestSync(peerId, DataSyncScope.SMS_THREADS)
    fun openDirectoryForPeer(peerId: String, path: String) = localSimAndCommsHelper.openDirectoryForPeer(peerId, path)
    fun selectBucketFilterForPeer(peerId: String, filter: MediaBucketFilter) = localSimAndCommsHelper.selectBucketFilterForPeer(peerId, filter)
    fun mutateContactForPeer(peerId: String, cmd: ControlPacket.RemoteContactMutationCommand) = workspaceController.mutateContact(peerId, cmd)
    fun deleteCallLogForPeer(peerId: String, callLogId: Long) = workspaceController.deleteCallLogs(peerId, listOf(callLogId))
    fun sendRemoteInputJsonForPeer(peerId: String, commandJson: String) {
        registry.activeRouter()?.sendPacket(ControlPacket.RemoteInputCommandPacket(commandJson = commandJson), targetDeviceId = peerId.takeIf { it.isNotBlank() })
    }
    fun downloadEntryForPeer(peerId: String, entry: RemoteFileEntry, dest: File? = null) = localSimAndCommsHelper.downloadEntryForPeer(peerId, entry, dest)
    fun refreshLocalSimPersonalData() = localSimAndCommsHelper.refreshLocalSimPersonalData()
    fun loadLocalSmsThreadMessages(threadId: Long) = localSimAndCommsHelper.loadLocalSmsThreadMessages(threadId)
    fun dialLocalSimNumber(phoneNumber: String, simSlotIndex: Int = -1) = localSimAndCommsHelper.dialLocalSimNumber(phoneNumber, simSlotIndex)
    fun sendLocalSimSms(recipientAddress: String, messageBody: String, threadId: Long? = null, simSlotIndex: Int = -1) = localSimAndCommsHelper.sendLocalSimSms(recipientAddress, messageBody, threadId, simSlotIndex)
    fun deleteLocalCallLog(callLogId: Long) = localSimAndCommsHelper.deleteLocalCallLog(callLogId)
    fun mutateLocalContact(cmd: ControlPacket.RemoteContactMutationCommand) = localSimAndCommsHelper.mutateLocalContact(cmd)

    fun dialNumberWithSim(phoneNumber: String, simSlotIndex: Int = -1) {
        val clean = phoneNumber.trim().ifEmpty { return }
        val peerId = _uiState.value.selectedWorkspacePeerId
        if (!peerId.isNullOrBlank()) workspaceController.dialNumber(peerId, clean, simSlotIndex) else dialLocalSimNumber(clean, simSlotIndex)
    }
    fun dialFromCompanion(phoneNumber: String, simSlotIndex: Int = -1) = dialNumberWithSim(phoneNumber, simSlotIndex)
    fun sendSmsReply(recipientAddress: String, messageBody: String, threadId: Long? = null, simSlotIndex: Int = -1) {
        val cleanAddr = recipientAddress.trim()
        val cleanBody = messageBody.trim()
        if (cleanAddr.isEmpty() || cleanBody.isEmpty()) return
        val peerId = _uiState.value.selectedWorkspacePeerId
        if (!peerId.isNullOrBlank()) workspaceController.sendSms(peerId, cleanAddr, cleanBody, threadId, simSlotIndex)
        else sendLocalSimSms(cleanAddr, cleanBody, threadId, simSlotIndex)
    }
    fun loadSmsThreadMessages(threadId: Long, recipientAddress: String? = null) {
        _uiState.value.selectedWorkspacePeerId?.let { selectSmsThreadForPeer(it, threadId, recipientAddress) } ?: loadLocalSmsThreadMessages(threadId)
    }
    fun syncContactsNow() { _uiState.value.selectedWorkspacePeerId?.let { syncContactsForPeer(it) } ?: refreshLocalSimPersonalData() }
    fun syncCallHistoryNow() { _uiState.value.selectedWorkspacePeerId?.let { syncCallHistoryForPeer(it) } ?: refreshLocalSimPersonalData() }
    fun syncSmsThreadsNow() { _uiState.value.selectedWorkspacePeerId?.let { syncSmsThreadsForPeer(it) } ?: refreshLocalSimPersonalData() }
    fun loadOlderCommsPage(scope: DataSyncScope) {
        val peerId = _uiState.value.selectedWorkspacePeerId ?: run { refreshLocalSimPersonalData(); return }
        val mgr = registry.activePersonalDataManager()
        mgr.setActivePeerId(peerId)
        mgr.loadNextPage(scope, isHubRole = false)
        workspaceController.onPersonalDataUpdated(peerId, mgr.state.value)
    }
    fun copyOtpToClipboard(otpCode: String) {
        val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("OTP", otpCode))
    }
    fun dismissMirroredNotification(key: String, peerId: String? = null) = filesAndPeerFacade.dismissMirroredNotification(key, peerId)
    fun replyMirroredNotification(key: String, text: String, peerId: String? = null) = filesAndPeerFacade.replyMirroredNotification(key, text, peerId)
    fun triggerMirroredNotificationQuickAction(key: String, actionLabel: String, peerId: String? = null) = filesAndPeerFacade.triggerMirroredNotificationQuickAction(key, actionLabel, peerId)
    fun requestInstantNotificationSync(peerId: String? = null) = filesAndPeerFacade.requestInstantNotificationSync(peerId)
    fun syncAllPersonalDataAndNotificationsNow(peerId: String? = null) {
        val target = peerId ?: _uiState.value.selectedWorkspacePeerId ?: _connectedPeers.value.firstOrNull()?.deviceId
        syncContactsNow(); syncCallHistoryNow(); syncSmsThreadsNow()
        val router = registry.activeRouter()
        if (!target.isNullOrBlank()) {
            router?.triggerAutoPersonalDataSyncOnConnect(target)
            router?.requestInstantNotificationSync(target)
        } else {
            registry.activePersonalDataManager().requestAllDataFromHost(DataSyncScope.ALL)
            router?.requestInstantNotificationSync(null)
        }
    }
    fun clearMirroredNotificationsForPeer(peerId: String? = null) {
        val target = peerId ?: _uiState.value.selectedWorkspacePeerId ?: return
        workspaceController.onClearAllNotifications(target)
    }
    fun setActiveCommsSource(source: CommsSourceTarget) = filesAndPeerFacade.setActiveCommsSource(source)
    fun sendCallAction(cmd: CallActionType, audioRoute: AudioRouteTarget = AudioRouteTarget.AUTO, targetCallId: String? = null) {
        registry.activeTelecomBridge().sendCallActionToHost(cmd, null, audioRoute, targetCallId = targetCallId)
    }
    fun sendCallDtmf(digit: Char) { registry.activeTelecomBridge().sendDtmfDigit(digit) }
    fun toggleCallHold() { sendCallAction(if (_uiState.value.callBridge.isOnHold) CallActionType.UNHOLD else CallActionType.HOLD) }
    fun dismissCallOverlay() { _uiState.update { it.copy(isCallOverlayDismissed = true) } }
    fun reopenCallOverlay() { _uiState.update { it.copy(isCallOverlayDismissed = false) } }
    fun dismissCommsCapabilityNotice() { settingsStore.setDismissedCommsCapabilityNotice(true); _uiState.update { it.copy(dismissedCommsCapabilityNotice = true) } }
    fun dismissFilesStorageNotice() { settingsStore.setDismissedFilesStorageNotice(true); _uiState.update { it.copy(dismissedFilesStorageNotice = true) } }
    fun dismissDialerInfoNotice() { settingsStore.setDismissedDialerInfoNotice(true); _uiState.update { it.copy(dismissedDialerInfoNotice = true) } }
    fun dismissNotificationsInfoNotice() { settingsStore.setDismissedNotificationsInfoNotice(true); _uiState.update { it.copy(dismissedNotificationsInfoNotice = true) } }
    fun dismissAudioInfoNotice() { settingsStore.setDismissedAudioInfoNotice(true); _uiState.update { it.copy(dismissedAudioInfoNotice = true) } }

    // Audio / Studio
    fun getExoPlayerOrNull(): ExoPlayer? = registry.activeAudioEngine().getExoPlayerOrNull()
    fun getRemoteStreamExoPlayer(): ExoPlayer? = registry.activeAudioEngine().getExoPlayerOrNull()
    fun createStudioBroadcastGroup(
        streamType: StudioStreamType = StudioStreamType.LOCAL_AUDIO,
        mediaTitle: String? = null,
        targetPeerIds: Set<String>? = null,
        isPasswordProtected: Boolean = false,
        groupPassword: String = "",
        customGroupName: String? = null
    ) = registry.activeAudioEngine().createStudioBroadcastGroup(streamType, mediaTitle, targetPeerIds, isPasswordProtected, groupPassword, customGroupName)
    fun renameStudioBroadcastGroup(newName: String) { registry.activeAudioEngine().renameBroadcastGroup(newName) }
    fun leaveOrCloseBroadcastGroup() = settingsAndAudioFacade.leaveOrCloseBroadcastGroup()
    fun setGroupMemberVolume(peerId: String, volume: Float) { registry.activeAudioEngine().setGroupMemberVolume(peerId, volume) }
    fun setGroupMemberPosition(peerId: String, position: SpeakerPosition) { registry.activeAudioEngine().setGroupMemberPosition(peerId, position) }
    fun applyAutoSurroundLayout() { registry.activeAudioEngine().applyAutoSurroundLayout() }
    fun setSpatialSourcePosition(x: Float, y: Float) { registry.activeAudioEngine().setSpatialSourcePosition(x, y) }
    fun set8dOrbitEnabled(enabled: Boolean) { registry.activeAudioEngine().set8dOrbitEnabled(enabled) }
    fun setLocalSpeakerMonitorEnabled(enabled: Boolean) = settingsAndAudioFacade.setLocalSpeakerMonitorEnabled(enabled)
    fun setAudioQualityPreset(preset: AudioQualityPreset) = settingsAndAudioFacade.setAudioQualityPreset(preset)
    fun setAudioEqPreset(preset: AudioEqPreset) = settingsAndAudioFacade.setAudioEqPreset(preset)
    fun setCustomEqBandDb(bandIndex: Int, gainDb: Float) { registry.activeAudioEngine().setCustomEqBandDb(bandIndex, gainDb) }
    fun resetCustomEqBands() { registry.activeAudioEngine().resetCustomEqBands() }
    fun setPlaybackSpeed(speed: Float) { registry.activeAudioEngine().setPlaybackSpeed(speed) }
    fun setPlaybackPitch(pitch: Float) { registry.activeAudioEngine().setPlaybackPitch(pitch) }
    fun setMicGainBoostDb(boostDb: Float) { registry.activeAudioEngine().setMicGainBoostDb(boostDb) }
    fun respondToStudioGroupInvite(accept: Boolean, enteredPassword: String = ""): Boolean = registry.activeAudioEngine().respondToStudioGroupInvite(accept, enteredPassword)
    fun toggleGroupMemberAudio(peerId: String, enabled: Boolean? = null) = settingsAndAudioFacade.toggleGroupMemberAudio(peerId, enabled)
    fun toggleSecondaryReceiver() = settingsAndAudioFacade.toggleSecondaryReceiver()
    fun toggleSecondaryReceiver(peerId: String) = toggleGroupMemberAudio(peerId)
    fun startSystemAudioCapture(projection: MediaProjection): Boolean = registry.activeAudioEngine().startSystemAudioCapture(projection)
    fun stopSystemAudioCapture() { registry.activeAudioEngine().stopSystemAudioCapture() }
    fun startLiveMicCapture(enableLocalMonitor: Boolean = settingsStore.localSpeakerMonitorEnabled.value): Boolean = registry.activeAudioEngine().startLiveMicCapture(enableLocalMonitor)
    fun stopLiveMicCapture() { registry.activeAudioEngine().stopLiveMicCapture() }
    fun prepareLocalMedia(contentUri: Uri) { viewModelScope.launch { registry.activeAudioEngine().prepareLocalMedia(contentUri) } }
    fun closeMediaPlayer() { registry.activeAudioEngine().closeMediaPlayer() }
    fun toggleSubtitles() { registry.activeAudioEngine().toggleSubtitles() }
    fun cycleAudioTrack() { registry.activeAudioEngine().cycleAudioTrack() }
    fun castFileEntryToStudio(entry: RemoteFileEntry) = settingsAndAudioFacade.castFileEntryToStudio(entry)
    fun dispatchMediaSyncAction(action: MediaSyncAction, posMs: Long = -1L) { registry.activeAudioEngine().dispatchMediaSyncCommand(action, posMs) }
    fun seekLocalMediaDelta(deltaMs: Long) { if (deltaMs >= 0) registry.activeAudioEngine().skipForward10s() else registry.activeAudioEngine().skipBackward10s() }
    fun seekToPositionMs(posMs: Long) { registry.activeAudioEngine().seekToExactPositionMs(posMs) }
    fun syncAudioClocks() { viewModelScope.launch { registry.activeAudioEngine().syncClocksWithPeers() } }
    fun setMasterSpeakerDelayMs(dMs: Long) { registry.activeAudioEngine().setMasterSpeakerDelayMs(dMs) }
    fun setActionDelayMs(dMs: Long) { registry.activeAudioEngine().setActionDelayMs(dMs) }
    fun setPerDeviceAcousticOffsetMs(peerId: String, offMs: Long) { registry.activeAudioEngine().setPerDeviceAcousticOffsetMs(peerId, offMs) }

    // Files & Peer Transport
    fun openFileExplorer() = filesAndPeerFacade.openFileExplorer()
    fun navigateRemotePath(path: String) = filesAndPeerFacade.navigateRemotePath(path)
    fun selectRemoteBucketFilter(filter: MediaBucketFilter) = filesAndPeerFacade.selectRemoteBucketFilter(filter)
    fun downloadRemoteFile(entry: RemoteFileEntry, dest: File? = null) = filesAndPeerFacade.downloadRemoteFile(entry, dest)
    fun uploadLocalUriToPeer(sourceUri: Uri, destinationDir: String = "") = filesAndPeerFacade.uploadLocalUriToPeer(sourceUri, destinationDir)
    fun approveIncomingFileTransfer(transferId: String) { registry.activeFileServer().approveIncomingTransfer(transferId) }
    fun cancelOrRemoveFileTransfer(transferId: String) { registry.activeFileServer().cancelOrRemoveTransfer(transferId) }
    fun clearCompletedFileTransfers() { registry.activeFileServer().clearCompletedTransfers() }
    fun streamRemoteMedia(entry: RemoteFileEntry) = filesAndPeerFacade.streamRemoteMedia(entry)
    fun closeRemoteMediaStream() { registry.activeFileServer().clearActiveStream() }
    fun clearRemoteMediaStream() = closeRemoteMediaStream()
    fun requestHighBandwidthP2p() { registry.activeRouter()?.requestHighBandwidthLink() }
    fun startBluetoothDiscoveryScan(): Boolean = registry.activeRouter()?.startBtDiscoveryScan() ?: false
    fun startWifiDiscoveryScan(): Boolean = registry.activeRouter()?.startWifiDiscoveryScan() ?: false
    fun refreshNearbyDevices(mode: QrTransportMode? = null): Boolean = registry.activeRouter()?.refreshNearbyDevices(mode) ?: false
    fun cancelActiveConnectAttempt() { registry.activeRouter()?.cancelActiveConnectAttempt() }
    fun dismissConnectAttemptBanner() { registry.activeRouter()?.dismissConnectAttemptBanner() }
    fun stopBluetoothDiscoveryScan() { registry.activeRouter()?.stopBtDiscoveryScan() }
    fun connectSavedOrScannedPeer(device: DiscoveredBtDevice) = filesAndPeerFacade.connectSavedOrScannedPeer(device)
    fun connectSavedOrScannedPeer(peerId: String) = filesAndPeerFacade.connectSavedOrScannedPeer(peerId)
    fun initiateStandaloneWifiDirectConnect() { registry.activeRouter()?.initiateStandaloneWifiDirectConnect() }
    fun requestHostStoragePermission(peerId: String? = null) = filesAndPeerFacade.requestHostStoragePermission(peerId)
    fun connectBluetoothDevice(macAddress: String) = filesAndPeerFacade.connectBluetoothDevice(macAddress)
    fun connectLanPeer(peer: DiscoveredLanPeer) = filesAndPeerFacade.connectLanPeer(peer)
    fun connectBluetoothDevice(device: DiscoveredBtDevice) = connectSavedOrScannedPeer(device)
    fun initiatePairingWithBtPeer(device: DiscoveredBtDevice) = filesAndPeerFacade.initiatePairingWithBtPeer(device)
    fun initiatePairingWithLanPeer(peer: DiscoveredLanPeer) = filesAndPeerFacade.initiatePairingWithLanPeer(peer)
    fun connectWifiDirectPeer(peer: WifiDirectPeerInfo) = filesAndPeerFacade.connectWifiDirectPeer(peer)
    fun acceptIncomingPairing() = filesAndPeerFacade.acceptIncomingPairing()
    fun declineIncomingPairing() = filesAndPeerFacade.declineIncomingPairing()
    fun disconnectBluetoothDevice(deviceId: String) { registry.activeRouter()?.disconnectBtDevice(deviceId) }
    fun upsertSavedPeer(record: SavedPeerRecord) { settingsStore.upsertSavedPeer(record); _uiState.update { it.copy(savedPeers = settingsStore.savedPeers.value) } }
    fun removeSavedPeer(deviceId: String) = filesAndPeerFacade.removeSavedPeer(deviceId)
    fun connectByIp(ip: String) = filesAndPeerFacade.connectByIp(ip)
    fun shutDownAppCompletely() = HybridTransportService.shutDownApp(getApplication())
    fun clearAllSavedDevices() = filesAndPeerFacade.clearAllSavedDevices()
    fun renameSavedPeer(deviceId: String, name: String) { settingsStore.renameSavedPeer(deviceId, name); _uiState.update { it.copy(savedPeers = settingsStore.savedPeers.value) } }
    fun disconnectPeerKeepSaved(deviceId: String) { registry.activeRouter()?.disconnectPeerKeepSaved(deviceId) }
    fun refreshSystemStatus() = filesAndPeerFacade.refreshSystemStatus()
    fun sendHeartbeatPulseAndRefreshStatus() {
        refreshSystemStatus()
        registry.activeRouter()?.sendHeartbeatPulseNow(preferredPeerId = _uiState.value.selectedWorkspacePeerId)
    }

    // QR Pairing
    fun prepareWifiDirectQrGroup() = qrAndDiscoveryHelper.prepareWifiDirectQrGroup()
    fun prepareBluetoothQrHost() = qrAndDiscoveryHelper.prepareBluetoothQrHost()
    fun isBluetoothDiscoverable(): Boolean = qrAndDiscoveryHelper.isBluetoothDiscoverable()
    fun bindQrPreviewTextureView(textureView: TextureView) = qrAndDiscoveryHelper.bindQrPreviewTextureView(textureView)
    fun buildLocalQrPairingPayload(mode: QrTransportMode = QrTransportMode.WIFI): ControlPacket.QrPairingPayload = qrAndDiscoveryHelper.buildLocalQrPairingPayload(mode)
    fun startCameraQrScanner(previewTextureView: TextureView? = null, onScanned: (ControlPacket.QrPairingPayload) -> Unit = { connectFromQrPayload(it) }) =
        qrAndDiscoveryHelper.startCameraQrScanner(previewTextureView, onScanned)
    fun stopCameraQrScanner() = qrAndDiscoveryHelper.stopCameraQrScanner()
    fun rotateQrCameraPreview() = qrAndDiscoveryHelper.rotateQrCameraPreview()
    fun connectFromQrPayload(payload: ControlPacket.QrPairingPayload) = qrAndDiscoveryHelper.connectFromQrPayload(payload)

    // Settings, Radios & Permissions
    fun setTopologyMode(mode: TopologyMode) = settingsAndAudioFacade.setTopologyMode(mode)
    fun setShowAllDiscoveryRoles(enabled: Boolean) = settingsAndAudioFacade.setShowAllDiscoveryRoles(enabled)
    fun setDefaultAccessPermissions(permissions: PeerAccessPermissions) = settingsAndAudioFacade.setDefaultAccessPermissions(permissions)
    fun setPeerAccessPermissions(deviceId: String, permissions: PeerAccessPermissions) = settingsAndAudioFacade.setPeerAccessPermissions(deviceId, permissions)
    fun setConnectionPriority(p: ConnectionPriority) = settingsAndAudioFacade.setConnectionPriority(p)
    fun setHotspotBand(b: HotspotBand) { _uiState.update { it.copy(selectedHotspotBand = b) } }
    fun setHotspotAutoWakeEnabled(e: Boolean) { settingsStore.setHotspotAutoWakeEnabled(e); _uiState.update { it.copy(hotspotAutoWakeEnabled = e) } }
    fun setAllowHotspotPasswordSharing(e: Boolean) { settingsStore.setAllowHotspotPasswordSharing(e); _uiState.update { it.copy(allowHotspotPasswordSharing = e) } }
    fun setLanHttpPortalEnabled(enabled: Boolean) = settingsAndAudioFacade.setLanHttpPortalEnabled(enabled)
    fun setBackgroundAutoReconnectDefault(enabled: Boolean) { settingsStore.setBackgroundAutoReconnectDefault(enabled); _uiState.update { it.copy(backgroundAutoReconnectDefault = enabled) } }
    fun setAutoSwitchSameWifiEnabled(enabled: Boolean) { settingsStore.setAutoSwitchSameWifiEnabled(enabled); _uiState.update { it.copy(autoSwitchSameWifiEnabled = enabled) } }
    fun setChatAutoSwitchWifiForFiles(enabled: Boolean) { settingsStore.setChatAutoSwitchWifiForFiles(enabled); _uiState.update { it.copy(chatAutoSwitchWifiForFiles = enabled) } }
    fun setChatAutoDownloadIncomingFiles(enabled: Boolean) { settingsStore.setChatAutoDownloadIncomingFiles(enabled); _uiState.update { it.copy(chatAutoDownloadIncomingFiles = enabled) } }
    fun setWakeOnDemandCommandsEnabled(enabled: Boolean) { settingsStore.setWakeOnDemandCommandsEnabled(enabled); _uiState.update { it.copy(wakeOnDemandCommandsEnabled = enabled) } }
    fun setAnnounceCallerIdOnReceiver(enabled: Boolean) = settingsAndAudioFacade.setAnnounceCallerIdOnReceiver(enabled)
    fun setAnnounceCallerIdOnHostAccessories(enabled: Boolean) = settingsAndAudioFacade.setAnnounceCallerIdOnHostAccessories(enabled)
    fun setAutoReadIncomingSmsAloud(enabled: Boolean) = settingsAndAudioFacade.setAutoReadIncomingSmsAloud(enabled)
    fun toggleSpeakSmsMessage(messageId: Long, senderDisplayName: String, body: String) = settingsAndAudioFacade.toggleSpeakSmsMessage(messageId, senderDisplayName, body)
    fun stopVoiceAnnouncement() = settingsAndAudioFacade.stopVoiceAnnouncement()
    fun wakeDefaultPeerNow(preferredPeerId: String? = null): Boolean = registry.activeRouter()?.wakeAndReconnectDefaultPeer(preferredPeerId) ?: false
    fun setAllowReceiverStudioBroadcast(allowed: Boolean) { settingsStore.setAllowReceiverStudioBroadcast(allowed); _uiState.update { it.copy(allowReceiverStudioBroadcast = allowed) } }
    fun setRequireFileAcceptConfirmation(required: Boolean) = settingsAndAudioFacade.setRequireFileAcceptConfirmation(required)
    fun setAutoCopyIncomingOtp(enabled: Boolean) { settingsStore.setAutoCopyIncomingOtp(enabled); _uiState.update { it.copy(autoCopyIncomingOtp = enabled) } }
    fun setTwoWayNotificationDismissSync(enabled: Boolean) = settingsAndAudioFacade.setTwoWayNotificationDismissSync(enabled)
    fun setPreferredOutgoingSimSlot(slotIndex: Int) = settingsAndAudioFacade.setPreferredOutgoingSimSlot(slotIndex)
    fun setAutoPlayOpenGroupAudio(enabled: Boolean) { settingsStore.setAutoPlayOpenGroupAudio(enabled); _uiState.update { it.copy(autoPlayOpenGroupAudio = enabled) } }
    fun setThemeMode(m: AppThemeMode) = settingsAndAudioFacade.setThemeMode(m)
    fun setFontPreset(p: AppFontPreset) = settingsAndAudioFacade.setFontPreset(p)
    fun setDynamicColor(e: Boolean) = settingsAndAudioFacade.setDynamicColor(e)
    fun setMaterialPalette(palette: MaterialThemePalette) = settingsAndAudioFacade.setMaterialPalette(palette)
    fun setNotificationFilterMode(m: NotificationFilterMode) = settingsAndAudioFacade.setNotificationFilterMode(m)
    fun setAppNotificationAllowed(pkg: String, allowed: Boolean) = settingsAndAudioFacade.setAppNotificationAllowed(pkg, allowed)
    fun setAppNotificationExcluded(pkg: String, excluded: Boolean) = settingsAndAudioFacade.setAppNotificationExcluded(pkg, excluded)
    fun loadInstalledAppsForNotifications(forceRefresh: Boolean = false) = settingsAndAudioFacade.loadInstalledAppsForNotifications(forceRefresh)
    fun setBackpackSpeakerFirewallEnabled(e: Boolean) { settingsStore.setBackpackSpeakerFirewallEnabled(e); _uiState.update { it.copy(backpackSpeakerFirewallEnabled = e) } }
    fun setBackpackScopeMode(m: BackpackScopeMode) = settingsAndAudioFacade.setBackpackScopeMode(m)
    fun toggleRemoteBackpackMode(enable: Boolean) = settingsAndAudioFacade.toggleRemoteBackpackMode(enable)
    fun toggleRemoteBackpackMode(peerId: String, enable: Boolean) = settingsAndAudioFacade.toggleRemoteBackpackMode(peerId, enable)
    fun setPauseForBankingAppsEnabled(e: Boolean) = settingsAndAudioFacade.setPauseForBankingAppsEnabled(e)
    fun setDeveloperDiagnosticsEnabled(e: Boolean) { settingsStore.setDeveloperDiagnosticsEnabled(e); _uiState.update { it.copy(developerDiagnosticsEnabled = e) } }
    fun setShowDeviceLatencyTelemetry(enabled: Boolean) { settingsStore.setShowDeviceLatencyTelemetry(enabled); _uiState.update { it.copy(showDeviceLatencyTelemetry = enabled) } }
    fun setDismissedPreFlightBanner(d: Boolean) { settingsStore.setDismissedPreFlightBanner(d); _uiState.update { it.copy(dismissedPreFlightBanner = d) } }
    fun togglePowerModule(moduleKey: String, enabled: Boolean) = settingsAndAudioFacade.togglePowerModule(moduleKey, enabled)
    fun switchPeerToWifi(peerId: String? = null, preferWifiDirect: Boolean = false) { registry.activeRouter()?.switchPeerToWifi(peerId, preferWifiDirect, "manual_ui") }
    fun switchPeerToBluetooth(peerId: String? = null) { registry.activeRouter()?.switchPeerToBluetooth(peerId, "manual_ui") }
    fun escalateToWifiDirect(peerId: String? = null) = settingsAndAudioFacade.escalateToWifiDirect(peerId)
    fun escalateToSystemHotspot(band: HotspotBand = HotspotBand.BAND_5GHZ, targetPeerKey: String? = null) = settingsAndAudioFacade.escalateToSystemHotspot(band, targetPeerKey)
    fun controlRemoteHotspotViaBluetooth(enable: Boolean, band: HotspotBand = HotspotBand.BAND_5GHZ): Boolean = settingsAndAudioFacade.controlRemoteHotspotViaBluetooth(enable, band)
    fun wakeRemoteHotspotViaBluetooth(targetPeerKey: String? = null): Boolean = settingsAndAudioFacade.wakeRemoteHotspotViaBluetooth(targetPeerKey)
    fun hotspotWarningText(): String =
        "Android automatically turns off Wi-Fi Hotspot after ~10 minutes if no client stays connected. Bridge Bluetooth Auto-Wake restores it on demand."
    fun setBluetoothEnabledWhileOnHotspot(enabled: Boolean, peerId: String? = null) { registry.activeRouter()?.setBluetoothEnabledWhileOnHotspot(enabled, peerId) }
    fun requestHotspotPasswordFromHost(peerId: String? = null) { registry.activeRouter()?.requestHotspotPasswordFromHost(peerId) }
    fun setHeadphoneRoutingMode(mode: HeadphoneRoutingMode) = settingsAndAudioFacade.setHeadphoneRoutingMode(mode)
    fun selectTargetHeadphone(mac: String, name: String? = null) = settingsAndAudioFacade.selectTargetHeadphone(mac, name)
    fun refreshPairedHeadphones() { registry.activeHeadphoneController().refreshBondedDevices() }
    fun refreshBondedHeadphones() = refreshPairedHeadphones()
    fun selectPacketSampleKind(kind: PacketSampleKind) { _uiState.update { it.copy(selectedPacketKind = kind) } }
    fun inspectPacket(kind: PacketSampleKind) = selectPacketSampleKind(kind)
    fun completePermissionOnboarding() {
        settingsStore.setHasCompletedPermissionOnboarding(true)
        _uiState.update { it.copy(hasCompletedPermissionOnboarding = true) }
        refreshSystemStatus()
        HybridTransportService.start(getApplication(), hubMode = settingsStore.resolveIsHubRole())
    }
    fun checkPermissionsOrRun(scope: PreConnectScope, action: () -> Unit) = filesAndPeerFacade.checkPermissionsOrRun(scope, action)
    fun recheckPreConnectRequirements() = filesAndPeerFacade.recheckPreConnectRequirements()
    fun dismissPreConnectSheet(proceedAnyway: Boolean) = filesAndPeerFacade.dismissPreConnectSheet(proceedAnyway)
    fun dismissPreConnectSheet() = filesAndPeerFacade.dismissPreConnectSheet()
    fun proceedAfterPreConnectGrant() = filesAndPeerFacade.proceedAfterPreConnectGrant()
    fun buildBatteryOptimizationIntent(): Intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${getApplication<Application>().packageName}"))
    fun buildHotspotSettingsIntent(): Intent = Intent(Settings.ACTION_WIRELESS_SETTINGS)
    fun buildDndPolicyIntent(): Intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
    fun getMissingPermissionsList(): List<String> = PermissionRequirementChecker.getAllMissingRuntimePermissions(getApplication())
    fun runtimePermissionsToRequest(): Array<String> = getMissingPermissionsList().toTypedArray()
    fun permissionsForCapability(capId: String): Array<String> = PermissionRequirementChecker.getMissingRuntimePermissionsForCapability(getApplication(), capId).toTypedArray()

    // Remote Actions & Temp Nearby / Studio Scanner
    fun setAppForegroundState(inForeground: Boolean) { registry.activeRouter()?.remoteActionCoordinator?.isAppInForeground = inForeground }
    fun respondToRemoteAction(requestId: String, granted: Boolean) { registry.activeRouter()?.remoteActionCoordinator?.respondToRequest(requestId, granted) }
    fun requestRemoteAccessibilityPermission(peerId: String) {
        registry.activeRouter()?.remoteActionCoordinator?.sendSilentActionRequest(peerId, RemoteActionType.ACCESSIBILITY_SERVICE, "Requested Touchpad & Cursor control on this device")
    }
    fun setAudioShareMode(mode: AudioShareMode) { registry.activeAudioEngine().setAudioShareMode(mode) }
    fun startBluetoothSpeakerMode(mediaTitle: String? = null) { registry.activeAudioEngine().startBluetoothSpeakerMode(mediaTitle) }
    fun stopBluetoothSpeakerMode() { registry.activeAudioEngine().stopBluetoothSpeakerMode() }
    fun startTempNearbyBroadcast(kind: TempBroadcastKind, title: String = "", passcode: String = "") = studioAndScannerHelper.startTempNearbyBroadcast(kind, title, passcode)
    fun stopTempNearbyBroadcast() { registry.activeTempNearbyEngine().stopBroadcast() }
    fun setTempNearbyReceiving(enabled: Boolean) { registry.activeTempNearbyEngine().setReceivingEnabled(enabled) }
    fun joinTempNearbyBroadcast(broadcast: DiscoveredTempBroadcast, enteredPasscode: String = ""): String? = studioAndScannerHelper.joinTempNearbyBroadcast(broadcast, enteredPasscode)
    fun leaveTempGuestSession() = studioAndScannerHelper.leaveTempGuestSession()
    fun setStudioScannerActive(enabled: Boolean) { studioBroadcastDiscoveryCoordinator.setScanning(enabled) }
    fun refreshStudioBroadcastScan() { studioBroadcastDiscoveryCoordinator.refreshScan() }
    fun selectStudioBroadcastCategory(category: StudioBroadcastCategory) { studioBroadcastDiscoveryCoordinator.selectCategory(category) }
    fun toggleCastCameraFacing(): Boolean = registry.activeUniversalCastEngine().toggleCameraFacing()
    fun connectUnifiedBroadcastSource(source: UnifiedBroadcastSource, passcode: String = ""): String? = studioAndScannerHelper.connectUnifiedBroadcastSource(source, passcode)
    fun disconnectUnifiedBroadcastSource(source: UnifiedBroadcastSource) = studioAndScannerHelper.disconnectUnifiedBroadcastSource(source)
}
