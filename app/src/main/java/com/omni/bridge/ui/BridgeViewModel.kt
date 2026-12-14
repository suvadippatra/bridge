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
import android.view.TextureView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.*
import com.omni.bridge.data.*
import com.omni.bridge.security.BankingAppPauseGuard
import com.omni.bridge.transport.TransportRouter
import com.omni.bridge.ui.onboarding.MissingRequirementItem
import com.omni.bridge.ui.onboarding.PermissionRequirementChecker
import com.omni.bridge.ui.onboarding.PreConnectScope
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.MaterialThemePalette
import com.omni.bridge.ui.viewmodel.CommsSourceTarget
import com.omni.bridge.ui.viewmodel.ConnectionController
import com.omni.bridge.ui.viewmodel.DualPersonaDialerController
import com.omni.bridge.ui.viewmodel.PeerWorkspaceUiState
import com.omni.bridge.ui.viewmodel.PerPeerWorkspaceController
import com.omni.bridge.ui.viewmodel.StudioController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class PacketSampleKind(val label: String) {
    CLOCK_PING_PONG("NTP Clock Ping"), HEARTBEAT_BURST("Heartbeat Burst"),
    DIAL_COMMAND("Dial Command"), CALL_EVENT("Call Event"), SMS_SEND_REQUEST("SMS Send"),
    AUDIO_BROADCAST_METADATA("Audio Metadata"), HOTSPOT_WAKE_COMMAND("Hotspot Wake"),
    POWER_SAVER_COMMAND("Power Saver Command")
}

data class CapabilityStatus(
    val id: String = "",
    val title: String,
    val detail: String,
    val isAvailable: Boolean = true,
    val isGranted: Boolean = isAvailable,
    val isSystemSetting: Boolean = false
)
enum class BackpackScopeMode(val label: String) { LOCAL("This Device"), REMOTE("Remote Peer"), OFF("Off") }
data class PacketTrafficEntry(val timestampMs: Long, val direction: String, val packetType: String, val transport: String, val summary: String, val json: String = "")

data class BridgeUiState(
    val localNode: PeerDeviceState, val isBridgeServiceActive: Boolean = false,
    val isHubRole: Boolean = true, val topologyMode: TopologyMode = TopologyMode.SIMULTANEOUS,
    val deviceFormFactor: DeviceFormFactor = DeviceFormFactor.PHONE,
    val connectionPriority: ConnectionPriority = ConnectionPriority.WIFI_HOTSPOT_FIRST,
    val selectedHotspotBand: HotspotBand = HotspotBand.BAND_5GHZ,
    val hotspotAutoWakeEnabled: Boolean = true, val allowHotspotPasswordSharing: Boolean = true,
    val lanHttpPortalEnabled: Boolean = false,
    val autoSwitchSameWifiEnabled: Boolean = true,
    val chatAutoSwitchWifiForFiles: Boolean = true,
    val chatAutoDownloadIncomingFiles: Boolean = true,
    val savedPeers: List<SavedPeerRecord> = emptyList(),
    val mirrorAllNotifications: Boolean = false, val notificationFilterMode: NotificationFilterMode = NotificationFilterMode.EXCLUDE_FROM_CHOSEN,
    val installedApps: List<InstalledAppEntry> = emptyList(), val isLoadingInstalledApps: Boolean = false,
    val allowedNotificationPackages: Set<String> = emptySet(), val hiddenNotificationPackages: Set<String> = emptySet(),
    val mirroredNotifications: List<ControlPacket.MirroredNotificationPacket> = emptyList(),
    val isNotificationListenerConnected: Boolean = false, val backpackSpeakerFirewallEnabled: Boolean = true,
    val dismissedPreFlightBanner: Boolean = false, val dismissedCommsCapabilityNotice: Boolean = false,
    val dismissedFilesStorageNotice: Boolean = false,
    val dismissedDialerInfoNotice: Boolean = false,
    val dismissedNotificationsInfoNotice: Boolean = false,
    val dismissedAudioInfoNotice: Boolean = false,
    val developerDiagnosticsEnabled: Boolean = false, val selectedWorkspacePeerId: String? = null,
    val backpackScopeMode: BackpackScopeMode = BackpackScopeMode.OFF, val themeMode: AppThemeMode = AppThemeMode.NIGHT,
    val fontPreset: AppFontPreset = AppFontPreset.PREMIUM, val dynamicColor: Boolean = true,
    val materialPalette: MaterialThemePalette = MaterialThemePalette.COBALT_BRIDGE,
    val isCallOverlayDismissed: Boolean = false, val isQrCameraScanning: Boolean = false,
    val isQrGroupPreparing: Boolean = false,
    val qrScanStatus: String = "Ready to scan Bridge QR code",
    val qrPreviewFrameBitmap: android.graphics.Bitmap? = null,
    val transportHealth: TransportHealthState = TransportHealthState(),
    val backpackFirewall: BackpackFirewallState = BackpackFirewallState(),
    val audioEngine: AudioEngineState = AudioEngineState(), val callBridge: CallBridgeState = CallBridgeState(),
    val headphoneHandoff: HeadphoneHandoffState = HeadphoneHandoffState(),
    val personalData: PersonalDataUiState = PersonalDataUiState(),
    val localPersonalData: PersonalDataUiState = PersonalDataUiState(),
    val fileExplorer: FileExplorerUiState = FileExplorerUiState(),
    val discoveredBtDevices: List<DiscoveredBtDevice> = emptyList(),
    val discoveredLanPeers: List<DiscoveredLanPeer> = emptyList(),
    val discoveredWifiDirectPeers: List<com.omni.bridge.WifiDirectPeerInfo> = emptyList(),
    val selectedPacketKind: PacketSampleKind = PacketSampleKind.CLOCK_PING_PONG,
    val serializedPacketJson: String = "", val roundTripVerified: Boolean = true,
    val recentTraffic: List<PacketTrafficEntry> = emptyList(), val capabilities: List<CapabilityStatus> = emptyList(),
    val hasCompletedPermissionOnboarding: Boolean = false, val pauseForBankingAppsEnabled: Boolean = true,
    val isBankingCapturePaused: Boolean = false, val activeBankingAppLabel: String? = null,
    val allowReceiverStudioBroadcast: Boolean = false,
    val requireFileAcceptConfirmation: Boolean = false,
    val autoCopyIncomingOtp: Boolean = true,
    val twoWayNotificationDismissSync: Boolean = true,
    val preferredOutgoingSimSlot: Int = -1,
    val autoPlayOpenGroupAudio: Boolean = true,
    val localSpeakerMonitorEnabled: Boolean = true,
    val localQrPairingPayload: ControlPacket.QrPairingPayload? = null,
    val missingPreConnectItems: List<MissingRequirementItem> = emptyList(),
    val preConnectScope: PreConnectScope? = null,
    val powerTaskGate: com.omni.bridge.power.PowerTaskGateState = com.omni.bridge.power.PowerTaskGateState(),
    val osCapabilities: com.omni.bridge.power.AndroidOsCapabilityReport = com.omni.bridge.power.AndroidVersionCapabilityGate.evaluateCurrentDevice(),
    val clipboardQuickShare: com.omni.bridge.clipboard.ClipboardAndQuickShareUiState = com.omni.bridge.clipboard.ClipboardAndQuickShareUiState(),
    val universalCast: com.omni.bridge.cast.UniversalCastUiState = com.omni.bridge.cast.UniversalCastUiState(),
    val showQuickShareSheet: Boolean = false,
    val pendingOpenStudioTab: Boolean = false,
    val backgroundAutoReconnectDefault: Boolean = true,
    val wakeOnDemandCommandsEnabled: Boolean = true,
    val activityLogEntries: List<ActivityLogEntry> = emptyList(),
    val walkieTalkie: com.omni.bridge.audio.WalkieTalkieUiState = com.omni.bridge.audio.WalkieTalkieUiState(),
    val tempNearby: com.omni.bridge.transport.TempNearbyUiState = com.omni.bridge.transport.TempNearbyUiState(),
    val hasConnectedInSession: Boolean = false,
    val isCastReceiverFullScreenOpen: Boolean = false,
    val isConnectingPeerId: String? = null,
    val audioAccessoryHub: com.omni.bridge.audioaccessory.AudioAccessoryHubUiState =
        com.omni.bridge.audioaccessory.AudioAccessoryHubUiState(),
    val remoteScreenHost: com.omni.bridge.cast.RemoteScreenHostUiState =
        com.omni.bridge.cast.RemoteScreenHostUiState(),
    val remoteScreenViewer: com.omni.bridge.cast.RemoteScreenViewerUiState =
        com.omni.bridge.cast.RemoteScreenViewerUiState(),
    val desktopPresentation: com.omni.bridge.desktop.DesktopPresentationUiState =
        com.omni.bridge.desktop.DesktopPresentationUiState(),
    val desktopWorkspace: com.omni.bridge.desktop.DesktopWorkspaceState =
        com.omni.bridge.desktop.DesktopWorkspaceState(),
    val showRemoteHostDialog: Boolean = false,
    val securityTrust: com.omni.bridge.security.SecurityTrustUiState =
        com.omni.bridge.security.SecurityTrustUiState(),
    val offlineMesh: com.omni.bridge.mesh.OfflineMeshUiState =
        com.omni.bridge.mesh.OfflineMeshUiState(),
    val securityDialogPeerId: String? = null,
    val showDeviceLatencyTelemetry: Boolean = false,
    val networkTelemetry: com.omni.bridge.transport.NetworkTelemetryDashboardState =
        com.omni.bridge.transport.NetworkTelemetryDashboardState(),
    val remoteAppCatalog: List<RemoteAppEntry> = emptyList(),
    val announceCallerIdOnReceiver: Boolean = true,
    val announceCallerIdOnHostAccessories: Boolean = true,
    val autoReadIncomingSmsAloud: Boolean = false,
    val isSpeakingVoiceAnnouncement: Boolean = false,
    val activeSpeakingSmsMessageId: Long? = null,
    val deviceChatHub: DeviceChatHubUiState = DeviceChatHubUiState(),
    val pendingRemoteActionRequest: com.omni.bridge.transport.IncomingRemoteActionRequest? = null,
    val studioScannerState: com.omni.bridge.transport.UnifiedStudioScannerState =
        com.omni.bridge.transport.UnifiedStudioScannerState()
)

/**
 * Slim Facade ViewModel delegating to domain controllers:
 * [PerPeerWorkspaceController], [DualPersonaDialerController], [StudioGroupCoordinator].
 */
class BridgeViewModel(application: Application) : AndroidViewModel(application) {
    val settingsStore = BridgeSettingsStore(application)
    private val hardwareTelemetryProvider = com.omni.bridge.transport.RealHardwareTelemetryProvider(application.applicationContext)
    private var boundRouter: TransportRouter? = null
    private var serviceBound = false
    private var routerJob: Job? = null
    private var fallbackCollectorJob: Job? = null
    private var pendingPreConnectAction: (() -> Unit)? = null
    private val localContactsCallsEngine by lazy {
        com.omni.bridge.telephony.OmniContactsAndCallsEngine(application)
    }
    private val localSmsMmsEngine by lazy {
        com.omni.bridge.telephony.OmniSmsMmsEngine(application)
    }

    private val fallbackPowerManager by lazy {
        BackpackAndPowerManager(application, "node-local", onSendPacket = { (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(it, preferLowPowerBt = true) })
    }
    private val fallbackPowerGateMonitor by lazy {
        com.omni.bridge.power.PowerTaskGateMonitor(application)
    }
    private val fallbackClipboardQuickShareManager by lazy {
        com.omni.bridge.clipboard.InstantDropManager(
            context = application,
            scope = viewModelScope,
            localDeviceIdProvider = { _uiState.value.localNode.deviceId },
            localDeviceNameProvider = { _uiState.value.localNode.deviceName },
            localIpv4Provider = { _uiState.value.transportHealth.localIpv4 },
            httpPortProvider = { activeFileServer().getListeningPort() },
            isHttpsActiveProvider = { activeFileServer().isTlsActive() },
            lanHttpPortalEnabledProvider = { settingsStore.lanHttpPortalEnabled.value },
            httpCompatPortProvider = { activeFileServer().getHttpCompatibilityPort() },
            isLowBatteryGatedProvider = { activePowerTaskGateMonitor().shouldPauseNonCriticalSync() },
            onSendPacket = { (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(it) == true },
            onEnsureHttpServerStarted = { (boundRouter ?: HybridTransportService.activeRouter)?.ensureFileServerStarted() }
        )
    }
    private val fallbackUniversalCastEngine by lazy {
        com.omni.bridge.cast.UniversalCastEngine(
            context = application,
            scope = viewModelScope,
            isLowBatteryGatedProvider = { activePowerTaskGateMonitor().shouldPauseNonCriticalSync() },
            tlsContextProvider = { activeDeviceTlsKeystore().buildMutualTlsContext() }
        )
    }
    private val fallbackFileServer by lazy {
        RemoteFileAndStreamServer(
            application,
            RemoteFileAndStreamServer.HTTP_PORT,
            onRequestHighBandwidthElevation = { (boundRouter ?: HybridTransportService.activeRouter)?.requestHighBandwidthLink() },
            requireUserApprovalProvider = { settingsStore.requireFileAcceptConfirmation.value },
            tlsContextProvider = { activeDeviceTlsKeystore().buildMutualTlsContext() },
            tlsSocketFactoryProvider = { activeDeviceTlsKeystore().buildMutualTlsContext()?.socketFactory }
        ).apply {
            setLanHttpPortalEnabled(settingsStore.lanHttpPortalEnabled.value)
        }
    }
    private val fallbackAudioEngine by lazy { MultiSpeakerAudioEngine(application, "node-local", { boundRouter ?: HybridTransportService.activeRouter }, { activeFileServer() }) }
    private val fallbackTempNearbyEngine by lazy {
        com.omni.bridge.transport.TempNearbyBroadcastEngine(
            context = application,
            scope = viewModelScope,
            localDeviceId = _uiState.value.localNode.deviceId,
            localDeviceNameProvider = { _uiState.value.localNode.deviceName },
            localIpv4Provider = { _uiState.value.transportHealth.localIpv4.orEmpty() },
            quickShareUrlProvider = {
                _uiState.value.clipboardQuickShare.activeShareUrl
                    .ifBlank { _uiState.value.clipboardQuickShare.authenticatedWebDropUrl }
            },
            activeMemberCountProvider = {
                (_uiState.value.audioEngine.joinedGroupMemberIds.size + 1).coerceAtLeast(1)
            },
            isLowBatteryGatedProvider = { activePowerTaskGateMonitor().shouldPauseNonCriticalSync() }
        )
    }
    private val fallbackHeadphoneController by lazy { HeadphoneMultipointController(application) { (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(it) == true } }
    private val fallbackPersonalDataManager by lazy {
        PersonalDataSyncManager(
            application,
            localDeviceIdProvider = { _uiState.value.localNode.deviceId },
            autoCopyOtpProvider = { settingsStore.autoCopyIncomingOtp.value },
            onSendPacket = { (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(it) == true }
        )
    }
    private val fallbackTelecomBridge by lazy { CallerIdAndTelecomBridge(application, fallbackHeadphoneController, { (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(it) == true }, { fallbackPersonalDataManager.onCallEnded() }) }
    private val fallbackQrPairingManager by lazy { QrPairingManager(application) }
    private val fallbackNotificationFilterManager by lazy { AppNotificationFilterManager(application, settingsStore) }
    private val fallbackActivityLogStore by lazy { ActivityLogStore(application) }
    private val fallbackWalkieTalkieController by lazy {
        com.omni.bridge.audio.WalkieTalkieController(
            scope = viewModelScope,
            localDeviceIdProvider = { _uiState.value.localNode.deviceId },
            onSendPacket = { pkt, targetId, preferBt ->
                (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(pkt, targetDeviceId = targetId, preferLowPowerBt = preferBt) ?: false
            }
        )
    }
    private val fallbackVoiceAnnouncementEngine by lazy {
        com.omni.bridge.audio.VoiceAnnouncementEngine(application)
    }
    private val fallbackAudioAccessoryCoordinator by lazy {
        com.omni.bridge.audioaccessory.AudioAccessoryCoordinator(
            context = application,
            scope = viewModelScope,
            settingsStore = settingsStore,
            headphoneControllerProvider = { activeHeadphoneController() }
        )
    }
    private val fallbackRemoteScreenHost by lazy {
        com.omni.bridge.remote.RemoteScreenWebSocketServer(
            context = application,
            localIpProvider = { _uiState.value.transportHealth.localIpv4 },
            clipboardManager = activeClipboardQuickShareManager(),
            tlsContextProvider = { activeDeviceTlsKeystore().buildMutualTlsContext() },
            localCertFingerprintProvider = { activeDeviceTlsKeystore().getLocalCertFingerprintHex() }
        )
    }
    private val fallbackNativeRemoteViewer by lazy {
        com.omni.bridge.remote.NativeRemoteViewerClient(
            tlsContextProvider = { activeDeviceTlsKeystore().buildMutualTlsContext() },
            localCertFingerprintProvider = { activeDeviceTlsKeystore().getLocalCertFingerprintHex() },
            onRemoteClipboardReceived = { clip ->
                activeClipboardQuickShareManager().onExternalTextClipboardReceived(clip, "Remote Host")
            }
        )
    }
    private val fallbackDesktopPresentation by lazy {
        com.omni.bridge.desktop.DesktopPresentationManager(application)
    }
    private val fallbackDeviceTlsKeystore by lazy {
        com.omni.bridge.security.DeviceTlsKeystore(
            context = application,
            localDeviceIdProvider = { _uiState.value.localNode.deviceId }
        )
    }
    private val fallbackOfflineMeshCoordinator by lazy {
        com.omni.bridge.mesh.OfflineMeshCoordinator(
            context = application,
            scope = viewModelScope,
            localDeviceIdProvider = { _uiState.value.localNode.deviceId },
            localDeviceNameProvider = { _uiState.value.localNode.deviceName },
            sharedMeshSecretProvider = {
                fallbackQrPairingManager.getOrCreateSessionAuthToken().toByteArray(Charsets.UTF_8)
            },
            onSendViaBridgeTransports = { pkt ->
                (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(pkt) == true
            },
            onIncomingVoiceClipReady = { adpcm ->
                activeWalkieTalkieController().playOfflineMeshVoiceClip(adpcm)
            }
        )
    }
    private val fallbackNetworkTelemetrySampler by lazy {
        com.omni.bridge.transport.NetworkTelemetrySampler(scope = viewModelScope)
    }

    private val fallbackDeviceChatHubStore by lazy {
        DeviceChatAndMediaHubStore(
            context = application,
            scope = viewModelScope,
            localDeviceIdProvider = { _uiState.value.localNode.deviceId },
            localDeviceNameProvider = { _uiState.value.localNode.deviceName },
            connectedPeerResolver = { peerId -> _connectedPeers.value.firstOrNull { it.deviceId == peerId } },
            fileServerProvider = { activeFileServer() },
            onSendPacket = { pkt, targetId ->
                (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(pkt, targetDeviceId = targetId, preferLowPowerBt = true) ?: false
            },
            onTriggerContinuousDiscoveryForOfflineTarget = { targetPeerId ->
                triggerContinuousBackgroundDiscoveryAndReconnect(targetPeerId)
            }
        )
    }

    val deviceChatHubStore: DeviceChatAndMediaHubStore
        get() = (boundRouter ?: HybridTransportService.activeRouter)?.deviceChatHubStore ?: fallbackDeviceChatHubStore

    val workspaceController = PerPeerWorkspaceController(viewModelScope, { boundRouter ?: HybridTransportService.activeRouter }, { activePersonalDataManager() }, { activeFileServer() })
    val dualPersonaController = DualPersonaDialerController(application, viewModelScope)
    val connectionController = ConnectionController(viewModelScope, { boundRouter ?: HybridTransportService.activeRouter }, settingsStore)
    val studioController = StudioController(viewModelScope) { activeAudioEngine() }
    val studioBroadcastDiscoveryCoordinator = com.omni.bridge.transport.StudioBroadcastDiscoveryCoordinator(
        scope = viewModelScope,
        radioLeaseManagerProvider = { (boundRouter ?: HybridTransportService.activeRouter)?.radioLeaseManager },
        onStartTempScan = { setTempNearbyReceiving(true) },
        onStopTempScan = { setTempNearbyReceiving(false) },
        onStartCastDiscovery = { startCastDiscovery() }
    )

    val workspacesByPeerId: StateFlow<Map<String, PeerWorkspaceUiState>> = workspaceController.workspacesByPeerId
    val activeWorkspace: StateFlow<PeerWorkspaceUiState?> = workspaceController.activeWorkspace
    val isLocalDefaultDialerOrSms: StateFlow<Boolean> = dualPersonaController.isLocalDefaultDialerOrSms
    val activeCommsSource: StateFlow<CommsSourceTarget> = dualPersonaController.activeCommsSource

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
            themeMode = settingsStore.themeMode.value, fontPreset = settingsStore.fontPreset.value,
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

    private var pendingQrConnectPayload: ControlPacket.QrPairingPayload? = null
    @Volatile
    private var lastProcessedDownloadedFilePath: String? = null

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

    val activeErrorBanner: StateFlow<AppErrorEvent?> = AppErrorReporter.activeBanner

    fun dismissErrorBanner() {
        AppErrorReporter.dismissActiveBanner()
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
                kotlinx.coroutines.delay(150L)
                val activeNow = HybridTransportService.activeRouter
                if (activeNow != null) {
                    attachRouter(activeNow)
                }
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
                        kotlinx.coroutines.delay(140L)
                        if (boundRouter == null) {
                            val active = HybridTransportService.activeRouter
                            if (active != null) attachRouter(active) else startFallbackCollectorsIfUnbound()
                        }
                    }
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val localSnap = readLocalDeviceState(false)
            val capsList = PermissionRequirementChecker.buildCapabilityStatusList(application)
            _uiState.update { it.copy(localNode = localSnap, capabilities = capsList) }
            refreshSystemStatus()
            refreshLocalSimPersonalData()
        }
        viewModelScope.launch {
            combine(
                BankingAppPauseGuard.isPaused,
                BankingAppPauseGuard.activeBankingAppLabel
            ) { paused, bankLabel ->
                _uiState.update {
                    it.copy(
                        isBankingCapturePaused = paused,
                        activeBankingAppLabel = bankLabel
                    )
                }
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
            settingsStore.savedPeers.collect { peers ->
                _uiState.update { it.copy(savedPeers = peers) }
            }
        }
    }

    /**
     * Collects core fallback subsystems ONLY when [HybridTransportService] is not bound (e.g., in unit tests).
     * Immediately cancelled as soon as [attachRouter] binds to the real [TransportRouter]!
     */
    private fun startFallbackCollectorsIfUnbound() {
        if (boundRouter != null) return
        fallbackCollectorJob?.cancel()
        fallbackCollectorJob = viewModelScope.launch {
            launch {
                combine(
                    fallbackPersonalDataManager.state,
                    fallbackFileServer.state,
                    fallbackAudioEngine.state,
                    fallbackTelecomBridge.state
                ) { p, f, a, c ->
                    workspaceController.onFileServerStateUpdated(f)
                    _uiState.update { it.copy(personalData = p, fileExplorer = f, audioEngine = a, callBridge = c) }
                }.collect()
            }
            launch {
                combine(
                    fallbackHeadphoneController.state,
                    fallbackPowerManager.state
                ) { hp, pwr ->
                    _uiState.update { it.copy(headphoneHandoff = hp, backpackFirewall = pwr) }
                }.collect()
            }
            launch {
                fallbackPowerGateMonitor.state.collect { gate ->
                    _uiState.update { it.copy(powerTaskGate = gate) }
                }
            }
            launch {
                fallbackClipboardQuickShareManager.uiState.collect { clipState ->
                    _uiState.update { it.copy(clipboardQuickShare = clipState) }
                }
            }
            launch {
                fallbackUniversalCastEngine.uiState.collect { castState ->
                    _uiState.update { it.copy(universalCast = castState) }
                }
            }
            launch {
                fallbackWalkieTalkieController.uiState.collect { wtState ->
                    _uiState.update { it.copy(walkieTalkie = wtState) }
                }
            }
            launch {
                fallbackActivityLogStore.entries.collect { entries ->
                    _uiState.update { it.copy(activityLogEntries = entries) }
                }
            }
            launch {
                fallbackQrPairingManager.previewFrameBitmap.collect { bmp ->
                    _uiState.update { it.copy(qrPreviewFrameBitmap = bmp) }
                }
            }
            launch {
                fallbackQrPairingManager.lastScanStatus.collect { status ->
                    _uiState.update { it.copy(qrScanStatus = status) }
                }
            }
            launch {
                fallbackQrPairingManager.isScanningCamera.collect { scanning ->
                    _uiState.update { it.copy(isQrCameraScanning = scanning) }
                }
            }
            launch {
                fallbackDeviceChatHubStore.state.collect { hubState ->
                    _uiState.update { it.copy(deviceChatHub = hubState) }
                }
            }
            launch {
                fallbackNotificationFilterManager.mirroredNotifications.collect { notifs ->
                    _uiState.update { it.copy(mirroredNotifications = notifs) }
                }
            }
            launch {
                fallbackTempNearbyEngine.state.collect { tempState ->
                    _uiState.update { it.copy(tempNearby = tempState) }
                }
            }
        }
    }

    /**
     * Fixes P0 Bug S1: Subscribes [_uiState] directly to ALL live [TransportRouter] subsystem
     * flows (`personalDataSyncManager`, `fileAndStreamServer`, `audioEngine`, `telecomBridge`,
     * `headphoneController`, `backpackManager`, `qrPairingManager`) as soon as the service connects!
     */
    fun attachRouter(router: TransportRouter) {
        boundRouter = router
        fallbackCollectorJob?.cancel()
        fallbackCollectorJob = null
        routerJob?.cancel()
        pendingQrConnectPayload?.let { queuedPayload ->
            pendingQrConnectPayload = null
            router.connectFromQrPayload(queuedPayload)
        }
        routerJob = viewModelScope.launch {
            launch {
                router.remoteActionCoordinator.pendingForegroundRequest.collect { req ->
                    _uiState.update { it.copy(pendingRemoteActionRequest = req) }
                }
            }
            launch {
                router.peers.collect { p ->
                    _connectedPeers.value = p
                    if (p.isNotEmpty()) {
                        val primaryPeer = p.firstOrNull { it.deviceId == _uiState.value.selectedWorkspacePeerId }
                            ?: p.first()
                        if (!isLocalDefaultDialerOrSms.value && activeCommsSource.value is CommsSourceTarget.ThisDeviceLocalSim) {
                            dualPersonaController.selectRemotePeer(
                                primaryPeer.deviceId,
                                primaryPeer.customAliasName ?: primaryPeer.deviceName
                            )
                        }
                        _uiState.update { state ->
                            val stillConnecting = state.isConnectingPeerId?.takeIf { target ->
                                p.none { it.deviceId == target || it.ipAddress == target }
                            }
                            state.copy(
                                hasConnectedInSession = true,
                                isConnectingPeerId = stillConnecting
                            )
                        }
                    } else if (_uiState.value.backpackScopeMode != BackpackScopeMode.OFF) {
                        setBackpackScopeMode(BackpackScopeMode.OFF)
                    }
                    val walkie = activeWalkieTalkieController()
                    val walkiePeerId = walkie.uiState.value.activePeerId
                    if (walkie.uiState.value.isActive &&
                        walkiePeerId != null &&
                        p.none { it.deviceId == walkiePeerId && it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
                    ) {
                        walkie.stopSession(notifyPeer = false)
                    }
                    val peerIpMap = p.mapNotNull { peer ->
                        val ip = peer.ipAddress
                        if (!ip.isNullOrBlank()) (peer.customAliasName ?: peer.deviceName) to ip else null
                    }.toMap()
                    router.universalCastEngine.syncKnownBridgePeers(peerIpMap)
                    p.forEach { peer ->
                        workspaceController.onPeerTelemetryUpdated(
                            peer,
                            _uiState.value.savedPeers.firstOrNull { it.deviceId == peer.deviceId }
                        )
                        deviceChatHubStore.flushQueuedItemsForPeer(peer)
                    }
                }
            }
            launch { router.connectingPeerId.collect { connectingId -> _uiState.update { it.copy(isConnectingPeerId = connectingId) } } }
            launch { router.health.collect { h -> _uiState.update { it.copy(transportHealth = h, isBridgeServiceActive = h.isStarted) } } }
            launch { router.packets.collect { pkt -> handleIncomingPacket(pkt) } }
            launch { router.personalDataSyncManager.state.collect { p -> _uiState.update { it.copy(personalData = p) } } }
            launch {
                router.fileAndStreamServer.state.collect { f ->
                    workspaceController.onFileServerStateUpdated(f)
                    val savedPath = f.lastDownloadedFilePath
                    if (!savedPath.isNullOrBlank() && savedPath != lastProcessedDownloadedFilePath) {
                        lastProcessedDownloadedFilePath = savedPath
                        launch(Dispatchers.IO) {
                            val savedFile = File(savedPath)
                            if (savedFile.exists()) {
                                deviceChatHubStore.onFileSavedLocally(savedFile.name, savedFile)
                            }
                        }
                    }
                    _uiState.update { it.copy(fileExplorer = f) }
                }
            }
            launch { router.audioEngine.state.collect { a -> _uiState.update { it.copy(audioEngine = a) } } }
            launch { router.telecomBridge.state.collect { c -> _uiState.update { it.copy(callBridge = c) } } }
            launch { router.headphoneController.state.collect { hp -> _uiState.update { it.copy(headphoneHandoff = hp) } } }
            launch { router.backpackManager.state.collect { pwr -> _uiState.update { it.copy(backpackFirewall = pwr) } } }
            launch { router.discoveredBtDevices.collect { btList -> _uiState.update { it.copy(discoveredBtDevices = btList) } } }
            launch { router.discoveredLanPeers.collect { lanList -> _uiState.update { it.copy(discoveredLanPeers = lanList) } } }
            launch { router.discoveredWifiDirectPeers.collect { p2pList -> _uiState.update { it.copy(discoveredWifiDirectPeers = p2pList) } } }
            launch {
                router.qrPairingManager.activeGroupPayload.collect { qrPayload ->
                    if (qrPayload != null) {
                        _uiState.update { it.copy(localQrPairingPayload = qrPayload) }
                    }
                }
            }
            launch {
                router.qrPairingManager.previewFrameBitmap.collect { bmp ->
                    _uiState.update { it.copy(qrPreviewFrameBitmap = bmp) }
                }
            }
            launch {
                router.qrPairingManager.lastScanStatus.collect { status ->
                    _uiState.update { it.copy(qrScanStatus = status) }
                }
            }
            launch {
                router.qrPairingManager.isScanningCamera.collect { scanning ->
                    _uiState.update { it.copy(isQrCameraScanning = scanning) }
                }
            }
            launch {
                router.qrPairingManager.isPreparingGroup.collect { preparing ->
                    _uiState.update { it.copy(isQrGroupPreparing = preparing) }
                }
            }
            launch {
                router.powerTaskGateMonitor.state.collect { gate ->
                    _uiState.update { it.copy(powerTaskGate = gate) }
                }
            }
            launch {
                router.clipboardAndQuickShareManager.uiState.collect { clipState ->
                    _uiState.update { it.copy(clipboardQuickShare = clipState) }
                }
            }
            launch {
                router.universalCastEngine.uiState.collect { castState ->
                    _uiState.update { it.copy(universalCast = castState) }
                }
            }
            launch {
                router.activityLogStore.entries.collect { entries ->
                    _uiState.update { it.copy(activityLogEntries = entries) }
                }
            }
            launch {
                router.walkieTalkieController.uiState.collect { wtState ->
                    _uiState.update { it.copy(walkieTalkie = wtState) }
                }
            }
            launch {
                router.tempNearbyEngine.state.collect { tempState ->
                    _uiState.update { it.copy(tempNearby = tempState) }
                }
            }
            launch {
                router.audioAccessoryCoordinator.uiState.collect { hub ->
                    _uiState.update { it.copy(audioAccessoryHub = hub) }
                }
            }
            launch {
                router.remoteScreenHost.state.collect { hostState ->
                    _uiState.update { it.copy(remoteScreenHost = hostState) }
                }
            }
            launch {
                router.nativeRemoteViewer.state.collect { viewerState ->
                    _uiState.update { it.copy(remoteScreenViewer = viewerState) }
                }
            }
            launch {
                router.desktopPresentationManager.state.collect { presState ->
                    _uiState.update { it.copy(desktopPresentation = presState) }
                }
            }
            launch {
                router.desktopPresentationManager.workspaceState.collect { wsState ->
                    _uiState.update { it.copy(desktopWorkspace = wsState) }
                }
            }
            launch {
                router.deviceTlsKeystore.state.collect { trustState ->
                    _uiState.update { it.copy(securityTrust = trustState) }
                }
            }
            launch {
                router.offlineMeshCoordinator.state.collect { meshState ->
                    _uiState.update { it.copy(offlineMesh = meshState) }
                }
            }
            launch {
                router.networkTelemetrySampler.state.collect { telemetry ->
                    _uiState.update { it.copy(networkTelemetry = telemetry) }
                }
            }
            launch {
                router.remoteAppCatalog.collect { apps ->
                    _uiState.update { cur ->
                        val remoteEntries = apps.map {
                            InstalledAppEntry(
                                packageName = it.packageName,
                                appName = it.label.ifBlank { it.packageName },
                                isSystemApp = false
                            )
                        }
                        val merged = (remoteEntries + cur.installedApps)
                            .distinctBy { it.packageName }
                            .sortedBy { it.appName.lowercase() }
                        cur.copy(
                            remoteAppCatalog = apps,
                            installedApps = if (remoteEntries.isNotEmpty()) merged else cur.installedApps
                        )
                    }
                }
            }
            launch {
                combine(
                    router.voiceAnnouncementEngine.isSpeaking,
                    router.voiceAnnouncementEngine.activeSpeakingMessageId
                ) { speaking, msgId ->
                    _uiState.update {
                        it.copy(
                            isSpeakingVoiceAnnouncement = speaking,
                            activeSpeakingSmsMessageId = msgId
                        )
                    }
                }.collect()
            }
            launch {
                router.deviceChatHubStore.state.collect { hubState ->
                    _uiState.update { it.copy(deviceChatHub = hubState) }
                }
            }
            launch {
                router.notificationFilterManager.mirroredNotifications.collect { notifs ->
                    _uiState.update { it.copy(mirroredNotifications = notifs) }
                    val fallbackPeer = _uiState.value.selectedWorkspacePeerId
                        ?: _connectedPeers.value.firstOrNull()?.deviceId
                        ?: _uiState.value.savedPeers.firstOrNull { it.isDefault }?.deviceId
                    workspaceController.syncMirroredNotificationsFromRouter(notifs, fallbackPeer)
                }
            }
        }
    }

    fun requestRemoteAppCatalog(targetPeerId: String? = null) {
        (boundRouter ?: HybridTransportService.activeRouter)?.requestRemoteAppCatalog(targetPeerId)
    }

    fun launchRemoteAppOnPeer(app: RemoteAppEntry, targetPeerId: String? = null) {
        (boundRouter ?: HybridTransportService.activeRouter)?.launchRemoteAppOnPeer(app, targetPeerId)
    }

    fun ensureQuickDropWebAndFtpStarted() {
        // File-first Quick Drop: HTTP server starts on demand when files are selected;
        // FTP server never starts automatically unless the user explicitly toggles FTP on.
    }

    override fun onCleared() {
        studioBroadcastDiscoveryCoordinator.stopScan()
        routerJob?.cancel()
        fallbackCollectorJob?.cancel()
        fallbackWalkieTalkieController.destroy()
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
                if (peerId.isNotBlank()) workspaceController.onPersonalDataUpdated(peerId, activePersonalDataManager().state.value)
            }
            is ControlPacket.CallHistorySyncPacket -> {
                val peerId = packet.sourceDeviceId.ifBlank { _uiState.value.selectedWorkspacePeerId.orEmpty() }
                if (peerId.isNotBlank()) workspaceController.onPersonalDataUpdated(peerId, activePersonalDataManager().state.value)
            }
            is ControlPacket.SmsSyncPacket -> {
                val peerId = packet.sourceDeviceId.ifBlank { _uiState.value.selectedWorkspacePeerId.orEmpty() }
                if (peerId.isNotBlank()) workspaceController.onPersonalDataUpdated(peerId, activePersonalDataManager().state.value)
            }
            is ControlPacket.BtFileListPacket -> {
                val listing = packet.listing
                val peerId = _uiState.value.selectedWorkspacePeerId
                    ?: _connectedPeers.value.firstOrNull()?.deviceId
                if (listing != null && !peerId.isNullOrBlank()) {
                    workspaceController.onDirectoryListingUpdated(peerId, listing)
                }
            }
            is ControlPacket.DirectChatMessagePacket -> {
                val senderPeerId = packet.senderDeviceId.ifBlank {
                    _uiState.value.selectedWorkspacePeerId
                        ?: _connectedPeers.value.firstOrNull()?.deviceId.orEmpty()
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
                    _uiState.value.selectedWorkspacePeerId
                        ?: _connectedPeers.value.firstOrNull()?.deviceId.orEmpty()
                }
                deviceChatHubStore.onIncomingDirectChatDelete(packet, senderPeerId)
            }
            else -> Unit
        }
    }

    private fun activeFileServer(): RemoteFileAndStreamServer = boundRouter?.fileAndStreamServer ?: HybridTransportService.activeRouter?.fileAndStreamServer ?: fallbackFileServer
    private fun activeAudioEngine(): MultiSpeakerAudioEngine = boundRouter?.audioEngine ?: HybridTransportService.activeRouter?.audioEngine ?: fallbackAudioEngine
    private fun activePersonalDataManager(): PersonalDataSyncManager = boundRouter?.personalDataSyncManager ?: HybridTransportService.activeRouter?.personalDataSyncManager ?: fallbackPersonalDataManager
    private fun activeTelecomBridge(): CallerIdAndTelecomBridge = boundRouter?.telecomBridge ?: HybridTransportService.activeRouter?.telecomBridge ?: fallbackTelecomBridge
    private fun activePowerManager(): BackpackAndPowerManager = boundRouter?.backpackManager ?: HybridTransportService.activeRouter?.backpackManager ?: fallbackPowerManager
    private fun activeHeadphoneController(): HeadphoneMultipointController = boundRouter?.headphoneController ?: HybridTransportService.activeRouter?.headphoneController ?: fallbackHeadphoneController
    private fun activePowerTaskGateMonitor(): com.omni.bridge.power.PowerTaskGateMonitor = boundRouter?.powerTaskGateMonitor ?: HybridTransportService.activeRouter?.powerTaskGateMonitor ?: fallbackPowerGateMonitor
    private fun activeClipboardQuickShareManager(): com.omni.bridge.clipboard.InstantDropManager = boundRouter?.clipboardAndQuickShareManager ?: HybridTransportService.activeRouter?.clipboardAndQuickShareManager ?: fallbackClipboardQuickShareManager
    private fun activeUniversalCastEngine(): com.omni.bridge.cast.UniversalCastEngine = boundRouter?.universalCastEngine ?: HybridTransportService.activeRouter?.universalCastEngine ?: fallbackUniversalCastEngine
    private fun activeWalkieTalkieController(): com.omni.bridge.audio.WalkieTalkieController = boundRouter?.walkieTalkieController ?: HybridTransportService.activeRouter?.walkieTalkieController ?: fallbackWalkieTalkieController
    private fun activeAudioAccessoryCoordinator(): com.omni.bridge.audioaccessory.AudioAccessoryCoordinator = boundRouter?.audioAccessoryCoordinator ?: HybridTransportService.activeRouter?.audioAccessoryCoordinator ?: fallbackAudioAccessoryCoordinator
    private fun activeRemoteScreenHost(): com.omni.bridge.remote.RemoteScreenWebSocketServer = boundRouter?.remoteScreenHost ?: HybridTransportService.activeRouter?.remoteScreenHost ?: fallbackRemoteScreenHost
    private fun activeNativeRemoteViewer(): com.omni.bridge.remote.NativeRemoteViewerClient = boundRouter?.nativeRemoteViewer ?: HybridTransportService.activeRouter?.nativeRemoteViewer ?: fallbackNativeRemoteViewer
    private fun activeDesktopPresentation(): com.omni.bridge.desktop.DesktopPresentationManager = boundRouter?.desktopPresentationManager ?: HybridTransportService.activeRouter?.desktopPresentationManager ?: fallbackDesktopPresentation
    private fun activeDeviceTlsKeystore(): com.omni.bridge.security.DeviceTlsKeystore = boundRouter?.deviceTlsKeystore ?: HybridTransportService.activeRouter?.deviceTlsKeystore ?: fallbackDeviceTlsKeystore
    private fun activeOfflineMeshCoordinator(): com.omni.bridge.mesh.OfflineMeshCoordinator = boundRouter?.offlineMeshCoordinator ?: HybridTransportService.activeRouter?.offlineMeshCoordinator ?: fallbackOfflineMeshCoordinator

    // Zero-Trust Security Verification & Dual-Radio Offline Mesh Chat Actions
    fun openSecurityVerificationDialog(peerId: String?) {
        _uiState.update { it.copy(securityDialogPeerId = peerId) }
    }
    fun togglePeerManuallyVerified(peerId: String, verified: Boolean) {
        activeDeviceTlsKeystore().markPeerManuallyVerified(peerId, verified)
    }
    fun acceptChangedPeerCertificate(peerId: String, peerName: String, newFingerprint: String) {
        activeDeviceTlsKeystore().acceptChangedPeerKey(peerId, peerName, newFingerprint)
    }
    fun dismissMitmSecurityAlert() {
        activeDeviceTlsKeystore().dismissMitmAlert()
        _uiState.update { it.copy(securityDialogPeerId = null) }
    }
    fun sendOfflineMeshMessage(text: String, targetDeviceId: String = "*") {
        activeOfflineMeshCoordinator().sendChatMessage(text, isVoiceNote = false, targetDeviceId = targetDeviceId)
    }
    fun sendOfflineMeshTyping(isTyping: Boolean) {
        activeOfflineMeshCoordinator().sendTypingPulse(isTyping)
    }
    fun sendOfflineMeshVoiceMarker(targetDeviceId: String = "*") {
        val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
            getApplication(),
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val mesh = activeOfflineMeshCoordinator()
        activeWalkieTalkieController().toggleOfflineMeshVoiceCapture(
            hasMicPermission = hasMic,
            onRecordingStateChanged = { recording -> mesh.setVoicePttRecordingState(recording) },
            onClipCaptured = { adpcmBytes, durationMs ->
                mesh.sendVoicePttClip(adpcmBytes, durationMs, targetDeviceId = targetDeviceId)
            }
        )
    }
    fun playOfflineMeshVoiceClip(adpcmBase64: String) {
        val raw = runCatching {
            android.util.Base64.decode(adpcmBase64, android.util.Base64.DEFAULT)
        }.getOrNull() ?: return
        if (raw.isNotEmpty()) {
            activeWalkieTalkieController().playOfflineMeshVoiceClip(raw)
        }
    }

    // Remote Screen Control (AnyScreen WebClient + Native Viewer)
    fun setRemoteHostDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(showRemoteHostDialog = visible) }
    }
    fun startRemoteScreenHost(mediaProjection: MediaProjection?) {
        activeRemoteScreenHost().startHosting(mediaProjection = mediaProjection)
    }
    fun stopRemoteScreenHost() {
        activeRemoteScreenHost().stopHosting()
        val state = _uiState.value
        val castIdle = state.universalCast.mode == com.omni.bridge.cast.CastOperatingMode.IDLE
        if (castIdle && !state.audioEngine.isCapturing && !state.audioEngine.isLiveMicCapturing && !state.walkieTalkie.isActive) {
            runCatching {
                com.omni.bridge.service.AudioCaptureForegroundService.stop(getApplication())
            }
        }
    }
    fun connectNativeRemoteViewer(hostIp: String, pairingCode: String, deviceName: String = hostIp) {
        _uiState.update { it.copy(showRemoteHostDialog = false) }
        activeNativeRemoteViewer().openAndConnect(
            hostIp = hostIp,
            pairingCode = pairingCode,
            deviceName = deviceName
        )
    }
    fun closeNativeRemoteViewer() {
        activeNativeRemoteViewer().disconnect(keepViewerOpen = false)
    }
    fun attachRemoteViewerSurface(surface: android.view.Surface?) {
        activeNativeRemoteViewer().attachSurface(surface)
    }
    fun sendRemoteViewerTap(normX: Float, normY: Float) = activeNativeRemoteViewer().sendTap(normX, normY)
    fun sendRemoteViewerTouch(action: String, normX: Float, normY: Float) = activeNativeRemoteViewer().sendTouch(action, normX, normY)
    fun sendRemoteViewerKey(key: String) = activeNativeRemoteViewer().sendKey(key)
    fun sendRemoteViewerText(text: String) = activeNativeRemoteViewer().sendText(text)
    fun requestRemoteViewerKeyframe() = activeNativeRemoteViewer().requestKeyFrame()
    fun toggleRemoteViewerMute(muted: Boolean) = activeNativeRemoteViewer().setAudioMuted(muted)

    fun updateDesktopWorkspace(next: com.omni.bridge.desktop.DesktopWorkspaceState) {
        activeDesktopPresentation().updateWorkspace(next)
    }
    fun moveDesktopTrackpadCursor(dx: Float, dy: Float) {
        val mgr = activeDesktopPresentation()
        mgr.moveCursor(dx, dy)
        if (_uiState.value.remoteScreenViewer.isConnected) {
            val (nx, ny) = mgr.normalizedCursorPosition()
            activeNativeRemoteViewer().sendTouch("move", nx, ny)
        }
    }
    fun sendDesktopTrackpadTap() {
        val mgr = activeDesktopPresentation()
        val ws = mgr.workspaceState.value
        val hit = ws.windows
            .filterNot { it.isMinimized }
            .sortedByDescending { it.zIndex }
            .firstOrNull { it.bounds.contains(ws.cursorPosition.x, ws.cursorPosition.y) }
        if (hit != null) {
            mgr.updateWorkspace(com.omni.bridge.desktop.DesktopWindowManager.focusWindow(ws, hit.id))
        }
        if (_uiState.value.remoteScreenViewer.isConnected) {
            val (nx, ny) = mgr.normalizedCursorPosition()
            activeNativeRemoteViewer().sendTap(nx, ny)
        }
    }
    fun sendDesktopTrackpadSecondaryTap() {
        if (_uiState.value.remoteScreenViewer.isConnected) {
            activeNativeRemoteViewer().sendKey("back")
        }
    }
    fun sendDesktopTrackpadScroll(dx: Float, dy: Float) {
        if (_uiState.value.remoteScreenViewer.isConnected) {
            val (nx, ny) = activeDesktopPresentation().normalizedCursorPosition()
            activeNativeRemoteViewer().sendScroll(nx, ny, dx, dy)
        }
    }
    fun handleDesktopTrackpadPinchZoom(scaleFactor: Float) {
        val mgr = activeDesktopPresentation()
        val ws = mgr.workspaceState.value
        val activeId = ws.activeWindowId ?: return
        val win = ws.windows.firstOrNull { it.id == activeId && !it.isMinimized } ?: return
        val clampedScale = scaleFactor.coerceIn(0.8f, 1.25f)
        val dx = win.bounds.width * (clampedScale - 1f)
        val dy = win.bounds.height * (clampedScale - 1f)
        mgr.updateWorkspace(
            com.omni.bridge.desktop.DesktopWindowManager.resizeWindow(
                state = ws,
                windowId = activeId,
                zone = com.omni.bridge.desktop.ResizeZone.BOTTOM_RIGHT,
                dx = dx,
                dy = dy
            )
        )
    }
    fun sendDesktopTrackpadThreeFingerAction(action: com.omni.bridge.desktop.TouchpadAction) {
        if (!_uiState.value.remoteScreenViewer.isConnected) return
        when (action) {
            com.omni.bridge.desktop.TouchpadAction.ThreeFingerRecents -> activeNativeRemoteViewer().sendKey("recents")
            com.omni.bridge.desktop.TouchpadAction.ThreeFingerHome -> activeNativeRemoteViewer().sendKey("home")
            else -> Unit
        }
    }
    fun startCableDesktopPresentation(activityContext: Context) {
        activeDesktopPresentation().startExternalPresentation(activityContext)
    }
    fun stopCableDesktopPresentation() = activeDesktopPresentation().stopExternalPresentation()
    fun refreshExternalDisplays() = activeDesktopPresentation().refreshExternalDisplays()
    fun openDeveloperOptionsForDesktop(ctx: Context) = activeDesktopPresentation().openDeveloperOptions(ctx)

    // Bluetooth-Only Audio Accessory (Headphones / Neckbands / Earbuds) Actions
    fun startBluetoothAudioAccessoryScan() = activeAudioAccessoryCoordinator().startBluetoothAudioScan()
    fun stopBluetoothAudioAccessoryScan() = activeAudioAccessoryCoordinator().stopBluetoothAudioScan()
    fun refreshDetectedAudioAccessories() = activeAudioAccessoryCoordinator().refreshDetectedAccessories()
    fun addBluetoothAudioAccessory(candidate: com.omni.bridge.audioaccessory.BluetoothAudioCandidate) {
        val saved = activeAudioAccessoryCoordinator().addBluetoothAudioAccessory(candidate)
        openAudioAccessoryWorkspace(saved.macAddress)
    }
    fun removeAudioAccessory(macAddress: String) = activeAudioAccessoryCoordinator().removeAudioAccessory(macAddress)
    fun renameAudioAccessory(macAddress: String, newAlias: String) = activeAudioAccessoryCoordinator().renameAudioAccessory(macAddress, newAlias)
    fun openAudioAccessoryWorkspace(macAddress: String) {
        _uiState.update { it.copy(selectedWorkspacePeerId = null) }
        activeAudioAccessoryCoordinator().selectAccessory(macAddress)
    }
    fun closeAudioAccessoryWorkspace() = activeAudioAccessoryCoordinator().selectAccessory(null)
    fun connectAudioAccessory(macAddress: String) {
        viewModelScope.launch { activeAudioAccessoryCoordinator().connectAccessory(macAddress) }
    }
    fun disconnectAudioAccessory(macAddress: String) {
        viewModelScope.launch { activeAudioAccessoryCoordinator().disconnectAccessory(macAddress) }
    }
    fun refreshAudioAccessory(macAddress: String) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.refreshAll() }
    fun setAccessoryAncMode(macAddress: String, mode: com.omni.bridge.audioaccessory.AncMode) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setAncMode(mode) }
    fun setAccessoryWindNoise(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setWindNoiseReduction(enabled) }
    fun setAccessoryVocalBoost(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setVocalBoost(enabled) }
    fun setAccessoryEqPreset(macAddress: String, preset: com.omni.bridge.audioaccessory.AccessoryEqPreset) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setEqPreset(preset) }
    fun setAccessoryCustom10BandEq(macAddress: String, gainsDb: List<Int>) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setCustomEq10Band(gainsDb) }
    fun setAccessorySpatialAudio(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setSpatialAudio(enabled) }
    fun setAccessoryDynamicBass(macAddress: String, enabled: Boolean, level: Int) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setDynamicBass(enabled, level) }
    fun setAccessoryVolumeEnhancer(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setVolumeEnhancer(enabled) }
    fun setAccessoryDualConnection(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setDualConnectionEnabled(enabled) }
    fun refreshAccessoryPairedHosts(macAddress: String) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.refreshPairedHosts().map { } }
    fun connectAccessorySecondaryHost(macAddress: String, hostMac: ByteArray) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.connectSecondaryHost(hostMac) }
    fun disconnectAccessorySecondaryHost(macAddress: String, hostMac: ByteArray) =
        activeAudioAccessoryCoordinator().disconnectMultipointHost(macAddress, hostMac)
    fun swapAccessorySecondaryHost(macAddress: String, currentMac: ByteArray, targetMac: ByteArray) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.swapSecondaryHost(currentMac, targetMac) }
    fun setAccessoryControlMapping(macAddress: String, entries: List<com.omni.bridge.audioaccessory.ButtonConfigEntry>) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setControlMapping(entries) }
    fun setAccessoryDualTouchGameMode(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setDualTouchGameMode(enabled) }
    fun setAccessoryGameMode(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setGameMode(enabled) }
    fun setAccessoryAutoAnswer(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setAutoAnswer(enabled) }
    fun setAccessoryFindMyPhone(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setFindMyPhoneEnabled(enabled) }
    fun setAccessoryInEarDetection(macAddress: String, enabled: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setInEarDetection(enabled) }
    fun startAccessoryFitTest(macAddress: String) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.startFitTest() }
    fun setAccessoryFindEarbuds(macAddress: String, ringing: Boolean) =
        activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setFindEarbuds(ringing) }
    fun dismissAccessoryFindMyPhone() = activeAudioAccessoryCoordinator().dismissFindMyPhoneAlert()
    fun openSystemMediaOutputSwitcher() = activeHeadphoneController().launchSystemMediaOutputSwitcherSlice()

    fun toggleWalkieTalkieForPeer(peerId: String, hasMicPermission: Boolean): Boolean {
        val controller = activeWalkieTalkieController()
        val result = controller.toggleWalkieTalkie(peerId, _connectedPeers.value, hasMicPermission)
        _uiState.update { it.copy(walkieTalkie = controller.uiState.value) }
        return result
    }

    fun stopWalkieTalkie() {
        val controller = activeWalkieTalkieController()
        controller.stopSession(notifyPeer = true)
        _uiState.update { it.copy(walkieTalkie = controller.uiState.value) }
    }

    // Quick Share & Two-Way Clipboard Sync + Per-Device Chat & Media Hub Actions
    fun openQuickShareSheet() {
        val router = boundRouter ?: HybridTransportService.activeRouter
        router?.ensureFileServerStarted() ?: activeFileServer().startServer()
        activeClipboardQuickShareManager().refreshAuthenticatedWebDropUrl()
        _uiState.update { it.copy(showQuickShareSheet = true) }
    }
    fun closeQuickShareSheet() { _uiState.update { it.copy(showQuickShareSheet = false) } }
    fun requestOpenStudioVideoTab() {
        val engine = activeAudioEngine()
        val invite = engine.state.value.incomingGroupInvite
        if (invite != null && !invite.isGroupClosed && !invite.isPasswordProtected && invite.streamType == StudioStreamType.LOCAL_VIDEO) {
            engine.respondToStudioGroupInvite(accept = true)
        }
        _uiState.update { it.copy(pendingOpenStudioTab = true) }
    }
    fun consumeOpenStudioTabRequest() {
        _uiState.update { it.copy(pendingOpenStudioTab = false) }
    }
    fun shareQuickFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        activeClipboardQuickShareManager().hostQuickShareUris(uris)
        _uiState.update { it.copy(showQuickShareSheet = true) }
    }
    fun onExternalShareUrisReceived(uris: List<Uri>) {
        onExternalShareReceived(uris, "")
    }
    fun onExternalShareReceived(uris: List<Uri>, sharedText: String = "") {
        if (uris.isEmpty() && sharedText.isBlank()) return
        if (uris.isNotEmpty()) {
            activeClipboardQuickShareManager().hostQuickShareUris(uris)
        }
        deviceChatHubStore.setPendingExternalShare(
            PendingExternalShareRequest(uris = uris, sharedText = sharedText)
        )
        startBluetoothDiscoveryScan()
        startWifiDiscoveryScan()
    }
    fun confirmExternalShareToPeers(targets: List<Pair<String, String>>) {
        val pending = _uiState.value.deviceChatHub.pendingExternalShare ?: return
        deviceChatHubStore.setPendingExternalShare(null)
        targets.forEach { (peerId, displayName) ->
            if (pending.sharedText.isNotBlank()) {
                deviceChatHubStore.sendTextMessage(peerId = peerId, text = pending.sharedText)
            }
            pending.uris.forEach { uri ->
                deviceChatHubStore.sendMediaUriToPeer(
                    peerId = peerId,
                    peerDisplayName = displayName,
                    sourceUri = uri
                )
            }
        }
    }
    fun dismissExternalShareAndForwardSheet() {
        deviceChatHubStore.setForwardCandidate(null)
        deviceChatHubStore.setPendingExternalShare(null)
    }
    fun setDeviceChatFilter(filter: DeviceChatFilter) = deviceChatHubStore.setFilter(filter)
    fun readClipboardForDeviceChat(): String = deviceChatHubStore.readClipboardText()
    fun copyDeviceChatText(text: String) = deviceChatHubStore.copyTextToClipboard(text)
    fun sendDeviceChatText(peerId: String, text: String) = deviceChatHubStore.sendTextMessage(peerId, text)
    fun sendDeviceChatMediaUris(peerId: String, peerDisplayName: String, uris: List<Uri>) {
        uris.forEach { uri ->
            deviceChatHubStore.sendMediaUriToPeer(peerId = peerId, peerDisplayName = peerDisplayName, sourceUri = uri)
        }
    }
    fun startDeviceChatVoiceRecording(peerId: String): Boolean = deviceChatHubStore.startVoiceNoteRecording(peerId)
    fun stopDeviceChatVoiceRecording(sendToPeer: Boolean, peerDisplayName: String) =
        deviceChatHubStore.stopVoiceNoteRecording(sendToPeer, peerDisplayName)
    fun togglePlayDeviceChatAudio(item: DeviceChatItem) = deviceChatHubStore.togglePlayVoiceOrAudioItem(item)
    fun saveDeviceChatItemToDownloads(item: DeviceChatItem) = deviceChatHubStore.saveItemToPublicDownloads(item)
    fun requestForwardDeviceChatItem(item: DeviceChatItem) {
        deviceChatHubStore.setForwardCandidate(item)
        startBluetoothDiscoveryScan()
        startWifiDiscoveryScan()
    }
    fun confirmForwardDeviceChatItem(targetPeerId: String, targetDisplayName: String, sourceDisplayName: String) {
        val candidate = _uiState.value.deviceChatHub.forwardCandidateItem ?: return
        deviceChatHubStore.forwardItemToPeer(
            item = candidate,
            targetPeerId = targetPeerId,
            targetPeerDisplayName = targetDisplayName,
            sourceDeviceDisplayName = sourceDisplayName
        )
    }
    fun deleteDeviceChatItem(peerId: String, messageId: String) = deviceChatHubStore.deleteChatItem(peerId, messageId)
    fun clearDeviceChatBanner() = deviceChatHubStore.clearStatusBanner()

    private fun triggerContinuousBackgroundDiscoveryAndReconnect(targetPeerId: String) {
        startBluetoothDiscoveryScan()
        startWifiDiscoveryScan()
        connectSavedOrScannedPeer(targetPeerId)
    }

    fun clearQuickShareHosting() = activeClipboardQuickShareManager().clearHostedQuickShareItems()
    fun toggleStandaloneFtpServer(): Boolean = activeClipboardQuickShareManager().toggleFtpServer()
    fun setStandaloneFtpServerEnabled(enabled: Boolean): Boolean = activeClipboardQuickShareManager().setFtpServerEnabled(enabled)
    fun shareFilesViaBluetoothOpp(uris: List<Uri>): Boolean = activeClipboardQuickShareManager().shareFilesViaBluetoothOpp(uris)
    fun shareViaSystemAppChooser(uris: List<Uri> = emptyList(), text: String? = null): Boolean =
        activeClipboardQuickShareManager().shareViaSystemAppChooser(uris, text)
    fun sendClipboardNow(customText: String? = null): Boolean = activeClipboardQuickShareManager().sendLocalClipboardToPeers(customText)
    fun setAutoSyncClipboard(enabled: Boolean) = activeClipboardQuickShareManager().setAutoSyncClipboard(enabled)
    fun copyClipboardHistoryEntry(text: String) = activeClipboardQuickShareManager().copyHistoryItemToClipboard(text)

    // Universal Cast, Miracast WFD & Wireless Desktop Actions
    fun setCastProtocol(protocol: com.omni.bridge.cast.CastProtocolType) {
        val engine = activeUniversalCastEngine()
        engine.setSelectedProtocol(protocol)
        _uiState.update { it.copy(universalCast = engine.uiState.value) }
    }
    fun setCastContentMode(mode: com.omni.bridge.cast.CastContentMode) {
        val engine = activeUniversalCastEngine()
        engine.setSelectedContentMode(mode)
        _uiState.update { it.copy(universalCast = engine.uiState.value) }
    }
    fun setCastReceiverEnabled(enabled: Boolean) {
        val engine = activeUniversalCastEngine()
        engine.setReceiverModeEnabled(enabled)
        _uiState.update {
            it.copy(
                universalCast = engine.uiState.value,
                isCastReceiverFullScreenOpen = if (!enabled) false else it.isCastReceiverFullScreenOpen
            )
        }
    }
    fun openCastReceiverFullScreen(open: Boolean) {
        val engine = activeUniversalCastEngine()
        engine.setReceiverModeEnabled(open)
        val audioEngine = activeAudioEngine()
        if (open && engine.uiState.value.selectedContentMode == com.omni.bridge.cast.CastContentMode.AUDIO_CAST) {
            if (!audioEngine.state.value.isReceiving) {
                audioEngine.startSecondaryReceiver()
            }
        } else if (!open &&
            engine.uiState.value.selectedContentMode == com.omni.bridge.cast.CastContentMode.AUDIO_CAST &&
            audioEngine.state.value.activeGroupId == null &&
            activeTempNearbyEngine().state.value.activeGuestSession == null
        ) {
            if (audioEngine.state.value.isReceiving) {
                audioEngine.stopReceiverPipeline()
            }
        }
        _uiState.update { it.copy(universalCast = engine.uiState.value, isCastReceiverFullScreenOpen = open) }
    }
    fun attachCastReceiverSurface(surface: android.view.Surface?) = activeUniversalCastEngine().attachReceiverSurface(surface)
    fun startCastDiscovery() = activeUniversalCastEngine().startDiscovery()
    fun startCastSenderSession(
        targetIp: String,
        protocol: com.omni.bridge.cast.CastProtocolType = _uiState.value.universalCast.selectedProtocol,
        enableDesktopMode: Boolean = false,
        mediaProjection: MediaProjection? = null
    ) = activeUniversalCastEngine().startSenderSession(
        targetIp = targetIp,
        protocol = protocol,
        enableDesktopMode = enableDesktopMode,
        mediaProjection = mediaProjection,
        contentMode = _uiState.value.universalCast.selectedContentMode
    )
    fun startAudioCastToPeers() {
        val connected = _connectedPeers.value.filter { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
        val isTempBroadcasting = _uiState.value.tempNearby.isBroadcasting
        if (connected.isEmpty() && !isTempBroadcasting) return
        activeUniversalCastEngine().setSelectedContentMode(com.omni.bridge.cast.CastContentMode.AUDIO_CAST)
        val firstIp = connected.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress.orEmpty()
        if (firstIp.isNotBlank()) {
            activeUniversalCastEngine().startSenderSession(
                targetIp = firstIp,
                protocol = _uiState.value.universalCast.selectedProtocol,
                enableDesktopMode = false,
                mediaProjection = null,
                contentMode = com.omni.bridge.cast.CastContentMode.AUDIO_CAST
            )
        }
        studioController.createBroadcastGroup(StudioStreamType.SYSTEM_AUDIO)
    }
    fun startCameraAndMicCast(targetIp: String, enableLocalMonitor: Boolean = false) {
        val cleanIp = targetIp.trim()
        if (_connectedPeers.value.none { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED } && cleanIp.isEmpty()) return
        activeUniversalCastEngine().setSelectedContentMode(com.omni.bridge.cast.CastContentMode.CAMERA_MIC_CAST)
        studioController.startLiveMicCapture(enableLocalMonitor = enableLocalMonitor)
        if (cleanIp.isNotEmpty()) {
            activeUniversalCastEngine().startSenderSession(
                targetIp = cleanIp,
                protocol = _uiState.value.universalCast.selectedProtocol,
                enableDesktopMode = false,
                mediaProjection = null,
                contentMode = com.omni.bridge.cast.CastContentMode.CAMERA_MIC_CAST
            )
        }
    }
    fun stopCastSenderSession() = activeUniversalCastEngine().stopSenderSession()
    fun respondToCastConsent(sessionId: String, accepted: Boolean) {
        val engine = activeUniversalCastEngine()
        engine.respondToCastConsent(sessionId, accepted)
        _uiState.update { it.copy(universalCast = engine.uiState.value) }
    }
    fun requestPeerCastScreen(targetIp: String) {
        val engine = activeUniversalCastEngine()
        engine.requestPeerScreen(targetIp)
        _uiState.update { it.copy(universalCast = engine.uiState.value) }
    }

    // Low-Battery Power Task Gate Action
    fun setLowBatteryAutoGateEnabled(enabled: Boolean) = activePowerTaskGateMonitor().setAutoGateEnabled(enabled)

    fun clearActivityLog() {
        (boundRouter?.activityLogStore ?: HybridTransportService.activeRouter?.activityLogStore ?: fallbackActivityLogStore).clearAll()
    }

    fun openDeviceWorkspace(peerId: String) {
        val clean = peerId.trim().ifEmpty { return }
        val peer = _connectedPeers.value.firstOrNull { it.deviceId == clean }
        val saved = _uiState.value.savedPeers.firstOrNull { it.deviceId == clean }
        workspaceController.openDeviceWorkspace(clean, peer, saved)
        _uiState.update { it.copy(selectedWorkspacePeerId = clean) }
    }
    fun closeDeviceWorkspace() { workspaceController.closeDeviceWorkspace(); _uiState.update { it.copy(selectedWorkspacePeerId = null) } }

    fun ensureDefaultWorkspacePeerSelected(): String? {
        val current = _uiState.value.selectedWorkspacePeerId
        val fallback = _connectedPeers.value.firstOrNull()?.deviceId
            ?: _uiState.value.savedPeers.firstOrNull()?.deviceId
        val resolved = current ?: fallback
        if (!resolved.isNullOrBlank()) openDeviceWorkspace(resolved)
        return resolved
    }

    // Per-Peer Isolated Workspace Actions
    fun dialNumberForPeer(peerId: String, number: String, simSlotIndex: Int = -1) =
        workspaceController.dialNumber(peerId, number, simSlotIndex)
    fun sendSmsForPeer(peerId: String, addr: String, body: String, threadId: Long? = null, simSlotIndex: Int = -1) =
        workspaceController.sendSms(peerId, addr, body, threadId, simSlotIndex)
    fun selectSmsThreadForPeer(peerId: String, threadId: Long, addr: String? = null) = workspaceController.selectSmsThread(peerId, threadId, addr)
    fun syncContactsForPeer(peerId: String) = workspaceController.requestSync(peerId, DataSyncScope.CONTACTS)
    fun syncCallHistoryForPeer(peerId: String) = workspaceController.requestSync(peerId, DataSyncScope.CALL_HISTORY)
    fun syncSmsThreadsForPeer(peerId: String) = workspaceController.requestSync(peerId, DataSyncScope.SMS_THREADS)
    fun openDirectoryForPeer(peerId: String, path: String) {
        val peer = _connectedPeers.value.firstOrNull { it.deviceId == peerId }
        val host = peer?.ipAddress ?: _uiState.value.fileExplorer.selectedPeerHost
        val port = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else activeFileServer().getListeningPort()
        workspaceController.openDirectory(peerId, host, port, path)
    }
    fun selectBucketFilterForPeer(peerId: String, filter: com.omni.bridge.files.MediaBucketFilter) {
        val peer = _connectedPeers.value.firstOrNull { it.deviceId == peerId }
        val host = peer?.ipAddress ?: _uiState.value.fileExplorer.selectedPeerHost
        val port = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else activeFileServer().getListeningPort()
        workspaceController.selectBucketFilter(peerId, host, port, filter)
    }
    fun mutateContactForPeer(peerId: String, cmd: ControlPacket.RemoteContactMutationCommand) {
        workspaceController.mutateContact(peerId, cmd)
    }
    fun deleteCallLogForPeer(peerId: String, callLogId: Long) {
        workspaceController.deleteCallLogs(peerId, listOf(callLogId))
    }
    fun sendRemoteInputJsonForPeer(peerId: String, commandJson: String) {
        val router = boundRouter ?: HybridTransportService.activeRouter
        router?.sendPacket(
            ControlPacket.RemoteInputCommandPacket(commandJson = commandJson),
            targetDeviceId = peerId.takeIf { it.isNotBlank() }
        )
    }
    fun downloadEntryForPeer(peerId: String, entry: RemoteFileEntry, dest: File? = null) {
        val peer = _connectedPeers.value.firstOrNull { it.deviceId == peerId }
        val host = peer?.ipAddress ?: _uiState.value.fileExplorer.selectedPeerHost
        val port = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else activeFileServer().getListeningPort()
        val defaultDest = dest ?: File(RemoteFileAndStreamServer.defaultDownloadsDirectory(getApplication()), entry.name)
        if (!host.isNullOrBlank()) {
            workspaceController.downloadEntry(host, port, entry, defaultDest)
        } else {
            activeFileServer().requestBtFileDownload(entry) { pkt ->
                (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(pkt, targetDeviceId = peerId, preferLowPowerBt = true) ?: false
            }
        }
    }

    // Homepage Local-SIM Only Dialer, Contacts & SMS (strictly THIS device's own SIM)
    fun refreshLocalSimPersonalData() {
        viewModelScope.launch(Dispatchers.IO) {
            val contacts = runCatching { localContactsCallsEngine.loadRichContacts(maxContacts = 1500, includeThumbnails = false) }.getOrDefault(emptyList())
            val calls = runCatching { localContactsCallsEngine.loadPagedCallLogs(limit = 120, offset = 0) }.getOrDefault(emptyList())
            val (threads, msgsByThread) = runCatching {
                localSmsMmsEngine.loadThreadsAndMessages(
                    maxMessages = 250,
                    maxMessagesPerThread = 25,
                    resolveContactName = { addr -> localContactsCallsEngine.resolveContactNameForNumber(addr) }
                )
            }.getOrDefault(emptyList<SmsThreadSummary>() to emptyMap())
            val now = System.currentTimeMillis()
            _uiState.update { cur ->
                val activeTid = cur.localPersonalData.activeThreadId
                val activeMsgs = activeTid?.let { msgsByThread[it] } ?: cur.localPersonalData.activeThreadMessages
                cur.copy(
                    localPersonalData = cur.localPersonalData.copy(
                        activePeerId = "node-local",
                        contacts = contacts,
                        callHistory = calls,
                        smsThreads = threads,
                        threadMessagesByThreadId = msgsByThread,
                        activeThreadMessages = activeMsgs,
                        lastContactsSyncMs = now,
                        lastCallHistorySyncMs = now,
                        lastSmsSyncMs = now,
                        lastStatusNote = if (cur.localNode.hasSimCard) "This device SIM" else "No SIM card on this device"
                    )
                )
            }
        }
    }

    fun loadLocalSmsThreadMessages(threadId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val msgs = runCatching { localSmsMmsEngine.loadThreadMessages(threadId, limit = 120) }.getOrDefault(emptyList())
            _uiState.update { cur ->
                cur.copy(
                    localPersonalData = cur.localPersonalData.copy(
                        activeThreadId = threadId,
                        activeThreadMessages = msgs,
                        threadMessagesByThreadId = cur.localPersonalData.threadMessagesByThreadId + (threadId to msgs)
                    )
                )
            }
        }
    }

    fun dialLocalSimNumber(phoneNumber: String, simSlotIndex: Int = -1) {
        val clean = phoneNumber.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val slots = runCatching { localContactsCallsEngine.loadActiveSimSlots() }.getOrDefault(emptyList())
            val subId = slots.firstOrNull { it.slotIndex == simSlotIndex }?.subscriptionId ?: -1
            localContactsCallsEngine.placePhoneCall(clean, subId = subId)
        }
    }

    fun sendLocalSimSms(recipientAddress: String, messageBody: String, threadId: Long? = null, simSlotIndex: Int = -1) {
        val cleanAddr = recipientAddress.trim()
        val cleanBody = messageBody.trim()
        if (cleanAddr.isEmpty() || cleanBody.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val slots = runCatching { localContactsCallsEngine.loadActiveSimSlots() }.getOrDefault(emptyList())
            val subId = slots.firstOrNull { it.slotIndex == simSlotIndex }?.subscriptionId ?: -1
            localSmsMmsEngine.sendMultipartSmsImmediate(cleanAddr, cleanBody, subId = subId)
            kotlinx.coroutines.delay(500L)
            if (threadId != null) {
                loadLocalSmsThreadMessages(threadId)
            }
            refreshLocalSimPersonalData()
        }
    }

    fun deleteLocalCallLog(callLogId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            localContactsCallsEngine.deleteCallLogEntries(listOf(callLogId))
            refreshLocalSimPersonalData()
        }
    }

    fun mutateLocalContact(cmd: ControlPacket.RemoteContactMutationCommand) {
        viewModelScope.launch(Dispatchers.IO) {
            localContactsCallsEngine.executeContactMutation(cmd)
            refreshLocalSimPersonalData()
        }
    }

    // Comms / Dialer / SMS (Fixes Bug C1 & D1: Never dispatch duplicate DIAL or SMS packets!)
    fun dialNumberWithSim(phoneNumber: String, simSlotIndex: Int = -1) {
        val clean = phoneNumber.trim()
        if (clean.isEmpty()) return
        val workspacePeerId = _uiState.value.selectedWorkspacePeerId
        if (!workspacePeerId.isNullOrBlank()) {
            workspaceController.dialNumber(workspacePeerId, clean, simSlotIndex)
        } else {
            dialLocalSimNumber(clean, simSlotIndex)
        }
    }
    fun dialFromCompanion(phoneNumber: String, simSlotIndex: Int = -1) {
        dialNumberWithSim(phoneNumber, simSlotIndex)
    }
    fun sendSmsReply(
        recipientAddress: String,
        messageBody: String,
        threadId: Long? = null,
        simSlotIndex: Int = -1
    ) {
        val cleanAddr = recipientAddress.trim()
        val cleanBody = messageBody.trim()
        if (cleanAddr.isEmpty() || cleanBody.isEmpty()) return
        val peerId = _uiState.value.selectedWorkspacePeerId
        if (!peerId.isNullOrBlank()) {
            workspaceController.sendSms(peerId, cleanAddr, cleanBody, threadId, simSlotIndex)
        } else {
            sendLocalSimSms(cleanAddr, cleanBody, threadId, simSlotIndex)
        }
    }
    fun loadSmsThreadMessages(threadId: Long, recipientAddress: String? = null) {
        _uiState.value.selectedWorkspacePeerId?.let { selectSmsThreadForPeer(it, threadId, recipientAddress) }
            ?: loadLocalSmsThreadMessages(threadId)
    }
    fun syncContactsNow() { _uiState.value.selectedWorkspacePeerId?.let { syncContactsForPeer(it) } ?: refreshLocalSimPersonalData() }
    fun syncCallHistoryNow() { _uiState.value.selectedWorkspacePeerId?.let { syncCallHistoryForPeer(it) } ?: refreshLocalSimPersonalData() }
    fun syncSmsThreadsNow() { _uiState.value.selectedWorkspacePeerId?.let { syncSmsThreadsForPeer(it) } ?: refreshLocalSimPersonalData() }
    fun loadOlderCommsPage(scope: DataSyncScope) {
        val peerId = _uiState.value.selectedWorkspacePeerId
        if (peerId.isNullOrBlank()) {
            refreshLocalSimPersonalData()
            return
        }
        val mgr = activePersonalDataManager()
        mgr.setActivePeerId(peerId)
        mgr.loadNextPage(scope, isHubRole = false)
        workspaceController.onPersonalDataUpdated(peerId, mgr.state.value)
    }
    fun copyOtpToClipboard(otpCode: String) {
        val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("OTP", otpCode))
    }
    private fun resolveNotificationSourcePeer(key: String, explicitPeerId: String?): String? {
        explicitPeerId?.takeIf { it.isNotBlank() }?.let { return it }
        _uiState.value.mirroredNotifications.firstOrNull { it.notifKey == key }?.sourceDeviceId
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return _uiState.value.selectedWorkspacePeerId
            ?: _connectedPeers.value.firstOrNull()?.deviceId
    }

    fun dismissMirroredNotification(key: String, peerId: String? = null) {
        val target = resolveNotificationSourcePeer(key, peerId)
        (boundRouter ?: HybridTransportService.activeRouter)?.sendNotificationAction(
            notifKey = key,
            dismiss = true,
            targetDeviceId = target
        )
        MirroredNotificationPoster.cancelMirroredNotification(getApplication(), key)
        workspaceController.removeNotificationLocally(target, key)
    }

    fun replyMirroredNotification(key: String, text: String, peerId: String? = null) {
        val target = resolveNotificationSourcePeer(key, peerId)
        if (text.startsWith("__ACTION__:")) {
            val label = text.removePrefix("__ACTION__:").trim()
            triggerMirroredNotificationQuickAction(key, label, target)
            return
        }
        (boundRouter ?: HybridTransportService.activeRouter)?.sendNotificationAction(
            notifKey = key,
            dismiss = false,
            replyText = text,
            targetDeviceId = target
        )
    }

    fun triggerMirroredNotificationQuickAction(key: String, actionLabel: String, peerId: String? = null) {
        val target = resolveNotificationSourcePeer(key, peerId)
        (boundRouter ?: HybridTransportService.activeRouter)?.sendNotificationAction(
            notifKey = key,
            dismiss = false,
            actionLabel = actionLabel,
            targetDeviceId = target
        )
    }
    fun requestInstantNotificationSync(peerId: String? = null) {
        val target = peerId ?: _uiState.value.selectedWorkspacePeerId ?: _connectedPeers.value.firstOrNull()?.deviceId
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            router.requestInstantNotificationSync(target)
        } else {
            activePersonalDataManager().requestAllDataFromHost(DataSyncScope.ALL)
        }
    }
    fun syncAllPersonalDataAndNotificationsNow(peerId: String? = null) {
        val target = peerId ?: _uiState.value.selectedWorkspacePeerId ?: _connectedPeers.value.firstOrNull()?.deviceId
        syncContactsNow()
        syncCallHistoryNow()
        syncSmsThreadsNow()
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (!target.isNullOrBlank()) {
            router?.triggerAutoPersonalDataSyncOnConnect(target)
            router?.requestInstantNotificationSync(target)
        } else {
            activePersonalDataManager().requestAllDataFromHost(DataSyncScope.ALL)
            router?.requestInstantNotificationSync(null)
        }
    }
    fun clearMirroredNotificationsForPeer(peerId: String? = null) {
        val target = peerId ?: _uiState.value.selectedWorkspacePeerId ?: return
        workspaceController.onClearAllNotifications(target)
    }
    fun setActiveCommsSource(source: CommsSourceTarget) {
        if (source is CommsSourceTarget.ThisDeviceLocalSim) {
            val missing = PermissionRequirementChecker.evaluateMissingRequirements(getApplication(), PreConnectScope.CALLS)
            if (missing.isNotEmpty()) {
                pendingPreConnectAction = { dualPersonaController.setCommsSource(source) }
                _uiState.update { it.copy(missingPreConnectItems = missing, preConnectScope = PreConnectScope.CALLS) }
                return
            }
        }
        dualPersonaController.setCommsSource(source)
    }
    fun sendCallAction(cmd: CallActionType, audioRoute: AudioRouteTarget = AudioRouteTarget.AUTO, targetCallId: String? = null) { activeTelecomBridge().sendCallActionToHost(cmd, null, audioRoute, targetCallId = targetCallId) }
    fun sendCallDtmf(digit: Char) { activeTelecomBridge().sendDtmfDigit(digit) }
    fun toggleCallHold() { val onHold = _uiState.value.callBridge.isOnHold; sendCallAction(if (onHold) CallActionType.UNHOLD else CallActionType.HOLD) }
    fun dismissCallOverlay() { _uiState.update { it.copy(isCallOverlayDismissed = true) } }
    fun reopenCallOverlay() { _uiState.update { it.copy(isCallOverlayDismissed = false) } }
    fun dismissCommsCapabilityNotice() { settingsStore.setDismissedCommsCapabilityNotice(true); _uiState.update { it.copy(dismissedCommsCapabilityNotice = true) } }
    fun dismissFilesStorageNotice() { settingsStore.setDismissedFilesStorageNotice(true); _uiState.update { it.copy(dismissedFilesStorageNotice = true) } }
    fun dismissDialerInfoNotice() { settingsStore.setDismissedDialerInfoNotice(true); _uiState.update { it.copy(dismissedDialerInfoNotice = true) } }
    fun dismissNotificationsInfoNotice() { settingsStore.setDismissedNotificationsInfoNotice(true); _uiState.update { it.copy(dismissedNotificationsInfoNotice = true) } }
    fun dismissAudioInfoNotice() { settingsStore.setDismissedAudioInfoNotice(true); _uiState.update { it.copy(dismissedAudioInfoNotice = true) } }

    // Audio / Studio
    fun getExoPlayerOrNull(): ExoPlayer? = activeAudioEngine().getExoPlayerOrNull()
    fun getRemoteStreamExoPlayer(): ExoPlayer? = activeAudioEngine().getExoPlayerOrNull()
    fun createStudioBroadcastGroup(
        streamType: StudioStreamType = StudioStreamType.LOCAL_AUDIO,
        mediaTitle: String? = null,
        targetPeerIds: Set<String>? = null,
        isPasswordProtected: Boolean = false,
        groupPassword: String = "",
        customGroupName: String? = null
    ) {
        activeAudioEngine().createStudioBroadcastGroup(
            streamType = streamType,
            mediaTitle = mediaTitle,
            targetPeerIds = targetPeerIds,
            isPasswordProtected = isPasswordProtected,
            groupPassword = groupPassword,
            customGroupName = customGroupName
        )
    }
    fun renameStudioBroadcastGroup(newName: String) { activeAudioEngine().renameBroadcastGroup(newName) }
    fun leaveOrCloseBroadcastGroup() {
        val engine = activeAudioEngine()
        if (engine.state.value.isReceiving) engine.stopReceiverPipeline()
        if (engine.state.value.isLiveMicCapturing) engine.stopLiveMicCapture()
        if (engine.state.value.isCapturing) engine.stopSystemAudioCapture()
        engine.leaveOrCloseBroadcastGroup()
    }
    fun setGroupMemberVolume(peerId: String, volume: Float) { activeAudioEngine().setGroupMemberVolume(peerId, volume) }
    fun setGroupMemberPosition(peerId: String, position: SpeakerPosition) { activeAudioEngine().setGroupMemberPosition(peerId, position) }
    fun applyAutoSurroundLayout() { activeAudioEngine().applyAutoSurroundLayout() }
    fun setSpatialSourcePosition(x: Float, y: Float) { activeAudioEngine().setSpatialSourcePosition(x, y) }
    fun set8dOrbitEnabled(enabled: Boolean) { activeAudioEngine().set8dOrbitEnabled(enabled) }
    fun setLocalSpeakerMonitorEnabled(enabled: Boolean) {
        settingsStore.setLocalSpeakerMonitorEnabled(enabled)
        activeAudioEngine().setLocalSpeakerMonitorEnabled(enabled)
        _uiState.update { it.copy(localSpeakerMonitorEnabled = enabled) }
    }
    fun setAudioQualityPreset(preset: AudioQualityPreset) {
        settingsStore.setAudioQualityPreset(preset)
        activeAudioEngine().setAudioQualityPreset(preset)
    }
    fun setAudioEqPreset(preset: AudioEqPreset) {
        settingsStore.setAudioEqPreset(preset)
        activeAudioEngine().setAudioEqPreset(preset)
    }
    fun setCustomEqBandDb(bandIndex: Int, gainDb: Float) {
        activeAudioEngine().setCustomEqBandDb(bandIndex, gainDb)
    }
    fun resetCustomEqBands() {
        activeAudioEngine().resetCustomEqBands()
    }
    fun setPlaybackSpeed(speed: Float) {
        activeAudioEngine().setPlaybackSpeed(speed)
    }
    fun setPlaybackPitch(pitch: Float) {
        activeAudioEngine().setPlaybackPitch(pitch)
    }
    fun setMicGainBoostDb(boostDb: Float) {
        activeAudioEngine().setMicGainBoostDb(boostDb)
    }
    fun respondToStudioGroupInvite(accept: Boolean, enteredPassword: String = ""): Boolean =
        activeAudioEngine().respondToStudioGroupInvite(accept, enteredPassword)
    fun toggleGroupMemberAudio(peerId: String, enabled: Boolean? = null) {
        val shouldMute = if (enabled != null) !enabled else !activeAudioEngine().state.value.mutedGroupMemberIds.contains(peerId)
        activeAudioEngine().setGroupMemberMuted(peerId, shouldMute)
    }
    fun toggleSecondaryReceiver() {
        val engine = activeAudioEngine()
        if (engine.state.value.isReceiving) engine.stopReceiverPipeline() else engine.startSecondaryReceiver()
    }
    fun toggleSecondaryReceiver(peerId: String) { toggleGroupMemberAudio(peerId) }
    fun startSystemAudioCapture(projection: MediaProjection): Boolean = activeAudioEngine().startSystemAudioCapture(projection)
    fun stopSystemAudioCapture() { activeAudioEngine().stopSystemAudioCapture() }
    fun startLiveMicCapture(enableLocalMonitor: Boolean = settingsStore.localSpeakerMonitorEnabled.value): Boolean = activeAudioEngine().startLiveMicCapture(enableLocalMonitor)
    fun stopLiveMicCapture() { activeAudioEngine().stopLiveMicCapture() }
    fun prepareLocalMedia(contentUri: Uri) { viewModelScope.launch { activeAudioEngine().prepareLocalMedia(contentUri) } }
    fun closeMediaPlayer() { activeAudioEngine().closeMediaPlayer() }
    fun toggleSubtitles() { activeAudioEngine().toggleSubtitles() }
    fun cycleAudioTrack() { activeAudioEngine().cycleAudioTrack() }
    fun castFileEntryToStudio(entry: RemoteFileEntry) {
        viewModelScope.launch {
            val isVideo = entry.mimeType.startsWith("video/")
            val localFile = File(entry.path)
            if (localFile.exists() && localFile.isFile) {
                activeAudioEngine().castFileToStudio(Uri.fromFile(localFile), entry.name, isVideo)
            } else {
                val peerId = _uiState.value.selectedWorkspacePeerId
                val peer = _connectedPeers.value.firstOrNull { it.deviceId == peerId }
                    ?: _connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
                val streamHost = peer?.ipAddress
                    ?: _uiState.value.fileExplorer.selectedPeerHost
                    ?: _uiState.value.transportHealth.localIpv4
                    ?: "127.0.0.1"
                val streamPort = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else activeFileServer().getListeningPort()
                val streamUrl = if (entry.sealedResourceToken.isNotBlank()) {
                    activeFileServer().buildSealedResourceUrl(streamHost, streamPort, entry.sealedResourceToken)
                } else {
                    activeFileServer().buildStreamUrl(streamHost, streamPort, entry.path)
                }
                activeAudioEngine().playRemoteHttpStream(streamUrl, entry.name)
            }
        }
    }
    fun dispatchMediaSyncAction(action: MediaSyncAction, posMs: Long = -1L) { activeAudioEngine().dispatchMediaSyncCommand(action, posMs) }
    fun seekLocalMediaDelta(deltaMs: Long) { if (deltaMs >= 0) activeAudioEngine().skipForward10s() else activeAudioEngine().skipBackward10s() }
    fun seekToPositionMs(posMs: Long) { activeAudioEngine().seekToExactPositionMs(posMs) }
    fun syncAudioClocks() { viewModelScope.launch { activeAudioEngine().syncClocksWithPeers() } }
    fun setMasterSpeakerDelayMs(dMs: Long) { activeAudioEngine().setMasterSpeakerDelayMs(dMs) }
    fun setActionDelayMs(dMs: Long) { activeAudioEngine().setActionDelayMs(dMs) }
    fun setPerDeviceAcousticOffsetMs(peerId: String, offMs: Long) { activeAudioEngine().setPerDeviceAcousticOffsetMs(peerId, offMs) }

    // Files & Storage (Fixes Bug F1, F2, F3, F4 + Offline File Queue + Workspace Stream Sync!)
    fun openFileExplorer() {
        val router = boundRouter ?: HybridTransportService.activeRouter
        router?.ensureFileServerStarted()
        if (_connectedPeers.value.isEmpty() && _uiState.value.savedPeers.isNotEmpty() && settingsStore.wakeOnDemandCommandsEnabled.value) {
            router?.wakeAndReconnectDefaultPeer()
        }
        activeFileServer().onFileExplorerOpened(_connectedPeers.value, _uiState.value.transportHealth)
    }
    fun navigateRemotePath(path: String) {
        val peerId = _uiState.value.selectedWorkspacePeerId
        val peer = _connectedPeers.value.firstOrNull { peerId != null && it.deviceId == peerId }
            ?: _connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
            ?: _connectedPeers.value.firstOrNull()
        if (peer != null) {
            openDirectoryForPeer(peer.deviceId, path)
            return
        }
        val host = _uiState.value.fileExplorer.selectedPeerHost
        val port = activeFileServer().getListeningPort()
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (host.isNullOrBlank() && _connectedPeers.value.isEmpty()) {
            if (_uiState.value.savedPeers.isNotEmpty() && settingsStore.wakeOnDemandCommandsEnabled.value) {
                router?.wakeAndReconnectDefaultPeer()
            }
        }
        viewModelScope.launch { activeFileServer().fetchRemoteDirectory(host, port, path) }
    }
    fun selectRemoteBucketFilter(filter: com.omni.bridge.files.MediaBucketFilter) {
        val peerId = _uiState.value.selectedWorkspacePeerId
        val peer = _connectedPeers.value.firstOrNull { peerId != null && it.deviceId == peerId }
            ?: _connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
            ?: _connectedPeers.value.firstOrNull()
        if (peer != null) {
            selectBucketFilterForPeer(peer.deviceId, filter)
            return
        }
        val host = _uiState.value.fileExplorer.selectedPeerHost
        val port = activeFileServer().getListeningPort()
        viewModelScope.launch {
            activeFileServer().fetchRemoteDirectory(
                peerHost = host,
                peerPort = port,
                remotePath = "",
                bucketFilter = filter
            )
        }
    }
    fun downloadRemoteFile(entry: RemoteFileEntry, dest: File? = null) {
        val selectedPeerId = _uiState.value.selectedWorkspacePeerId
        val peer = _connectedPeers.value.firstOrNull { !selectedPeerId.isNullOrBlank() && it.deviceId == selectedPeerId }
            ?: _connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
            ?: _connectedPeers.value.firstOrNull()
        val isBtOnlyPeer = peer != null && peer.activeTransport == TransportType.BLUETOOTH_RFCOMM && peer.ipAddress.isNullOrBlank()
        val host = peer?.ipAddress?.takeIf { it.isNotBlank() }
            ?: if (isBtOnlyPeer) null else _uiState.value.fileExplorer.selectedPeerHost
        val port = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else activeFileServer().getListeningPort()
        val out = dest ?: File(RemoteFileAndStreamServer.defaultDownloadsDirectory(getApplication()), entry.name)
        val targetPeerId = (peer?.deviceId ?: selectedPeerId)?.takeIf { it.isNotBlank() }
        if (!host.isNullOrBlank()) {
            viewModelScope.launch {
                val res = activeFileServer().downloadFile(host, port, entry.path, out)
                if (res.isFailure) {
                    activeFileServer().requestBtFileDownload(entry) { pkt ->
                        (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(
                            pkt,
                            targetDeviceId = targetPeerId,
                            preferLowPowerBt = true
                        ) ?: false
                    }
                }
            }
        } else {
            activeFileServer().requestBtFileDownload(entry) { pkt ->
                (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(
                    pkt,
                    targetDeviceId = targetPeerId,
                    preferLowPowerBt = true
                ) ?: false
            }
        }
    }
    fun uploadLocalUriToPeer(sourceUri: Uri, destinationDir: String = "") {
        val selectedPeerId = _uiState.value.selectedWorkspacePeerId
            ?: _connectedPeers.value.firstOrNull()?.deviceId
            ?: _uiState.value.savedPeers.firstOrNull()?.deviceId
            ?: ""
        val connectedPeer = _connectedPeers.value.firstOrNull { it.deviceId == selectedPeerId }
            ?: _connectedPeers.value.firstOrNull()
        val savedPeer = _uiState.value.savedPeers.firstOrNull { it.deviceId == selectedPeerId }
            ?: _uiState.value.savedPeers.firstOrNull()
        val peerName = connectedPeer?.customAliasName?.takeIf { it.isNotBlank() }
            ?: savedPeer?.customName?.takeIf { it.isNotBlank() }
            ?: connectedPeer?.deviceName
            ?: "Saved Device"
        val isBtOnlyPeer = connectedPeer != null &&
            connectedPeer.activeTransport == TransportType.BLUETOOTH_RFCOMM &&
            connectedPeer.ipAddress.isNullOrBlank()
        val peerIp = connectedPeer?.ipAddress?.takeIf { it.isNotBlank() }
            ?: if (isBtOnlyPeer) null else _uiState.value.fileExplorer.selectedPeerHost
        val peerPort = if (connectedPeer != null && connectedPeer.httpStreamPort > 0) {
            connectedPeer.httpStreamPort
        } else {
            RemoteFileAndStreamServer.HTTP_PORT
        }
        val isBtConnected = connectedPeer != null && connectedPeer.activeTransport != TransportType.NONE
        val rawDest = destinationDir.ifBlank { _uiState.value.fileExplorer.currentPath }
        val cleanDest = if (rawDest.startsWith("__BUCKET__:")) "" else rawDest

        activeFileServer().enqueueOrSendUriToPeer(
            peerId = selectedPeerId,
            peerName = peerName,
            peerIp = peerIp,
            peerPort = peerPort,
            isBluetoothConnected = isBtConnected,
            sourceUri = sourceUri,
            destinationDir = cleanDest,
            onSendBtPacket = { pkt ->
                (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(
                    pkt,
                    targetDeviceId = selectedPeerId.ifBlank { null },
                    preferLowPowerBt = true
                ) ?: false
            }
        )
    }
    fun approveIncomingFileTransfer(transferId: String) { activeFileServer().approveIncomingTransfer(transferId) }
    fun cancelOrRemoveFileTransfer(transferId: String) { activeFileServer().cancelOrRemoveTransfer(transferId) }
    fun clearCompletedFileTransfers() { activeFileServer().clearCompletedTransfers() }
    fun streamRemoteMedia(entry: RemoteFileEntry) {
        val wsPeerId = _uiState.value.selectedWorkspacePeerId
        val wsPeer = _connectedPeers.value.firstOrNull { it.deviceId == wsPeerId }
            ?: _connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
        val peerHost = wsPeer?.ipAddress ?: _uiState.value.fileExplorer.selectedPeerHost.orEmpty()
        val peerPort = if (wsPeer != null && wsPeer.httpStreamPort > 0) wsPeer.httpStreamPort else activeFileServer().getListeningPort()
        activeFileServer().setActiveStreamTarget(entry, peerHost, peerPort)
    }
    fun closeRemoteMediaStream() { activeFileServer().clearActiveStream() }
    fun clearRemoteMediaStream() { closeRemoteMediaStream() }
    fun requestHighBandwidthP2p() { (boundRouter ?: HybridTransportService.activeRouter)?.requestHighBandwidthLink() }

    // Transport & QR
    fun startBluetoothDiscoveryScan(): Boolean = (boundRouter ?: HybridTransportService.activeRouter)?.startBtDiscoveryScan() ?: false
    fun startWifiDiscoveryScan(): Boolean = (boundRouter ?: HybridTransportService.activeRouter)?.startWifiDiscoveryScan() ?: false
    fun stopBluetoothDiscoveryScan() { (boundRouter ?: HybridTransportService.activeRouter)?.stopBtDiscoveryScan() }
    fun connectSavedOrScannedPeer(device: DiscoveredBtDevice) {
        _uiState.update { it.copy(isConnectingPeerId = device.peerDeviceId.ifBlank { device.macAddress }) }
        (boundRouter ?: HybridTransportService.activeRouter)?.connectBtDevice(device.macAddress)
    }
    fun connectSavedOrScannedPeer(peerId: String) {
        _uiState.update { it.copy(isConnectingPeerId = peerId) }
        val saved = settingsStore.findSavedPeerByIdOrMac(peerId, peerId)
            ?: _uiState.value.savedPeers.firstOrNull { it.deviceId == peerId || it.btMac.equals(peerId, ignoreCase = true) }
        val mac = saved?.btMac.orEmpty()
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (mac.isNotBlank()) {
            router?.connectBtDevice(mac)
        }
        if (!saved?.lastIp.isNullOrBlank()) {
            router?.connectSavedPeerByIp(saved!!.deviceId, saved.lastIp!!)
        }
    }

    fun initiateStandaloneWifiDirectConnect() {
        (boundRouter ?: HybridTransportService.activeRouter)?.initiateStandaloneWifiDirectConnect()
    }

    fun requestHostStoragePermission(peerId: String? = null) {
        val targetId = peerId ?: _uiState.value.selectedWorkspacePeerId
        val router = boundRouter ?: HybridTransportService.activeRouter
        router?.sendPacket(
            ControlPacket.RemotePermissionRequestPacket(
                requesterDeviceId = _uiState.value.localNode.deviceId,
                requesterName = _uiState.value.localNode.deviceName,
                permissionScope = "MANAGE_EXTERNAL_STORAGE"
            ),
            targetDeviceId = targetId?.takeIf { it.isNotBlank() }
        )
        navigateRemotePath(_uiState.value.fileExplorer.currentPath)
    }
    fun connectBluetoothDevice(macAddress: String) {
        _uiState.update { it.copy(isConnectingPeerId = macAddress) }
        (boundRouter ?: HybridTransportService.activeRouter)?.connectBtDevice(macAddress)
    }
    fun connectLanPeer(peer: DiscoveredLanPeer) {
        _uiState.update { it.copy(isConnectingPeerId = peer.deviceId.ifBlank { peer.host }) }
        (boundRouter ?: HybridTransportService.activeRouter)?.connectLanPeer(peer)
    }
    fun connectBluetoothDevice(device: DiscoveredBtDevice) { connectSavedOrScannedPeer(device) }
    fun initiatePairingWithBtPeer(device: DiscoveredBtDevice) {
        val targetId = device.peerDeviceId.ifBlank { device.macAddress }
        _uiState.update { it.copy(isConnectingPeerId = targetId) }
        val peerRole = device.advertisedRole ?: if (_uiState.value.isHubRole) TopologyMode.RECEIVER else TopologyMode.HOST
        (boundRouter ?: HybridTransportService.activeRouter)?.initiatePairingWithPeer(
            peerDeviceId = targetId,
            peerDeviceName = device.name,
            peerRole = peerRole,
            transport = TransportType.BLUETOOTH_RFCOMM,
            btMac = device.macAddress
        )
    }
    fun initiatePairingWithLanPeer(peer: DiscoveredLanPeer) {
        _uiState.update { it.copy(isConnectingPeerId = peer.deviceId.ifBlank { peer.host }) }
        (boundRouter ?: HybridTransportService.activeRouter)?.initiatePairingWithPeer(
            peerDeviceId = peer.deviceId,
            peerDeviceName = peer.deviceName,
            peerRole = peer.topologyMode,
            transport = TransportType.LAN_MDNS,
            ipAddress = peer.host
        )
    }
    fun connectWifiDirectPeer(peer: com.omni.bridge.WifiDirectPeerInfo) {
        val targetId = peer.peerDeviceId.ifBlank { peer.deviceAddress }
        _uiState.update { it.copy(isConnectingPeerId = targetId) }
        (boundRouter ?: HybridTransportService.activeRouter)?.initiateWifiDirectPairing(peer)
    }
    fun acceptIncomingPairing() {
        (boundRouter ?: HybridTransportService.activeRouter)?.acceptIncomingPairing()
        _uiState.update { it.copy(isConnectingPeerId = null) }
    }
    fun declineIncomingPairing() {
        (boundRouter ?: HybridTransportService.activeRouter)?.declineIncomingPairing()
        _uiState.update { it.copy(isConnectingPeerId = null) }
    }
    fun disconnectBluetoothDevice(deviceId: String) { (boundRouter ?: HybridTransportService.activeRouter)?.disconnectBtDevice(deviceId) }
    fun upsertSavedPeer(record: SavedPeerRecord) { settingsStore.upsertSavedPeer(record); _uiState.update { it.copy(savedPeers = settingsStore.savedPeers.value) } }
    fun removeSavedPeer(deviceId: String) {
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            router.forgetPeerPermanently(
                peerId = deviceId,
                notifyRemotePeer = true,
                onPeerWiped = {
                    workspaceController.removePeerWorkspace(deviceId)
                    _uiState.update { cur ->
                        cur.copy(
                            savedPeers = settingsStore.savedPeers.value,
                            selectedWorkspacePeerId = if (cur.selectedWorkspacePeerId == deviceId) null else cur.selectedWorkspacePeerId,
                            isConnectingPeerId = if (cur.isConnectingPeerId == deviceId) null else cur.isConnectingPeerId
                        )
                    }
                }
            )
        } else {
            val saved = settingsStore.savedPeers.value.firstOrNull { it.deviceId == deviceId }
            settingsStore.removeSavedPeer(deviceId)
            activeDeviceTlsKeystore().removePinnedPeer(deviceId)
            deviceChatHubStore.deleteAllChatsForPeer(deviceId, setOfNotNull(saved?.btMac, saved?.lastIp))
            activePersonalDataManager().clearPeerCache(deviceId)
            fallbackNotificationFilterManager.clearNotificationsForPeer(deviceId)
            workspaceController.removePeerWorkspace(deviceId)
        }
        _uiState.update { cur ->
            cur.copy(
                savedPeers = settingsStore.savedPeers.value,
                selectedWorkspacePeerId = if (cur.selectedWorkspacePeerId == deviceId) null else cur.selectedWorkspacePeerId,
                isConnectingPeerId = if (cur.isConnectingPeerId == deviceId) null else cur.isConnectingPeerId
            )
        }
    }
    fun connectByIp(ip: String) {
        val cleanIp = ip.trim()
        if (cleanIp.isEmpty()) return
        _uiState.update { it.copy(isConnectingPeerId = cleanIp) }
        (boundRouter ?: HybridTransportService.activeRouter)?.connectSavedPeerByIp("manual-$cleanIp", cleanIp)
    }
    fun shutDownAppCompletely() {
        HybridTransportService.shutDownApp(getApplication())
    }
    fun clearAllSavedDevices() {
        val currentPeers = settingsStore.savedPeers.value.toList()
        currentPeers.forEach { peer ->
            removeSavedPeer(peer.deviceId)
        }
        val coordinator = activeAudioAccessoryCoordinator()
        val currentAccessories = settingsStore.savedAudioAccessories.value.toList()
        currentAccessories.forEach { acc ->
            coordinator.removeAudioAccessory(acc.macAddress)
        }
        settingsStore.clearAllSavedDevicesAndAccessories()
        activePersonalDataManager().clearAllPeerCaches()
        _uiState.update { cur ->
            cur.copy(
                savedPeers = emptyList(),
                selectedWorkspacePeerId = null,
                isConnectingPeerId = null
            )
        }
    }
    fun renameSavedPeer(deviceId: String, name: String) { settingsStore.renameSavedPeer(deviceId, name); _uiState.update { it.copy(savedPeers = settingsStore.savedPeers.value) } }
    fun disconnectPeerKeepSaved(deviceId: String) { (boundRouter ?: HybridTransportService.activeRouter)?.disconnectPeerKeepSaved(deviceId) }
    fun refreshSystemStatus() {
        viewModelScope.launch(Dispatchers.Default) {
            val app = getApplication<Application>()
            val caps = PermissionRequirementChecker.buildCapabilityStatusList(app)
            val notifEnabled = PermissionRequirementChecker.isNotificationListenerEnabled(app)
            val localState = readLocalDeviceState(_uiState.value.backpackScopeMode == BackpackScopeMode.LOCAL)
            _uiState.update {
                it.copy(
                    localNode = localState,
                    capabilities = caps,
                    isNotificationListenerConnected = notifEnabled
                )
            }
        }
    }
    fun sendHeartbeatPulseAndRefreshStatus() {
        refreshSystemStatus()
        (boundRouter ?: HybridTransportService.activeRouter)?.sendHeartbeatPulseNow(
            preferredPeerId = _uiState.value.selectedWorkspacePeerId
        )
    }
    fun prepareWifiDirectQrGroup() {
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            router.prepareWifiDirectQrGroup { updated ->
                _uiState.update { it.copy(localQrPairingPayload = updated) }
            }
        } else {
            fallbackQrPairingManager.prepareWifiDirectGroupForQr(buildLocalQrPairingPayload()) { updated ->
                _uiState.update { it.copy(localQrPairingPayload = updated) }
            }
        }
    }
    fun prepareBluetoothQrHost() {
        val router = boundRouter ?: HybridTransportService.activeRouter
        router?.prepareBluetoothQrHost()
        val updated = buildLocalQrPairingPayload(QrTransportMode.BLUETOOTH)
        _uiState.update { it.copy(localQrPairingPayload = updated) }
        viewModelScope.launch {
            kotlinx.coroutines.delay(450L)
            val refreshed = buildLocalQrPairingPayload(QrTransportMode.BLUETOOTH)
            _uiState.update { it.copy(localQrPairingPayload = refreshed) }
        }
    }

    fun isBluetoothDiscoverable(): Boolean {
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            return router.bluetoothTransport.isClassicDiscoverable()
        }
        val app = getApplication<android.app.Application>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                app,
                android.Manifest.permission.BLUETOOTH_CONNECT
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return runCatching {
            val mgr = app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            mgr?.adapter?.scanMode == android.bluetooth.BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
        }.getOrDefault(false)
    }
    fun bindQrPreviewTextureView(textureView: TextureView) {
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            router.qrPairingManager.bindPreviewTextureView(textureView)
        } else {
            fallbackQrPairingManager.bindPreviewTextureView(textureView)
        }
    }
    fun buildLocalQrPairingPayload(mode: QrTransportMode = QrTransportMode.WIFI): ControlPacket.QrPairingPayload {
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            return router.buildLocalQrPairingPayload(mode)
        }
        val lanIp = _uiState.value.transportHealth.localIpv4
        val token = fallbackQrPairingManager.getOrCreateSessionAuthToken()
        val pin6 = PacketCodec.computeSixDigitVerificationCode(
            deviceIdA = _uiState.value.localNode.deviceId,
            deviceIdB = "QR",
            nonceA = token,
            nonceB = mode.name,
            transport = if (mode == QrTransportMode.BLUETOOTH) TransportType.BLUETOOTH_RFCOMM else TransportType.WIFI_DIRECT
        )
        return ControlPacket.QrPairingPayload(
            deviceId = _uiState.value.localNode.deviceId,
            deviceName = _uiState.value.localNode.deviceName,
            btMac = "",
            topologyMode = _uiState.value.topologyMode,
            lastKnownIp = lanIp,
            lanIpv4 = lanIp.orEmpty(),
            controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
            sessionAuthToken = token,
            qrTransportMode = mode,
            verificationCode6Digit = pin6
        )
    }
    fun startCameraQrScanner(previewTextureView: TextureView? = null, onScanned: (ControlPacket.QrPairingPayload) -> Unit = { connectFromQrPayload(it) }) {
        _uiState.update { it.copy(isQrCameraScanning = true, qrScanStatus = "Scanning Host QR...") }
        val mainSafeCallback: (ControlPacket.QrPairingPayload) -> Unit = { decoded ->
            viewModelScope.launch {
                onScanned(decoded)
            }
        }
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            router.qrPairingManager.startCameraQrScanner(previewTextureView, mainSafeCallback)
        } else {
            fallbackQrPairingManager.startCameraQrScanner(previewTextureView, mainSafeCallback)
        }
    }
    fun stopCameraQrScanner() {
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            router.qrPairingManager.stopCameraQrScanner()
        } else {
            fallbackQrPairingManager.stopCameraQrScanner()
        }
        _uiState.update { it.copy(isQrCameraScanning = false) }
    }
    fun rotateQrCameraPreview() {
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            router.qrPairingManager.rotateCameraPreview90Degrees()
        } else {
            fallbackQrPairingManager.rotateCameraPreview90Degrees()
        }
    }
    fun connectFromQrPayload(payload: ControlPacket.QrPairingPayload) {
        val targetKey = payload.deviceId.ifBlank {
            payload.btMac.ifBlank { payload.lanIpv4.ifBlank { payload.groupOwnerIp } }
        }
        val targetLabel = payload.deviceName.ifBlank { targetKey.ifBlank { "Host" } }
        val expectedPriority = if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) {
            ConnectionPriority.BLUETOOTH_LOW_POWER
        } else {
            ConnectionPriority.WIFI_HOTSPOT_FIRST
        }
        settingsStore.setConnectionPriority(expectedPriority)
        _uiState.update {
            it.copy(
                connectionPriority = expectedPriority,
                isConnectingPeerId = targetKey,
                qrScanStatus = "Connecting to $targetLabel..."
            )
        }
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            pendingQrConnectPayload = null
            router.connectFromQrPayload(payload)
        } else {
            pendingQrConnectPayload = payload
            runCatching {
                HybridTransportService.start(
                    getApplication(),
                    hubMode = settingsStore.resolveIsHubRole()
                )
            }
        }
    }

    // Settings & Pre-Connect
    fun setTopologyMode(mode: TopologyMode) {
        settingsStore.setTopologyMode(mode)
        val isHub = mode != TopologyMode.RECEIVER
        (boundRouter ?: HybridTransportService.activeRouter)?.setRole(isHub)
        _uiState.update { it.copy(topologyMode = mode, isHubRole = isHub) }
    }
    fun setConnectionPriority(p: ConnectionPriority) {
        settingsStore.setConnectionPriority(p)
        _uiState.update { it.copy(connectionPriority = p) }
        (boundRouter ?: HybridTransportService.activeRouter)?.setRole(settingsStore.resolveIsHubRole())
    }
    fun setHotspotBand(b: HotspotBand) { _uiState.update { it.copy(selectedHotspotBand = b) } }
    fun setHotspotAutoWakeEnabled(e: Boolean) { settingsStore.setHotspotAutoWakeEnabled(e); _uiState.update { it.copy(hotspotAutoWakeEnabled = e) } }
    fun setAllowHotspotPasswordSharing(e: Boolean) { settingsStore.setAllowHotspotPasswordSharing(e); _uiState.update { it.copy(allowHotspotPasswordSharing = e) } }
    fun setLanHttpPortalEnabled(enabled: Boolean) {
        settingsStore.setLanHttpPortalEnabled(enabled)
        val router = boundRouter ?: HybridTransportService.activeRouter
        if (router != null) {
            router.setLanHttpPortalEnabled(enabled)
        } else {
            fallbackFileServer.setLanHttpPortalEnabled(enabled)
            fallbackClipboardQuickShareManager.refreshAuthenticatedWebDropUrl()
        }
        _uiState.update { it.copy(lanHttpPortalEnabled = enabled) }
    }
    fun setBackgroundAutoReconnectDefault(enabled: Boolean) {
        settingsStore.setBackgroundAutoReconnectDefault(enabled)
        _uiState.update { it.copy(backgroundAutoReconnectDefault = enabled) }
    }
    fun setAutoSwitchSameWifiEnabled(enabled: Boolean) {
        settingsStore.setAutoSwitchSameWifiEnabled(enabled)
        _uiState.update { it.copy(autoSwitchSameWifiEnabled = enabled) }
    }
    fun setChatAutoSwitchWifiForFiles(enabled: Boolean) {
        settingsStore.setChatAutoSwitchWifiForFiles(enabled)
        _uiState.update { it.copy(chatAutoSwitchWifiForFiles = enabled) }
    }
    fun setChatAutoDownloadIncomingFiles(enabled: Boolean) {
        settingsStore.setChatAutoDownloadIncomingFiles(enabled)
        _uiState.update { it.copy(chatAutoDownloadIncomingFiles = enabled) }
    }
    fun setWakeOnDemandCommandsEnabled(enabled: Boolean) {
        settingsStore.setWakeOnDemandCommandsEnabled(enabled)
        _uiState.update { it.copy(wakeOnDemandCommandsEnabled = enabled) }
    }
    fun setAnnounceCallerIdOnReceiver(enabled: Boolean) {
        settingsStore.setAnnounceCallerIdOnReceiver(enabled)
        _uiState.update { it.copy(announceCallerIdOnReceiver = enabled) }
        if (!enabled) activeVoiceAnnouncementEngine().stopSpeaking()
    }
    fun setAnnounceCallerIdOnHostAccessories(enabled: Boolean) {
        settingsStore.setAnnounceCallerIdOnHostAccessories(enabled)
        _uiState.update { it.copy(announceCallerIdOnHostAccessories = enabled) }
        if (!enabled) activeVoiceAnnouncementEngine().stopSpeaking()
    }
    fun setAutoReadIncomingSmsAloud(enabled: Boolean) {
        settingsStore.setAutoReadIncomingSmsAloud(enabled)
        _uiState.update { it.copy(autoReadIncomingSmsAloud = enabled) }
        if (!enabled) activeVoiceAnnouncementEngine().stopSpeaking()
    }
    fun toggleSpeakSmsMessage(messageId: Long, senderDisplayName: String, body: String) {
        val engine = activeVoiceAnnouncementEngine()
        val started = engine.toggleSpeakSmsMessage(messageId, senderDisplayName, body)
        _uiState.update {
            it.copy(
                isSpeakingVoiceAnnouncement = started,
                activeSpeakingSmsMessageId = if (started) messageId else null
            )
        }
    }
    fun stopVoiceAnnouncement() {
        activeVoiceAnnouncementEngine().stopSpeaking()
        _uiState.update {
            it.copy(
                isSpeakingVoiceAnnouncement = false,
                activeSpeakingSmsMessageId = null
            )
        }
    }
    private fun activeVoiceAnnouncementEngine(): com.omni.bridge.audio.VoiceAnnouncementEngine =
        (boundRouter ?: HybridTransportService.activeRouter)?.voiceAnnouncementEngine
            ?: fallbackVoiceAnnouncementEngine

    fun wakeDefaultPeerNow(preferredPeerId: String? = null): Boolean {
        return (boundRouter ?: HybridTransportService.activeRouter)?.wakeAndReconnectDefaultPeer(preferredPeerId) ?: false
    }
    fun setAllowReceiverStudioBroadcast(allowed: Boolean) {
        settingsStore.setAllowReceiverStudioBroadcast(allowed)
        _uiState.update { it.copy(allowReceiverStudioBroadcast = allowed) }
    }
    fun setRequireFileAcceptConfirmation(required: Boolean) {
        settingsStore.setRequireFileAcceptConfirmation(required)
        activeFileServer().setRequireFileAcceptConfirmation(required)
        _uiState.update { it.copy(requireFileAcceptConfirmation = required) }
    }
    fun setAutoCopyIncomingOtp(enabled: Boolean) {
        settingsStore.setAutoCopyIncomingOtp(enabled)
        _uiState.update { it.copy(autoCopyIncomingOtp = enabled) }
    }
    fun setTwoWayNotificationDismissSync(enabled: Boolean) {
        settingsStore.setTwoWayNotificationDismissSync(enabled)
        (boundRouter ?: HybridTransportService.activeRouter)?.settingsStore?.setTwoWayNotificationDismissSync(enabled)
        _uiState.update { it.copy(twoWayNotificationDismissSync = enabled) }
    }
    fun setPreferredOutgoingSimSlot(slotIndex: Int) {
        settingsStore.setPreferredOutgoingSimSlot(slotIndex)
        activeTelecomBridge().setSelectedSimSlotIndex(slotIndex)
        activePersonalDataManager().setSelectedSimSlotIndex(slotIndex)
        _uiState.update { it.copy(preferredOutgoingSimSlot = slotIndex) }
    }
    fun setAutoPlayOpenGroupAudio(enabled: Boolean) {
        settingsStore.setAutoPlayOpenGroupAudio(enabled)
        _uiState.update { it.copy(autoPlayOpenGroupAudio = enabled) }
    }
    fun setThemeMode(m: AppThemeMode) {
        settingsStore.setThemeMode(m)
        _uiState.update { it.copy(themeMode = m) }
        HybridTransportService.refreshNotificationTheme(getApplication())
    }
    fun setFontPreset(p: AppFontPreset) { settingsStore.setFontPreset(p); _uiState.update { it.copy(fontPreset = p) } }
    fun setDynamicColor(e: Boolean) {
        settingsStore.setDynamicColor(e)
        _uiState.update { it.copy(dynamicColor = e) }
        HybridTransportService.refreshNotificationTheme(getApplication())
    }
    fun setMaterialPalette(palette: MaterialThemePalette) {
        settingsStore.setMaterialPalette(palette)
        if (settingsStore.dynamicColor.value) {
            settingsStore.setDynamicColor(false)
        }
        _uiState.update { it.copy(materialPalette = palette, dynamicColor = false) }
        HybridTransportService.refreshNotificationTheme(getApplication())
    }
    fun setNotificationFilterMode(m: NotificationFilterMode) {
        settingsStore.setNotificationFilterMode(m)
        val router = boundRouter ?: HybridTransportService.activeRouter
        router?.notificationFilterManager?.setFilterMode(m)
        _uiState.update { it.copy(notificationFilterMode = m) }
        router?.replayActiveNotificationsToPeer("")
    }
    fun setAppNotificationAllowed(pkg: String, allowed: Boolean) {
        fallbackNotificationFilterManager.setAppAllowed(pkg, allowed)
        val router = boundRouter ?: HybridTransportService.activeRouter
        router?.notificationFilterManager?.setAppAllowed(pkg, allowed)
        _uiState.update { it.copy(allowedNotificationPackages = settingsStore.allowedNotificationPackages.value) }
        if (allowed) router?.replayActiveNotificationsToPeer("")
    }
    fun setAppNotificationExcluded(pkg: String, excluded: Boolean) {
        fallbackNotificationFilterManager.setAppExcluded(pkg, excluded)
        val router = boundRouter ?: HybridTransportService.activeRouter
        router?.notificationFilterManager?.setAppExcluded(pkg, excluded)
        _uiState.update { it.copy(hiddenNotificationPackages = settingsStore.hiddenNotificationPackages.value) }
        if (!excluded) router?.replayActiveNotificationsToPeer("")
    }
    fun loadInstalledAppsForNotifications(forceRefresh: Boolean = false) {
        requestRemoteAppCatalog()
        if (_uiState.value.isLoadingInstalledApps) return
        if (!forceRefresh && _uiState.value.installedApps.isNotEmpty()) return
        _uiState.update { it.copy(isLoadingInstalledApps = true) }
        viewModelScope.launch {
            val localApps = withContext(Dispatchers.IO) {
                fallbackNotificationFilterManager.queryInstalledAppsSync(forceRefresh = forceRefresh)
            }
            _uiState.update { cur ->
                val remoteEntries = cur.remoteAppCatalog.map {
                    InstalledAppEntry(
                        packageName = it.packageName,
                        appName = it.label.ifBlank { it.packageName },
                        isSystemApp = false
                    )
                }
                val mirroredEntries = cur.mirroredNotifications.map {
                    InstalledAppEntry(
                        packageName = it.packageName,
                        appName = it.appName.ifBlank { it.packageName },
                        isSystemApp = false
                    )
                }
                val merged = (remoteEntries + mirroredEntries + localApps)
                    .distinctBy { it.packageName }
                    .sortedBy { it.appName.lowercase() }
                cur.copy(
                    installedApps = merged,
                    isLoadingInstalledApps = false
                )
            }
        }
    }
    fun setBackpackSpeakerFirewallEnabled(e: Boolean) { settingsStore.setBackpackSpeakerFirewallEnabled(e); _uiState.update { it.copy(backpackSpeakerFirewallEnabled = e) } }
    fun setBackpackScopeMode(m: BackpackScopeMode) {
        val prev = _uiState.value.backpackScopeMode
        val router = boundRouter ?: HybridTransportService.activeRouter
        when (m) {
            BackpackScopeMode.LOCAL -> {
                if (router != null) router.setBackpackMode(true) else activePowerManager().setBackpackMode(true, broadcastToPeers = false)
            }
            BackpackScopeMode.REMOTE -> {
                if (prev == BackpackScopeMode.LOCAL) {
                    if (router != null) router.setBackpackMode(false) else activePowerManager().setBackpackMode(false, broadcastToPeers = false)
                }
                toggleRemoteBackpackMode(true)
            }
            BackpackScopeMode.OFF -> {
                if (router != null) router.setBackpackMode(false) else activePowerManager().setBackpackMode(false, broadcastToPeers = false)
                if (prev == BackpackScopeMode.REMOTE) {
                    toggleRemoteBackpackMode(false)
                }
            }
        }
        _uiState.update { it.copy(backpackScopeMode = m, localNode = it.localNode.copy(isBackpackMode = m == BackpackScopeMode.LOCAL)) }
    }
    fun toggleRemoteBackpackMode(enable: Boolean) { (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(ControlPacket.ModeToggleCommand(targetDeviceId = "*", enableBackpackMode = enable)) }
    fun toggleRemoteBackpackMode(peerId: String, enable: Boolean) { (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(ControlPacket.ModeToggleCommand(targetDeviceId = peerId, enableBackpackMode = enable), targetDeviceId = peerId) }
    fun setPauseForBankingAppsEnabled(e: Boolean) { settingsStore.setPauseForBankingAppsEnabled(e); BankingAppPauseGuard.setEnabled(e); _uiState.update { it.copy(pauseForBankingAppsEnabled = e) } }
    fun setDeveloperDiagnosticsEnabled(e: Boolean) { settingsStore.setDeveloperDiagnosticsEnabled(e); _uiState.update { it.copy(developerDiagnosticsEnabled = e) } }
    fun setShowDeviceLatencyTelemetry(enabled: Boolean) {
        settingsStore.setShowDeviceLatencyTelemetry(enabled)
        _uiState.update { it.copy(showDeviceLatencyTelemetry = enabled) }
    }
    fun setDismissedPreFlightBanner(d: Boolean) { settingsStore.setDismissedPreFlightBanner(d); _uiState.update { it.copy(dismissedPreFlightBanner = d) } }
    fun togglePowerModule(moduleKey: String, enabled: Boolean) {
        activePowerManager().updateModules(
            transform = { current ->
                when (moduleKey) {
                    BridgeModuleKeys.TRUECALLER_SCRAPER -> current.copy(isTruecallerScraperEnabled = enabled)
                    BridgeModuleKeys.SINGLE_HEADPHONE_BYPASS -> current.copy(isSingleHeadphoneBypassEnabled = enabled)
                    else -> current
                }
            },
            broadcastToPeers = true
        )
    }
    fun switchPeerToWifi(peerId: String? = null, preferWifiDirect: Boolean = false) {
        (boundRouter ?: HybridTransportService.activeRouter)?.switchPeerToWifi(
            peerId = peerId,
            preferWifiDirect = preferWifiDirect,
            reason = "manual_ui"
        )
    }
    fun switchPeerToBluetooth(peerId: String? = null) {
        (boundRouter ?: HybridTransportService.activeRouter)?.switchPeerToBluetooth(
            peerId = peerId,
            reason = "manual_ui"
        )
    }
    fun escalateToWifiDirect(peerId: String? = null) {
        val router = boundRouter ?: HybridTransportService.activeRouter ?: return
        val resolved = peerId ?: _connectedPeers.value.firstOrNull()?.deviceId
        if (!resolved.isNullOrBlank()) {
            router.switchPeerToWifi(resolved, preferWifiDirect = true, reason = "manual_wifi_direct")
        } else {
            router.escalateToWifiDirect()
        }
    }
    fun escalateToSystemHotspot(band: HotspotBand = HotspotBand.BAND_5GHZ, targetPeerKey: String? = null) {
        if (_connectedPeers.value.none { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }) return
        (boundRouter ?: HybridTransportService.activeRouter)?.escalateToSystemHotspot(band, targetPeerKey)
    }
    fun controlRemoteHotspotViaBluetooth(enable: Boolean, band: HotspotBand = HotspotBand.BAND_5GHZ): Boolean {
        if (_connectedPeers.value.none { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }) return false
        return (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(ControlPacket.HotspotWakeCommand(enable, band), preferLowPowerBt = true) ?: false
    }
    fun wakeRemoteHotspotViaBluetooth(targetPeerKey: String? = null): Boolean {
        if (_connectedPeers.value.none { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }) return false
        return (boundRouter ?: HybridTransportService.activeRouter)?.sendPacket(
            ControlPacket.HotspotWakeCommand(enableHotspot = true, preferredBand = _uiState.value.selectedHotspotBand),
            targetDeviceId = targetPeerKey,
            preferLowPowerBt = true
        ) ?: false
    }
    fun hotspotWarningText(): String =
        "Android automatically turns off Wi-Fi Hotspot after ~10 minutes if no client stays connected. Bridge Bluetooth Auto-Wake restores it on demand."
    fun setBluetoothEnabledWhileOnHotspot(enabled: Boolean, peerId: String? = null) { (boundRouter ?: HybridTransportService.activeRouter)?.setBluetoothEnabledWhileOnHotspot(enabled, peerId) }
    fun requestHotspotPasswordFromHost(peerId: String? = null) { (boundRouter ?: HybridTransportService.activeRouter)?.requestHotspotPasswordFromHost(peerId) }
    fun setHeadphoneRoutingMode(mode: HeadphoneRoutingMode) { settingsStore.setHeadphoneRoutingMode(mode); activeHeadphoneController().setRoutingMode(mode) }
    fun selectTargetHeadphone(mac: String, name: String? = null) { settingsStore.setSavedHeadphoneMac(mac); activeHeadphoneController().selectTargetHeadphone(mac, name) }
    fun refreshPairedHeadphones() { activeHeadphoneController().refreshBondedDevices() }
    fun refreshBondedHeadphones() { refreshPairedHeadphones() }
    fun selectPacketSampleKind(kind: PacketSampleKind) { _uiState.update { it.copy(selectedPacketKind = kind) } }
    fun inspectPacket(kind: PacketSampleKind) { selectPacketSampleKind(kind) }
    fun completePermissionOnboarding() {
        settingsStore.setHasCompletedPermissionOnboarding(true)
        _uiState.update { it.copy(hasCompletedPermissionOnboarding = true) }
        refreshSystemStatus()
        HybridTransportService.start(getApplication(), hubMode = settingsStore.resolveIsHubRole())
    }

    fun checkPermissionsOrRun(scope: PreConnectScope, action: () -> Unit) {
        val hasConnectedRemotePeer = _connectedPeers.value.isNotEmpty() ||
            !_uiState.value.selectedWorkspacePeerId.isNullOrBlank() ||
            _uiState.value.savedPeers.isNotEmpty()
        val isRemoteCommsMode = activeCommsSource.value is CommsSourceTarget.RemotePeer ||
            (hasConnectedRemotePeer && !isLocalDefaultDialerOrSms.value)

        // Never demand local Contacts/Call/SMS/Storage permissions just to view a connected remote device's data!
        if ((scope == PreConnectScope.CALLS || scope == PreConnectScope.SMS) && isRemoteCommsMode) {
            action()
            return
        }
        if (scope == PreConnectScope.FILES && hasConnectedRemotePeer) {
            action()
            return
        }

        val missing = PermissionRequirementChecker.evaluateMissingRequirements(getApplication(), scope)
        if (missing.isEmpty()) {
            action()
        } else {
            pendingPreConnectAction = action
            _uiState.update { it.copy(missingPreConnectItems = missing, preConnectScope = scope) }
        }
    }

    fun recheckPreConnectRequirements() {
        val scope = _uiState.value.preConnectScope ?: return
        val missing = PermissionRequirementChecker.evaluateMissingRequirements(getApplication(), scope)
        if (missing.isEmpty()) {
            proceedAfterPreConnectGrant()
        } else {
            _uiState.update { it.copy(missingPreConnectItems = missing) }
        }
    }

    fun dismissPreConnectSheet(proceedAnyway: Boolean) {
        if (proceedAnyway) proceedAfterPreConnectGrant() else dismissPreConnectSheet()
    }

    fun dismissPreConnectSheet() {
        pendingPreConnectAction = null
        _uiState.update { it.copy(missingPreConnectItems = emptyList(), preConnectScope = null) }
    }

    fun proceedAfterPreConnectGrant() {
        val action = pendingPreConnectAction
        pendingPreConnectAction = null
        _uiState.update { it.copy(missingPreConnectItems = emptyList(), preConnectScope = null) }
        refreshSystemStatus()
        action?.invoke()
    }

    fun buildBatteryOptimizationIntent(): Intent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${getApplication<Application>().packageName}")
    )

    fun buildHotspotSettingsIntent(): Intent = Intent(Settings.ACTION_WIRELESS_SETTINGS)
    fun buildDndPolicyIntent(): Intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
    fun getMissingPermissionsList(): List<String> = PermissionRequirementChecker.getAllMissingRuntimePermissions(getApplication())
    fun runtimePermissionsToRequest(): Array<String> = getMissingPermissionsList().toTypedArray()
    fun permissionsForCapability(capId: String): Array<String> =
        PermissionRequirementChecker.getMissingRuntimePermissionsForCapability(getApplication(), capId).toTypedArray()

    private fun detectLocalSimPresence(context: Context): Boolean {
        val hasTelephony = context.packageManager?.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY) == true
        if (!hasTelephony) return false
        return runCatching {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            val simState = tm?.simState ?: android.telephony.TelephonyManager.SIM_STATE_UNKNOWN
            when (simState) {
                android.telephony.TelephonyManager.SIM_STATE_ABSENT,
                android.telephony.TelephonyManager.SIM_STATE_NOT_READY,
                android.telephony.TelephonyManager.SIM_STATE_PERM_DISABLED -> false
                else -> true
            }
        }.getOrDefault(false)
    }

    private fun readLocalDeviceState(isBackpack: Boolean): PeerDeviceState {
        val app = getApplication<Application>()
        val isTab = app.resources.configuration.smallestScreenWidthDp >= 600
        val hasSim = detectLocalSimPresence(app)
        val hw = hardwareTelemetryProvider.readLiveTelemetry()
        val allowReceiver = settingsStore.allowReceiverStudioBroadcast.value ||
            settingsStore.topologyMode.value == TopologyMode.SIMULTANEOUS
        val caps = PermissionRequirementChecker.readLocalCapabilities(
            context = app,
            hasSimCard = hasSim,
            allowReceiverBroadcast = allowReceiver
        )
        return PeerDeviceState(
            deviceId = "node-local",
            deviceName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "This Device" },
            batteryPct = hw.batteryPercent.coerceAtLeast(0),
            tempCelsius = hw.batteryTempCelsius,
            isCharging = hw.isCharging,
            isBackpackMode = isBackpack,
            activeTransport = TransportType.NONE,
            isTablet = isTab,
            hasSimCard = hasSim,
            isWifiConnected = hw.isWifiConnected,
            isMobileDataActive = hw.isMobileDataActive,
            isBluetoothActive = hw.isBluetoothActive,
            thermalStatus = hw.thermalStatus,
            cellularNetworkType = if (hw.isMobileDataActive) hw.networkLabel.substringAfter("Wi-Fi + ").takeUnless { it == "Wi-Fi" || it == "Offline" }.orEmpty() else "",
            capabilities = caps,
            hasLiveTelemetry = true
        )
    }

    fun setAppForegroundState(inForeground: Boolean) {
        (boundRouter ?: HybridTransportService.activeRouter)?.remoteActionCoordinator?.isAppInForeground = inForeground
    }

    fun respondToRemoteAction(requestId: String, granted: Boolean) {
        (boundRouter ?: HybridTransportService.activeRouter)?.remoteActionCoordinator?.respondToRequest(requestId, granted)
    }

    fun requestRemoteAccessibilityPermission(peerId: String) {
        (boundRouter ?: HybridTransportService.activeRouter)?.remoteActionCoordinator?.sendSilentActionRequest(
            peerId = peerId,
            actionType = RemoteActionType.ACCESSIBILITY_SERVICE,
            reason = "Requested Touchpad & Cursor control on this device"
        )
    }

    fun setAudioShareMode(mode: AudioShareMode) {
        activeAudioEngine().setAudioShareMode(mode)
    }

    fun startBluetoothSpeakerMode(mediaTitle: String? = null) {
        activeAudioEngine().startBluetoothSpeakerMode(mediaTitle)
    }

    fun stopBluetoothSpeakerMode() {
        activeAudioEngine().stopBluetoothSpeakerMode()
    }

    private fun activeTempNearbyEngine(): com.omni.bridge.transport.TempNearbyBroadcastEngine =
        (boundRouter ?: HybridTransportService.activeRouter)?.tempNearbyEngine ?: fallbackTempNearbyEngine

    fun startTempNearbyBroadcast(
        kind: com.omni.bridge.transport.TempBroadcastKind,
        title: String = "",
        passcode: String = ""
    ) {
        if (kind == com.omni.bridge.transport.TempBroadcastKind.SYNC_PLAY ||
            kind == com.omni.bridge.transport.TempBroadcastKind.STUDIO_GROUP ||
            kind == com.omni.bridge.transport.TempBroadcastKind.QUICK_SHARE
        ) {
            (boundRouter ?: HybridTransportService.activeRouter)?.ensureFileServerStarted()
        } else if (kind == com.omni.bridge.transport.TempBroadcastKind.CAST_STREAM) {
            activeUniversalCastEngine().setReceiverModeEnabled(true)
        }
        activeTempNearbyEngine().startBroadcast(kind = kind, title = title, passcode = passcode)
    }

    fun stopTempNearbyBroadcast() {
        activeTempNearbyEngine().stopBroadcast()
    }

    fun setTempNearbyReceiving(enabled: Boolean) {
        activeTempNearbyEngine().setReceivingEnabled(enabled)
    }

    fun joinTempNearbyBroadcast(
        broadcast: com.omni.bridge.transport.DiscoveredTempBroadcast,
        enteredPasscode: String = ""
    ): String? {
        val result = activeTempNearbyEngine().joinDiscoveredBroadcast(broadcast, enteredPasscode)
        val guest = result.getOrElse { return it.message ?: "Incorrect passcode" }
        when (guest.kind) {
            com.omni.bridge.transport.TempBroadcastKind.AUDIO_SHARE,
            com.omni.bridge.transport.TempBroadcastKind.STUDIO_GROUP,
            com.omni.bridge.transport.TempBroadcastKind.SYNC_PLAY -> {
                if (!activeAudioEngine().state.value.isReceiving) {
                    activeAudioEngine().startSecondaryReceiver()
                }
            }
            com.omni.bridge.transport.TempBroadcastKind.QUICK_SHARE -> {
                if (guest.quickShareUrl.isNotBlank()) {
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(guest.quickShareUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        getApplication<Application>().startActivity(intent)
                    }
                }
            }
            com.omni.bridge.transport.TempBroadcastKind.CAST_STREAM -> {
                val resolvedIp = guest.hostIp.ifBlank { "192.168.49.1" }
                activeUniversalCastEngine().syncTempNearbyCastSinks(
                    listOf(
                        com.omni.bridge.cast.DiscoveredCastSink(
                            id = "temp-$resolvedIp",
                            friendlyName = guest.hostName.ifBlank { resolvedIp },
                            ipAddress = resolvedIp,
                            controlPort = com.omni.bridge.cast.UniversalCastEngine.CAST_CONTROL_PORT,
                            rtpPort = com.omni.bridge.cast.UniversalCastEngine.CAST_RTP_PORT,
                            protocol = com.omni.bridge.cast.CastProtocolType.BRIDGE_DIRECT,
                            supportsDesktopMode = true
                        )
                    )
                )
            }
        }
        return null
    }

    fun leaveTempGuestSession() {
        val activeKind = activeTempNearbyEngine().state.value.activeGuestSession?.kind
        activeTempNearbyEngine().leaveGuestSession()
        if (activeKind == com.omni.bridge.transport.TempBroadcastKind.CAST_STREAM) {
            activeUniversalCastEngine().syncTempNearbyCastSinks(emptyList())
        } else if (activeKind != null && activeKind != com.omni.bridge.transport.TempBroadcastKind.QUICK_SHARE) {
            activeAudioEngine().stopReceiverPipeline()
        }
    }

    fun setStudioScannerActive(enabled: Boolean) {
        studioBroadcastDiscoveryCoordinator.setScanning(enabled)
    }

    fun refreshStudioBroadcastScan() {
        studioBroadcastDiscoveryCoordinator.refreshScan()
    }

    fun selectStudioBroadcastCategory(category: com.omni.bridge.transport.StudioBroadcastCategory) {
        studioBroadcastDiscoveryCoordinator.selectCategory(category)
    }

    fun connectUnifiedBroadcastSource(
        source: com.omni.bridge.transport.UnifiedBroadcastSource,
        passcode: String = ""
    ): String? {
        source.tempBroadcast?.let { temp ->
            return joinTempNearbyBroadcast(temp, passcode)
        }
        source.studioGroup?.let {
            respondToStudioGroupInvite(accept = true, enteredPassword = passcode)
            return null
        }
        source.castSink?.let { sink ->
            setCastProtocol(sink.protocol)
            startCastSenderSession(
                targetIp = sink.ipAddress,
                protocol = sink.protocol,
                enableDesktopMode = false
            )
            return null
        }
        return "Broadcast source no longer available"
    }

    fun disconnectUnifiedBroadcastSource(source: com.omni.bridge.transport.UnifiedBroadcastSource) {
        when {
            source.tempBroadcast != null -> leaveTempGuestSession()
            source.studioGroup != null -> leaveOrCloseBroadcastGroup()
            source.castSink != null -> stopCastSenderSession()
        }
    }
}
