package com.omni.bridge.ui.viewmodel

import android.app.Application
import com.omni.bridge.AppNotificationFilterManager
import com.omni.bridge.BackpackAndPowerManager
import com.omni.bridge.CallerIdAndTelecomBridge
import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.ControlPacket
import com.omni.bridge.HeadphoneMultipointController
import com.omni.bridge.HybridTransportService
import com.omni.bridge.InstalledAppEntry
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.PersonalDataSyncManager
import com.omni.bridge.QrPairingManager
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.data.ActivityLogStore
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.data.DeviceChatAndMediaHubStore
import com.omni.bridge.audio.VoiceAnnouncementEngine
import com.omni.bridge.audio.WalkieTalkieController
import com.omni.bridge.audioaccessory.AudioAccessoryCoordinator
import com.omni.bridge.cast.UniversalCastEngine
import com.omni.bridge.clipboard.InstantDropManager
import com.omni.bridge.desktop.DesktopPresentationManager
import com.omni.bridge.mesh.OfflineMeshCoordinator
import com.omni.bridge.power.PowerTaskGateMonitor
import com.omni.bridge.remote.NativeRemoteViewerClient
import com.omni.bridge.remote.RemoteScreenWebSocketServer
import com.omni.bridge.security.DeviceTlsKeystore
import com.omni.bridge.transport.NetworkTelemetrySampler
import com.omni.bridge.transport.TempNearbyBroadcastEngine
import com.omni.bridge.transport.TransportRouter
import com.omni.bridge.ui.BackpackScopeMode
import com.omni.bridge.ui.BridgeUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * Owns lazy fallback subsystem instances (used when [HybridTransportService] is unbound, e.g. in tests),
 * live [TransportRouter] subsystem resolvers, and Flow collection wiring into [BridgeUiState].
 */
class BridgeSubsystemRegistry(
    private val application: Application,
    private val scope: CoroutineScope,
    private val settingsStore: BridgeSettingsStore,
    private val uiState: MutableStateFlow<BridgeUiState>,
    private val connectedPeers: MutableStateFlow<List<PeerDeviceState>>,
    private val routerProvider: () -> TransportRouter?,
    private val onTriggerBackgroundReconnect: (String) -> Unit
) {
    @Volatile
    private var lastProcessedDownloadedFilePath: String? = null

    val fallbackPowerManager by lazy {
        BackpackAndPowerManager(
            application,
            "node-local",
            onSendPacket = { activeRouter()?.sendPacket(it, preferLowPowerBt = true) }
        )
    }
    val fallbackPowerGateMonitor by lazy { PowerTaskGateMonitor(application) }
    val fallbackClipboardQuickShareManager by lazy {
        InstantDropManager(
            context = application,
            scope = scope,
            localDeviceIdProvider = { uiState.value.localNode.deviceId },
            localDeviceNameProvider = { uiState.value.localNode.deviceName },
            localIpv4Provider = { uiState.value.transportHealth.localIpv4 },
            httpPortProvider = { activeFileServer().getListeningPort() },
            isHttpsActiveProvider = { activeFileServer().isTlsActive() },
            lanHttpPortalEnabledProvider = { settingsStore.lanHttpPortalEnabled.value },
            httpCompatPortProvider = { activeFileServer().getHttpCompatibilityPort() },
            isLowBatteryGatedProvider = { activePowerTaskGateMonitor().shouldPauseNonCriticalSync() },
            onSendPacket = { activeRouter()?.sendPacket(it) == true },
            onEnsureHttpServerStarted = { activeRouter()?.ensureFileServerStarted() }
        )
    }
    val fallbackUniversalCastEngine by lazy {
        UniversalCastEngine(
            context = application,
            scope = scope,
            isLowBatteryGatedProvider = { activePowerTaskGateMonitor().shouldPauseNonCriticalSync() },
            tlsContextProvider = { activeDeviceTlsKeystore().buildMutualTlsContext() }
        )
    }
    val fallbackFileServer by lazy {
        RemoteFileAndStreamServer(
            application,
            RemoteFileAndStreamServer.HTTP_PORT,
            onRequestHighBandwidthElevation = { activeRouter()?.requestHighBandwidthLink() },
            requireUserApprovalProvider = { settingsStore.requireFileAcceptConfirmation.value },
            tlsContextProvider = { activeDeviceTlsKeystore().buildMutualTlsContext() },
            tlsSocketFactoryProvider = { activeDeviceTlsKeystore().buildMutualTlsContext()?.socketFactory }
        ).apply {
            setLanHttpPortalEnabled(settingsStore.lanHttpPortalEnabled.value)
        }
    }
    val fallbackAudioEngine by lazy {
        MultiSpeakerAudioEngine(application, "node-local", { activeRouter() }, { activeFileServer() })
    }
    val fallbackTempNearbyEngine by lazy {
        TempNearbyBroadcastEngine(
            context = application,
            scope = scope,
            localDeviceId = uiState.value.localNode.deviceId,
            localDeviceNameProvider = { uiState.value.localNode.deviceName },
            localIpv4Provider = { uiState.value.transportHealth.localIpv4.orEmpty() },
            quickShareUrlProvider = {
                uiState.value.clipboardQuickShare.activeShareUrl
                    .ifBlank { uiState.value.clipboardQuickShare.authenticatedWebDropUrl }
            },
            activeMemberCountProvider = {
                (uiState.value.audioEngine.joinedGroupMemberIds.size + 1).coerceAtLeast(1)
            },
            isLowBatteryGatedProvider = { activePowerTaskGateMonitor().shouldPauseNonCriticalSync() }
        )
    }
    val fallbackHeadphoneController by lazy {
        HeadphoneMultipointController(application) { activeRouter()?.sendPacket(it) == true }
    }
    val fallbackPersonalDataManager by lazy {
        PersonalDataSyncManager(
            application,
            localDeviceIdProvider = { uiState.value.localNode.deviceId },
            autoCopyOtpProvider = { settingsStore.autoCopyIncomingOtp.value },
            onSendPacket = { activeRouter()?.sendPacket(it) == true }
        )
    }
    val fallbackTelecomBridge by lazy {
        CallerIdAndTelecomBridge(
            application,
            fallbackHeadphoneController,
            { activeRouter()?.sendPacket(it) == true },
            { fallbackPersonalDataManager.onCallEnded() }
        )
    }
    val fallbackQrPairingManager by lazy { QrPairingManager(application) }
    val fallbackNotificationFilterManager by lazy { AppNotificationFilterManager(application, settingsStore) }
    val fallbackActivityLogStore by lazy { ActivityLogStore(application) }
    val fallbackWalkieTalkieController by lazy {
        WalkieTalkieController(
            scope = scope,
            localDeviceIdProvider = { uiState.value.localNode.deviceId },
            onSendPacket = { pkt, targetId, preferBt ->
                activeRouter()?.sendPacket(pkt, targetDeviceId = targetId, preferLowPowerBt = preferBt) ?: false
            }
        )
    }
    val fallbackVoiceAnnouncementEngine by lazy { VoiceAnnouncementEngine(application) }
    val fallbackAudioAccessoryCoordinator by lazy {
        AudioAccessoryCoordinator(
            context = application,
            scope = scope,
            settingsStore = settingsStore,
            headphoneControllerProvider = { activeHeadphoneController() }
        )
    }
    val fallbackRemoteScreenHost by lazy {
        RemoteScreenWebSocketServer(
            context = application,
            localIpProvider = { uiState.value.transportHealth.localIpv4 },
            clipboardManager = activeClipboardQuickShareManager(),
            tlsContextProvider = { activeDeviceTlsKeystore().buildMutualTlsContext() },
            localCertFingerprintProvider = { activeDeviceTlsKeystore().getLocalCertFingerprintHex() }
        )
    }
    val fallbackNativeRemoteViewer by lazy {
        NativeRemoteViewerClient(
            tlsContextProvider = { activeDeviceTlsKeystore().buildMutualTlsContext() },
            localCertFingerprintProvider = { activeDeviceTlsKeystore().getLocalCertFingerprintHex() },
            onRemoteClipboardReceived = { clip ->
                activeClipboardQuickShareManager().onExternalTextClipboardReceived(clip, "Remote Host")
            }
        )
    }
    val fallbackDesktopPresentation by lazy { DesktopPresentationManager(application) }
    val fallbackDeviceTlsKeystore by lazy {
        DeviceTlsKeystore(
            context = application,
            localDeviceIdProvider = { uiState.value.localNode.deviceId }
        )
    }
    val fallbackOfflineMeshCoordinator by lazy {
        OfflineMeshCoordinator(
            context = application,
            scope = scope,
            localDeviceIdProvider = { uiState.value.localNode.deviceId },
            localDeviceNameProvider = { uiState.value.localNode.deviceName },
            sharedMeshSecretProvider = {
                fallbackQrPairingManager.getOrCreateSessionAuthToken().toByteArray(Charsets.UTF_8)
            },
            onSendViaBridgeTransports = { pkt -> activeRouter()?.sendPacket(pkt) == true },
            onIncomingVoiceClipReady = { adpcm -> activeWalkieTalkieController().playOfflineMeshVoiceClip(adpcm) }
        )
    }
    val fallbackNetworkTelemetrySampler by lazy { NetworkTelemetrySampler(scope = scope) }
    val fallbackDeviceChatHubStore by lazy {
        DeviceChatAndMediaHubStore(
            context = application,
            scope = scope,
            localDeviceIdProvider = { uiState.value.localNode.deviceId },
            localDeviceNameProvider = { uiState.value.localNode.deviceName },
            connectedPeerResolver = { peerId -> connectedPeers.value.firstOrNull { it.deviceId == peerId } },
            fileServerProvider = { activeFileServer() },
            onSendPacket = { pkt, targetId ->
                activeRouter()?.sendPacket(pkt, targetDeviceId = targetId, preferLowPowerBt = true) ?: false
            },
            onTriggerContinuousDiscoveryForOfflineTarget = onTriggerBackgroundReconnect
        )
    }

    fun activeRouter(): TransportRouter? = routerProvider() ?: HybridTransportService.activeRouter
    fun activeDeviceChatHubStore(): DeviceChatAndMediaHubStore = activeRouter()?.deviceChatHubStore ?: fallbackDeviceChatHubStore
    fun activeFileServer(): RemoteFileAndStreamServer = activeRouter()?.fileAndStreamServer ?: fallbackFileServer
    fun activeAudioEngine(): MultiSpeakerAudioEngine = activeRouter()?.audioEngine ?: fallbackAudioEngine
    fun activePersonalDataManager(): PersonalDataSyncManager = activeRouter()?.personalDataSyncManager ?: fallbackPersonalDataManager
    fun activeTelecomBridge(): CallerIdAndTelecomBridge = activeRouter()?.telecomBridge ?: fallbackTelecomBridge
    fun activePowerManager(): BackpackAndPowerManager = activeRouter()?.backpackManager ?: fallbackPowerManager
    fun activeHeadphoneController(): HeadphoneMultipointController = activeRouter()?.headphoneController ?: fallbackHeadphoneController
    fun activePowerTaskGateMonitor(): PowerTaskGateMonitor = activeRouter()?.powerTaskGateMonitor ?: fallbackPowerGateMonitor
    fun activeClipboardQuickShareManager(): InstantDropManager = activeRouter()?.clipboardAndQuickShareManager ?: fallbackClipboardQuickShareManager
    fun activeUniversalCastEngine(): UniversalCastEngine = activeRouter()?.universalCastEngine ?: fallbackUniversalCastEngine
    fun activeWalkieTalkieController(): WalkieTalkieController = activeRouter()?.walkieTalkieController ?: fallbackWalkieTalkieController
    fun activeAudioAccessoryCoordinator(): AudioAccessoryCoordinator = activeRouter()?.audioAccessoryCoordinator ?: fallbackAudioAccessoryCoordinator
    fun activeRemoteScreenHost(): RemoteScreenWebSocketServer = activeRouter()?.remoteScreenHost ?: fallbackRemoteScreenHost
    fun activeNativeRemoteViewer(): NativeRemoteViewerClient = activeRouter()?.nativeRemoteViewer ?: fallbackNativeRemoteViewer
    fun activeDesktopPresentation(): DesktopPresentationManager = activeRouter()?.desktopPresentationManager ?: fallbackDesktopPresentation
    fun activeDeviceTlsKeystore(): DeviceTlsKeystore = activeRouter()?.deviceTlsKeystore ?: fallbackDeviceTlsKeystore
    fun activeOfflineMeshCoordinator(): OfflineMeshCoordinator = activeRouter()?.offlineMeshCoordinator ?: fallbackOfflineMeshCoordinator
    fun activeVoiceAnnouncementEngine(): VoiceAnnouncementEngine = activeRouter()?.voiceAnnouncementEngine ?: fallbackVoiceAnnouncementEngine
    fun activeTempNearbyEngine(): TempNearbyBroadcastEngine = activeRouter()?.tempNearbyEngine ?: fallbackTempNearbyEngine

    fun launchFallbackCollectors(workspaceController: PerPeerWorkspaceController): Job = scope.launch {
        launch {
            combine(
                fallbackPersonalDataManager.state,
                fallbackFileServer.state,
                fallbackAudioEngine.state,
                fallbackTelecomBridge.state
            ) { p, f, a, c ->
                workspaceController.onFileServerStateUpdated(f)
                uiState.update { it.copy(personalData = p, fileExplorer = f, audioEngine = a, callBridge = c) }
            }.collect()
        }
        launch {
            combine(
                fallbackHeadphoneController.state,
                fallbackPowerManager.state
            ) { hp, pwr ->
                uiState.update { it.copy(headphoneHandoff = hp, backpackFirewall = pwr) }
            }.collect()
        }
        launch { fallbackPowerGateMonitor.state.collect { gate -> uiState.update { it.copy(powerTaskGate = gate) } } }
        launch { fallbackClipboardQuickShareManager.uiState.collect { clip -> uiState.update { it.copy(clipboardQuickShare = clip) } } }
        launch { fallbackUniversalCastEngine.uiState.collect { cast -> uiState.update { it.copy(universalCast = cast) } } }
        launch { fallbackWalkieTalkieController.uiState.collect { wt -> uiState.update { it.copy(walkieTalkie = wt) } } }
        launch { fallbackActivityLogStore.entries.collect { entries -> uiState.update { it.copy(activityLogEntries = entries) } } }
        launch { fallbackQrPairingManager.previewFrameBitmap.collect { bmp -> uiState.update { it.copy(qrPreviewFrameBitmap = bmp) } } }
        launch { fallbackQrPairingManager.lastScanStatus.collect { status -> uiState.update { it.copy(qrScanStatus = status) } } }
        launch { fallbackQrPairingManager.isScanningCamera.collect { scanning -> uiState.update { it.copy(isQrCameraScanning = scanning) } } }
        launch { fallbackDeviceChatHubStore.state.collect { hub -> uiState.update { it.copy(deviceChatHub = hub) } } }
        launch { fallbackNotificationFilterManager.mirroredNotifications.collect { notifs -> uiState.update { it.copy(mirroredNotifications = notifs) } } }
        launch { fallbackTempNearbyEngine.state.collect { temp -> uiState.update { it.copy(tempNearby = temp) } } }
    }

    fun launchRouterCollectors(
        router: TransportRouter,
        workspaceController: PerPeerWorkspaceController,
        dualPersonaController: DualPersonaDialerController,
        isLocalDefaultDialerOrSms: StateFlow<Boolean>,
        activeCommsSource: StateFlow<CommsSourceTarget>,
        onSetBackpackScopeOff: () -> Unit,
        onHandleIncomingPacket: (ControlPacket) -> Unit
    ): Job = scope.launch {
        launch {
            router.remoteActionCoordinator.pendingForegroundRequest.collect { req ->
                uiState.update { it.copy(pendingRemoteActionRequest = req) }
            }
        }
        launch {
            router.peers.collect { p ->
                connectedPeers.value = p
                if (p.isNotEmpty()) {
                    val primaryPeer = p.firstOrNull { it.deviceId == uiState.value.selectedWorkspacePeerId } ?: p.first()
                    if (!isLocalDefaultDialerOrSms.value && activeCommsSource.value is CommsSourceTarget.ThisDeviceLocalSim) {
                        dualPersonaController.selectRemotePeer(
                            primaryPeer.deviceId,
                            primaryPeer.customAliasName ?: primaryPeer.deviceName
                        )
                    }
                    uiState.update { state ->
                        val stillConnecting = state.isConnectingPeerId?.takeIf { target ->
                            p.none { it.deviceId == target || it.ipAddress == target }
                        }
                        state.copy(hasConnectedInSession = true, isConnectingPeerId = stillConnecting)
                    }
                } else if (uiState.value.backpackScopeMode != BackpackScopeMode.OFF) {
                    onSetBackpackScopeOff()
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
                val chatStore = activeDeviceChatHubStore()
                p.forEach { peer ->
                    workspaceController.onPeerTelemetryUpdated(
                        peer,
                        uiState.value.savedPeers.firstOrNull { it.deviceId == peer.deviceId }
                    )
                    chatStore.flushQueuedItemsForPeer(peer)
                }
            }
        }
        launch { router.connectingPeerId.collect { id -> uiState.update { it.copy(isConnectingPeerId = id) } } }
        launch { router.connectAttempt.collect { attempt -> uiState.update { it.copy(connectAttempt = attempt) } } }
        launch { router.discoveryHealth.collect { dh -> uiState.update { it.copy(discoveryHealth = dh) } } }
        launch { router.settingsStore.showAllDiscoveryRoles.collect { all -> uiState.update { it.copy(showAllDiscoveryRoles = all) } } }
        launch { router.settingsStore.defaultAccessPermissions.collect { perms -> uiState.update { it.copy(defaultAccessPermissions = perms) } } }
        launch { router.health.collect { h -> uiState.update { it.copy(transportHealth = h, isBridgeServiceActive = h.isStarted) } } }
        launch { router.packets.collect { pkt -> onHandleIncomingPacket(pkt) } }
        launch { router.personalDataSyncManager.state.collect { p -> uiState.update { it.copy(personalData = p) } } }
        launch {
            router.fileAndStreamServer.state.collect { f ->
                workspaceController.onFileServerStateUpdated(f)
                val savedPath = f.lastDownloadedFilePath
                if (!savedPath.isNullOrBlank() && savedPath != lastProcessedDownloadedFilePath) {
                    lastProcessedDownloadedFilePath = savedPath
                    launch(Dispatchers.IO) {
                        val savedFile = File(savedPath)
                        if (savedFile.exists()) {
                            activeDeviceChatHubStore().onFileSavedLocally(savedFile.name, savedFile)
                        }
                    }
                }
                uiState.update { it.copy(fileExplorer = f) }
            }
        }
        launch { router.audioEngine.state.collect { a -> uiState.update { it.copy(audioEngine = a) } } }
        launch { router.telecomBridge.state.collect { c -> uiState.update { it.copy(callBridge = c) } } }
        launch { router.headphoneController.state.collect { hp -> uiState.update { it.copy(headphoneHandoff = hp) } } }
        launch { router.backpackManager.state.collect { pwr -> uiState.update { it.copy(backpackFirewall = pwr) } } }
        launch { router.discoveredBtDevices.collect { bt -> uiState.update { it.copy(discoveredBtDevices = bt) } } }
        launch { router.discoveredLanPeers.collect { lan -> uiState.update { it.copy(discoveredLanPeers = lan) } } }
        launch { router.discoveredWifiDirectPeers.collect { p2p -> uiState.update { it.copy(discoveredWifiDirectPeers = p2p) } } }
        launch {
            router.qrPairingManager.activeGroupPayload.collect { qr ->
                if (qr != null) uiState.update { it.copy(localQrPairingPayload = qr) }
            }
        }
        launch { router.qrPairingManager.previewFrameBitmap.collect { bmp -> uiState.update { it.copy(qrPreviewFrameBitmap = bmp) } } }
        launch { router.qrPairingManager.lastScanStatus.collect { status -> uiState.update { it.copy(qrScanStatus = status) } } }
        launch { router.qrPairingManager.isScanningCamera.collect { scanning -> uiState.update { it.copy(isQrCameraScanning = scanning) } } }
        launch { router.qrPairingManager.isPreparingGroup.collect { prep -> uiState.update { it.copy(isQrGroupPreparing = prep) } } }
        launch { router.powerTaskGateMonitor.state.collect { gate -> uiState.update { it.copy(powerTaskGate = gate) } } }
        launch { router.clipboardAndQuickShareManager.uiState.collect { clip -> uiState.update { it.copy(clipboardQuickShare = clip) } } }
        launch { router.universalCastEngine.uiState.collect { cast -> uiState.update { it.copy(universalCast = cast) } } }
        launch { router.activityLogStore.entries.collect { entries -> uiState.update { it.copy(activityLogEntries = entries) } } }
        launch { router.walkieTalkieController.uiState.collect { wt -> uiState.update { it.copy(walkieTalkie = wt) } } }
        launch { router.tempNearbyEngine.state.collect { temp -> uiState.update { it.copy(tempNearby = temp) } } }
        launch { router.audioAccessoryCoordinator.uiState.collect { hub -> uiState.update { it.copy(audioAccessoryHub = hub) } } }
        launch { router.remoteScreenHost.state.collect { host -> uiState.update { it.copy(remoteScreenHost = host) } } }
        launch { router.nativeRemoteViewer.state.collect { viewer -> uiState.update { it.copy(remoteScreenViewer = viewer) } } }
        launch { router.desktopPresentationManager.state.collect { pres -> uiState.update { it.copy(desktopPresentation = pres) } } }
        launch { router.desktopPresentationManager.workspaceState.collect { ws -> uiState.update { it.copy(desktopWorkspace = ws) } } }
        launch { router.deviceTlsKeystore.state.collect { trust -> uiState.update { it.copy(securityTrust = trust) } } }
        launch { router.offlineMeshCoordinator.state.collect { mesh -> uiState.update { it.copy(offlineMesh = mesh) } } }
        launch { router.networkTelemetrySampler.state.collect { tel -> uiState.update { it.copy(networkTelemetry = tel) } } }
        launch {
            router.remoteAppCatalog.collect { apps ->
                uiState.update { cur ->
                    val remoteEntries = apps.map {
                        InstalledAppEntry(it.packageName, it.label.ifBlank { it.packageName }, isSystemApp = false)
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
                uiState.update { it.copy(isSpeakingVoiceAnnouncement = speaking, activeSpeakingSmsMessageId = msgId) }
            }.collect()
        }
        launch { router.deviceChatHubStore.state.collect { hub -> uiState.update { it.copy(deviceChatHub = hub) } } }
        launch {
            router.notificationFilterManager.mirroredNotifications.collect { notifs ->
                uiState.update { it.copy(mirroredNotifications = notifs) }
                val fallbackPeer = uiState.value.selectedWorkspacePeerId
                    ?: connectedPeers.value.firstOrNull()?.deviceId
                    ?: uiState.value.savedPeers.firstOrNull { it.isDefault }?.deviceId
                workspaceController.syncMirroredNotificationsFromRouter(notifs, fallbackPeer)
            }
        }
    }
}
