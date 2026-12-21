package com.omni.bridge

import android.content.Context
import com.omni.bridge.data.ActivityLogStore
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.transport.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Multi-Transport Router orchestrating:
 * - [HeartbeatAndSignalMonitor] (timed probe burst over Bluetooth RFCOMM + EMA smoothing).
 * - [WifiDirectQrPairingManager] (QR code dedicated to Wi-Fi Direct autonomous group + live Camera2 preview).
 * - [LanDiscoveryAndTcpTransport] (multi-peer TCP mesh + <1s shared Hotspot auto-link).
 * - Lazy [fileAndStreamServer] startup with [com.omni.bridge.files.OfflineFileTransferQueue] auto-drain.
 *
 * Delegated internally to focused coordinators:
 * [TransportSubsystemFactory], [TransportLifecycleAndDiscoveryHelper],
 * [TransportPacketDispatchAndWakeHelper], [TransportHealthAndPowerHelper],
 * [TransportPacketCoordinator], [TransportRadioEscalationHelper], and [TransportPairingAndQrCoordinator].
 */
class TransportRouter(
    private val context: Context
) {
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val settingsStore: BridgeSettingsStore = BridgeSettingsStore(context.applicationContext)
    val activityLogStore: ActivityLogStore = ActivityLogStore(context.applicationContext)
    val featureModuleRegistry: FeatureModuleRegistry = FeatureModuleRegistry()

    internal val healthAndPowerHelper = TransportHealthAndPowerHelper(context, this)
    private val subsystemFactory = TransportSubsystemFactory(context, this)
    private val lifecycleHelper = TransportLifecycleAndDiscoveryHelper(this)
    private val packetDispatchHelper = TransportPacketDispatchAndWakeHelper(context, this)

    val localDeviceId: String = healthAndPowerHelper.resolveLocalDeviceId()
    val localDeviceName: String
        get() = healthAndPowerHelper.resolveLocalDeviceName()

    val signalMonitor: HeartbeatAndSignalMonitor = HeartbeatAndSignalMonitor(context.applicationContext)
    val hardwareTelemetryProvider: RealHardwareTelemetryProvider = RealHardwareTelemetryProvider(context.applicationContext)
    val internetProxyServer: com.omni.bridge.network.InternetShareProxyServer by lazy {
        com.omni.bridge.network.InternetShareProxyServer(
            context = context.applicationContext,
            authorizedClientIpValidator = { rawIp ->
                val norm = com.omni.bridge.transport.CanonicalPeerResolver.normalizeClientIp(rawIp)
                norm == "127.0.0.1" || norm == "::1" ||
                    lanTransport.connectedRemoteIps().any {
                        com.omni.bridge.transport.CanonicalPeerResolver.normalizeClientIp(it) == norm
                    } ||
                    settingsStore.savedPeers.value.any {
                        !it.lastIp.isNullOrBlank() &&
                            com.omni.bridge.transport.CanonicalPeerResolver.normalizeClientIp(it.lastIp) == norm
                    }
            },
            requiredAuthToken = qrPairingManager.getOrCreateSessionAuthToken()
        )
    }
    val notificationFilterManager: AppNotificationFilterManager =
        AppNotificationFilterManager(context.applicationContext, settingsStore)
    val powerTaskGateMonitor: com.omni.bridge.power.PowerTaskGateMonitor =
        com.omni.bridge.power.PowerTaskGateMonitor(context.applicationContext)

    val radioLeaseManager: CollaborativeRadioLeaseManager by lazy { subsystemFactory.createRadioLeaseManager() }
    val remoteActionCoordinator: RemoteActionCoordinator by lazy { subsystemFactory.createRemoteActionCoordinator() }
    val clipboardAndQuickShareManager: com.omni.bridge.clipboard.InstantDropManager by lazy { subsystemFactory.createClipboardAndQuickShareManager() }
    val universalCastEngine: com.omni.bridge.cast.UniversalCastEngine by lazy { subsystemFactory.createUniversalCastEngine() }
    val deviceTlsKeystore: com.omni.bridge.security.DeviceTlsKeystore by lazy { subsystemFactory.createDeviceTlsKeystore() }
    val offlineMeshCoordinator: com.omni.bridge.mesh.OfflineMeshCoordinator by lazy { subsystemFactory.createOfflineMeshCoordinator() }
    val networkTelemetrySampler: NetworkTelemetrySampler by lazy { NetworkTelemetrySampler(scope = scope) }
    val remoteScreenHost: com.omni.bridge.remote.RemoteScreenWebSocketServer by lazy { subsystemFactory.createRemoteScreenHost() }
    val nativeRemoteViewer: com.omni.bridge.remote.NativeRemoteViewerClient by lazy { subsystemFactory.createNativeRemoteViewer() }
    val desktopPresentationManager: com.omni.bridge.desktop.DesktopPresentationManager by lazy {
        com.omni.bridge.desktop.DesktopPresentationManager(context.applicationContext)
    }
    val walkieTalkieController: com.omni.bridge.audio.WalkieTalkieController by lazy { subsystemFactory.createWalkieTalkieController() }

    @Volatile
    private var activeGroupId: String? = null

    @Volatile
    private var activeGroupRootKey: ByteArray? = null

    fun setActiveGroupMeshKey(groupId: String?, groupRootKey: ByteArray?) {
        activeGroupId = groupId?.takeIf { it.isNotBlank() }
        activeGroupRootKey = groupRootKey?.takeIf { it.isNotEmpty() }?.copyOf()
        offlineMeshCoordinator.setActiveGroupMeshKey(activeGroupId, activeGroupRootKey)
    }

    internal fun resolveActiveGroupMeshKeyInternal(): ByteArray {
        val gId = activeGroupId
        val rootKey = activeGroupRootKey
        if (!gId.isNullOrBlank() && rootKey != null && rootKey.isNotEmpty()) {
            return com.omni.bridge.mesh.OfflineMeshCoordinator.deriveGroupMeshChannelKey(rootKey, gId)
        }
        return com.omni.bridge.mesh.OfflineMeshCoordinator.PUBLIC_OFFLINE_MESH_CHANNEL_KEY
    }

    internal val txPacketCounter = AtomicLong(0L)
    internal val rxPacketCounter = AtomicLong(0L)
    internal val peerMap = ConcurrentHashMap<String, PeerDeviceState>()

    @Volatile
    internal var isDestroyed: Boolean = false

    @Volatile
    internal var isScanningActive: Boolean = false

    @Volatile
    internal var isBackpackMode: Boolean = false

    @Volatile
    internal var activePendingPairing: PendingPairingSession? = null

    @Volatile
    internal var pendingQrBtTargetDeviceId: String? = null

    @Volatile
    internal var pendingQrBtTargetName: String? = null

    @Volatile
    internal var pendingQrBtTargetPsm: Int = 0

    @Volatile
    internal var pendingQrBtRequiresClassic: Boolean = false

    internal var pendingQrBtTimeoutJob: Job? = null

    private val _peers = MutableStateFlow<List<PeerDeviceState>>(emptyList())
    val peers: StateFlow<List<PeerDeviceState>> = _peers.asStateFlow()

    val discoveryArbiter: UnifiedDiscoveryArbiter = UnifiedDiscoveryArbiter()
    val canonicalPeerResolver: CanonicalPeerResolver = CanonicalPeerResolver()

    internal val _connectingPeerId = MutableStateFlow<String?>(null)
    val connectingPeerId: StateFlow<String?> = _connectingPeerId.asStateFlow()

    internal val _connectAttempt = MutableStateFlow<ConnectAttemptState?>(null)
    val connectAttempt: StateFlow<ConnectAttemptState?> = _connectAttempt.asStateFlow()

    val discoveryHealth: StateFlow<DiscoveryHealthStatus> = discoveryArbiter.health

    private val _packets = MutableSharedFlow<ControlPacket>(replay = 0, extraBufferCapacity = 64)
    val packets: SharedFlow<ControlPacket> = _packets.asSharedFlow()

    private val _audioStreams = MutableSharedFlow<Triple<String, InputStream, OutputStream>>(replay = 0, extraBufferCapacity = 8)
    val audioStreams: SharedFlow<Triple<String, InputStream, OutputStream>> = _audioStreams.asSharedFlow()

    private val _incomingPongs = MutableSharedFlow<Pair<String, ControlPacket.ClockPingPong>>(replay = 0, extraBufferCapacity = 64)
    val incomingPongs: SharedFlow<Pair<String, ControlPacket.ClockPingPong>> = _incomingPongs.asSharedFlow()

    private val _remoteAppCatalog = MutableStateFlow<List<RemoteAppEntry>>(emptyList())
    val remoteAppCatalog: StateFlow<List<RemoteAppEntry>> = _remoteAppCatalog.asStateFlow()

    private val _localL2capPsm = MutableStateFlow(0)
    val localL2capPsm: StateFlow<Int> = _localL2capPsm.asStateFlow()

    private val _negotiatedProfiles = MutableStateFlow<Map<String, NegotiatedSessionProfile>>(emptyMap())
    val negotiatedProfiles: StateFlow<Map<String, NegotiatedSessionProfile>> = _negotiatedProfiles.asStateFlow()

    internal val _health = MutableStateFlow(TransportHealthState(localDeviceId = localDeviceId))
    val health: StateFlow<TransportHealthState> = _health.asStateFlow()

    internal val activeBtAudioStreams = ConcurrentHashMap<String, Pair<InputStream, OutputStream>>()
    internal val dormantStoppedPeers = ConcurrentHashMap.newKeySet<String>()
    private val forgottenPeers = ConcurrentHashMap.newKeySet<String>()
    internal val authenticatedPeers = ConcurrentHashMap.newKeySet<String>()
    internal val manualBluetoothPinnedPeers = ConcurrentHashMap<String, Long>()
    internal val pendingOutboundPairIntents = ConcurrentHashMap<String, OutboundPairIntent>()
    internal val pendingQrPeerRecords = ConcurrentHashMap<String, SavedPeerRecord>()

    internal val packetCoordinator = TransportPacketCoordinator(context, this, peerMap)
    private val radioEscalationHelper = TransportRadioEscalationHelper(this)
    private val pairingAndQrCoordinator = TransportPairingAndQrCoordinator(this)

    val bleRoleBeaconManager: BleRoleBeaconAndHandoverManager = subsystemFactory.createBleRoleBeaconManager()
    val hotspotWakeController: HotspotWakeController = subsystemFactory.createHotspotWakeController()
    internal val lanTransport: LanDiscoveryAndTcpTransport = subsystemFactory.createLanTransport()
    internal val wifiDirectTransport: WifiDirectTransport = subsystemFactory.createWifiDirectTransport()
    val qrPairingManager: WifiDirectQrPairingManager = WifiDirectQrPairingManager(
        context = context.applicationContext,
        wifiDirectTransport = wifiDirectTransport,
        discoveryArbiter = discoveryArbiter,
        deviceTlsKeystore = deviceTlsKeystore
    )
    val bluetoothTransport: BluetoothRfcommTransport = subsystemFactory.createBluetoothTransport()

    val discoveredBtDevices: StateFlow<List<DiscoveredBtDevice>> = bluetoothTransport.discoveredDevices
    val discoveredLanPeers: StateFlow<List<DiscoveredLanPeer>> = lanTransport.discoveredLanPeers
    val discoveredWifiDirectPeers: StateFlow<List<WifiDirectPeerInfo>> = wifiDirectTransport.discoveredBridgePeers
    val wifiDirectDnsSdRoles: StateFlow<Map<String, TopologyMode>> = wifiDirectTransport.dnsSdRolesByAddress

    val idlePowerController: IdlePowerStateController by lazy { subsystemFactory.createIdlePowerController() }
    val watchdogHealer: TransportWatchdogHealer by lazy { subsystemFactory.createWatchdogHealer() }
    val hotspotCoordinator: HotspotConnectionCoordinator by lazy { subsystemFactory.createHotspotCoordinator() }
    val audioEngine: MultiSpeakerAudioEngine by lazy {
        MultiSpeakerAudioEngine(context = context, localDeviceId = localDeviceId, routerProvider = { this })
    }
    val tempNearbyEngine: TempNearbyBroadcastEngine by lazy { subsystemFactory.createTempNearbyEngine() }
    val headphoneController: HeadphoneMultipointController by lazy { subsystemFactory.createHeadphoneController() }
    val audioAccessoryCoordinator: com.omni.bridge.audioaccessory.AudioAccessoryCoordinator by lazy {
        com.omni.bridge.audioaccessory.AudioAccessoryCoordinator(
            context = context.applicationContext,
            scope = scope,
            settingsStore = settingsStore,
            headphoneControllerProvider = { headphoneController }
        )
    }
    val voiceAnnouncementEngine: com.omni.bridge.audio.VoiceAnnouncementEngine by lazy {
        com.omni.bridge.audio.VoiceAnnouncementEngine(context.applicationContext)
    }
    val personalDataSyncManager: PersonalDataSyncManager by lazy { subsystemFactory.createPersonalDataSyncManager() }
    val telecomBridge: CallerIdAndTelecomBridge by lazy { subsystemFactory.createTelecomBridge() }
    val fileAndStreamServer: RemoteFileAndStreamServer by lazy { subsystemFactory.createFileAndStreamServer() }
    val deviceChatHubStore: com.omni.bridge.data.DeviceChatAndMediaHubStore by lazy { subsystemFactory.createDeviceChatHubStore() }
    val backpackManager: BackpackAndPowerManager = subsystemFactory.createBackpackManager()

    // -------------------------------------------------------------------------
    // Lifecycle, Discovery, and Peer Connection Management
    // -------------------------------------------------------------------------

    fun start(hubMode: Boolean = settingsStore.resolveIsHubRole(), backpackMode: Boolean = false) =
        lifecycleHelper.start(hubMode, backpackMode)

    fun stop() = lifecycleHelper.stop()

    fun destroy() = lifecycleHelper.destroy()

    fun ensureFileServerStarted() {
        fileAndStreamServer.startServer(lanTransport.getPrimaryLocalIpv4())
        clipboardAndQuickShareManager.refreshAuthenticatedWebDropUrl()
    }

    fun setLanHttpPortalEnabled(enabled: Boolean) {
        settingsStore.setLanHttpPortalEnabled(enabled)
        fileAndStreamServer.setLanHttpPortalEnabled(enabled)
        if (enabled && !fileAndStreamServer.state.value.isServerRunning) {
            fileAndStreamServer.startServer(lanTransport.getPrimaryLocalIpv4())
        }
        clipboardAndQuickShareManager.refreshAuthenticatedWebDropUrl()
    }

    fun setRole(hubMode: Boolean) = lifecycleHelper.setRole(hubMode)

    fun connectLanPeer(peer: DiscoveredLanPeer) = lifecycleHelper.connectLanPeer(peer)

    fun connectSavedPeerByIp(peerId: String, ipAddress: String) = lifecycleHelper.connectSavedPeerByIp(peerId, ipAddress)

    fun reconnectSavedBluetoothPeers() = lifecycleHelper.reconnectSavedBluetoothPeers()

    fun requestHighBandwidthLink(targetPeerId: String? = null) = lifecycleHelper.requestHighBandwidthLink(targetPeerId)

    fun triggerBluetoothReconnect() = lifecycleHelper.triggerBluetoothReconnect()

    fun startBtDiscoveryScan(forceActiveClassicInquiry: Boolean = false): Boolean =
        lifecycleHelper.startBtDiscoveryScan(forceActiveClassicInquiry)

    fun startWifiDiscoveryScan(): Boolean = lifecycleHelper.startWifiDiscoveryScan()

    fun refreshNearbyDevices(mode: QrTransportMode? = null): Boolean =
        lifecycleHelper.refreshNearbyDevices(mode)

    fun cancelActiveConnectAttempt() = lifecycleHelper.cancelActiveConnectAttempt()

    fun dismissConnectAttemptBanner() {
        val current = _connectAttempt.value
        if (current != null && !current.isActive) {
            _connectAttempt.value = null
        }
    }

    fun setPeerAccessPermissions(deviceId: String, permissions: PeerAccessPermissions) {
        if (deviceId.isBlank()) return
        settingsStore.updatePeerAccessPermissions(deviceId, permissions)
        peerMap.computeIfPresent(deviceId) { _, existing ->
            existing.copy(accessPermissions = permissions)
        }
        publishPeersInternal()
        if (lanTransport.hasPeer(deviceId) || bluetoothTransport.hasPeer(deviceId)) {
            sendPacket(
                ControlPacket.HeartbeatPacket(
                    state = getLocalPeerSnapshot().copy(accessPermissions = permissions),
                    sentAtEpochMs = System.currentTimeMillis()
                ),
                targetDeviceId = deviceId
            )
        }
    }

    fun setShowAllDiscoveryRoles(enabled: Boolean) {
        settingsStore.setShowAllDiscoveryRoles(enabled)
        val filterRole = settingsStore.resolveDiscoveryRoleFilter()
        if (lanTransport.isRunning) {
            lanTransport.updateRoleFilter(_health.value.isHubRole, filterRole)
        }
    }

    fun isPermissionAllowedForPeer(peerId: String?, permission: PeerAccessPermission): Boolean =
        settingsStore.isPermissionAllowedForPeer(peerId, permission)

    internal fun setConnectAttemptStage(
        targetKey: String,
        stage: ConnectAttemptStage,
        detail: String,
        errorReason: String? = null,
        sessionKind: ConnectSessionKind = ConnectSessionKind.PERMANENT_PAIR,
        targetName: String = targetKey,
        transportLabel: String = ""
    ) {
        val now = System.currentTimeMillis()
        val current = _connectAttempt.value
        val sameAttempt = current != null && current.peerKey.equals(targetKey, ignoreCase = true) && current.isActive
        val mappedTransport = when {
            transportLabel.contains("Direct", ignoreCase = true) -> TransportType.WIFI_DIRECT
            transportLabel.contains("Hotspot", ignoreCase = true) -> TransportType.HOTSPOT_AP
            transportLabel.contains("BLE", ignoreCase = true) -> TransportType.BLE_GATT
            transportLabel.contains("Bluetooth", ignoreCase = true) || transportLabel.contains("BT", ignoreCase = true) -> TransportType.BLUETOOTH_RFCOMM
            transportLabel.contains("Wi-Fi", ignoreCase = true) || transportLabel.contains("LAN", ignoreCase = true) -> TransportType.LAN_MDNS
            sameAttempt -> current?.transport ?: TransportType.NONE
            else -> TransportType.NONE
        }
        if (targetName.isNotBlank() || targetKey.isNotBlank()) {
            com.omni.bridge.diagnostics.BugReportRedactor.registerSensitiveTerms(
                listOf(targetKey, targetName)
            )
        }
        val effectiveSessionKind = if (sameAttempt && current != null && sessionKind == ConnectSessionKind.PERMANENT_PAIR) {
            current.sessionKind
        } else {
            sessionKind
        }
        if (stage == ConnectAttemptStage.CONNECTED ||
            stage == ConnectAttemptStage.FAILED ||
            stage == ConnectAttemptStage.CANCELLED
        ) {
            val isPairing = effectiveSessionKind == ConnectSessionKind.PERMANENT_PAIR
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = when (stage) {
                    ConnectAttemptStage.FAILED -> com.omni.bridge.diagnostics.BugReportLevel.WARNING
                    else -> com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND
                },
                category = if (isPairing) {
                    com.omni.bridge.diagnostics.BugReportCategory.PAIRING
                } else {
                    com.omni.bridge.diagnostics.BugReportCategory.CONNECTION
                },
                feature = "TransportRouter",
                summary = "Connect ${stage.name} via ${mappedTransport.name}",
                detail = listOfNotNull(
                    detail.takeIf { it.isNotBlank() },
                    errorReason?.takeIf { it.isNotBlank() }?.let { "reason=$it" }
                ).joinToString(" | ")
            )
        }
        val startedAt = if (sameAttempt && current != null) current.startedAtMs else now
        _connectAttempt.value = ConnectAttemptState(
            peerKey = targetKey,
            peerName = targetName.ifBlank { current?.peerName ?: targetKey },
            transport = mappedTransport,
            sessionKind = effectiveSessionKind,
            stage = stage,
            detail = detail,
            errorReason = errorReason,
            startedAtMs = startedAt,
            stageStartedAtMs = now
        )
    }

    fun stopBtDiscoveryScan() = lifecycleHelper.stopBtDiscoveryScan()

    fun connectBtDevice(macAddress: String, l2capPsmOverride: Int = 0) =
        lifecycleHelper.connectBtDevice(macAddress, l2capPsmOverride)

    fun disconnectBtDevice(macAddress: String) = lifecycleHelper.disconnectBtDevice(macAddress)

    fun setBluetoothEnabledWhileOnHotspot(enabled: Boolean, peerId: String? = null) =
        lifecycleHelper.setBluetoothEnabledWhileOnHotspot(enabled, peerId)

    fun disconnectPeerKeepSaved(peerId: String) = lifecycleHelper.disconnectPeerKeepSaved(peerId)

    fun forgetPeerPermanently(
        peerId: String,
        notifyRemotePeer: Boolean = true,
        onPeerWiped: (() -> Unit)? = null
    ) = lifecycleHelper.forgetPeerPermanently(peerId, notifyRemotePeer, onPeerWiped)

    fun connectToWifiP2pPeer(
        deviceAddress: String,
        groupOwnerIntent: Int = if (_health.value.isHubRole) WifiDirectTransport.HUB_GROUP_OWNER_INTENT
        else WifiDirectTransport.COMPANION_GROUP_OWNER_INTENT
    ) = lifecycleHelper.connectToWifiP2pPeer(deviceAddress, groupOwnerIntent)

    fun initiateWifiDirectPairing(peer: WifiDirectPeerInfo) = lifecycleHelper.initiateWifiDirectPairing(peer)

    fun setBackpackMode(enabled: Boolean) {
        backpackManager.setBackpackMode(enabled, broadcastToPeers = true)
        refreshHealthInternal(if (enabled) "Backpack Mode armed" else "Backpack Mode disarmed")
    }

    // -------------------------------------------------------------------------
    // Dynamic Feature Modules
    // -------------------------------------------------------------------------

    fun registerFeatureModule(module: BridgeFeatureModule): BridgeFeatureModule? {
        val previous = featureModuleRegistry.register(module)
        if (_health.value.isStarted) {
            scope.launch(Dispatchers.IO) {
                previous?.onStop()
                if (module.isEnabled) module.onStart()
            }
        }
        return previous
    }

    fun unregisterFeatureModule(moduleId: String): BridgeFeatureModule? {
        val removed = featureModuleRegistry.unregister(moduleId)
        if (removed != null && _health.value.isStarted) {
            scope.launch(Dispatchers.IO) { removed.onStop() }
        }
        return removed
    }

    fun setFeatureModuleEnabled(moduleId: String, enabled: Boolean): Boolean {
        val updated = featureModuleRegistry.setModuleEnabled(moduleId, enabled)
        if (updated && _health.value.isStarted) {
            val module = featureModuleRegistry.get(moduleId)
            if (module != null) {
                scope.launch(Dispatchers.IO) { if (enabled) module.onStart() else module.onStop() }
            }
        }
        return updated
    }

    fun applyFeatureModuleToggles(toggles: Map<String, Boolean>) {
        featureModuleRegistry.applyModuleToggles(toggles)
        if (_health.value.isStarted) {
            scope.launch(Dispatchers.IO) {
                for ((moduleId, enabled) in toggles) {
                    val module = featureModuleRegistry.get(moduleId) ?: continue
                    if (enabled) module.onStart() else module.onStop()
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Packet Dispatch, Wake Queue, Audio Frames, Notifications & Remote Apps
    // -------------------------------------------------------------------------

    fun getActiveBtAudioStreams(): Map<String, Pair<InputStream, OutputStream>> = activeBtAudioStreams.toMap()

    fun sendBtAudioFrame(framedPayload: ByteArray, allowedPeerIds: Set<String>? = null): Boolean =
        packetDispatchHelper.sendBtAudioFrame(framedPayload, allowedPeerIds)

    fun wakeAndReconnectDefaultPeer(preferredPeerId: String? = null): Boolean =
        packetDispatchHelper.wakeAndReconnectDefaultPeer(preferredPeerId)

    fun sendHeartbeatPulseNow(preferredPeerId: String? = null): Boolean =
        packetDispatchHelper.sendHeartbeatPulseNow(preferredPeerId)

    fun flushPendingWakeCommands(connectedPeerId: String? = null) =
        packetDispatchHelper.flushPendingWakeCommands(connectedPeerId)

    fun pendingWakeCommandCountForTest(): Int = packetDispatchHelper.pendingWakeCommandCount()

    internal fun dormantStoppedPeersForTest(): Set<String> = dormantStoppedPeers.toSet()

    internal fun sendPacketDirectInternal(packet: ControlPacket, targetDeviceId: String? = null, preferLowPowerBt: Boolean = false): Boolean =
        packetDispatchHelper.sendPacketDirectInternal(packet, targetDeviceId, preferLowPowerBt)

    fun sendPacket(packet: ControlPacket, targetDeviceId: String? = null, preferLowPowerBt: Boolean = false): Boolean =
        packetDispatchHelper.sendPacket(packet, targetDeviceId, preferLowPowerBt)

    fun isExpressPriorityPacket(packet: ControlPacket): Boolean = packetDispatchHelper.isExpressPriorityPacket(packet)

    internal fun triggerAutoPersonalDataSyncOnConnect(peerId: String) =
        packetDispatchHelper.triggerAutoPersonalDataSyncOnConnect(peerId)

    internal fun replayActiveNotificationsToPeer(peerId: String) =
        packetDispatchHelper.replayActiveNotificationsToPeer(peerId)

    fun requestInstantNotificationSync(targetPeerId: String? = null) =
        packetDispatchHelper.requestInstantNotificationSync(targetPeerId)

    fun sendNotificationAction(
        notifKey: String,
        dismiss: Boolean = false,
        replyText: String? = null,
        targetDeviceId: String? = null,
        actionLabel: String? = null
    ): Boolean = packetDispatchHelper.sendNotificationAction(notifKey, dismiss, replyText, targetDeviceId, actionLabel)

    fun requestRemoteHotspotOverBt(
        targetPeerKey: String? = null,
        enableHotspot: Boolean = true,
        preferredBand: HotspotBand = HotspotBand.BAND_5GHZ
    ): Boolean = packetDispatchHelper.requestRemoteHotspotOverBt(targetPeerKey, enableHotspot, preferredBand)

    fun queryLocalLaunchableApps(): List<RemoteAppEntry> = packetDispatchHelper.queryLocalLaunchableApps()

    internal fun handleRemoteAppCatalogRequest(peerKey: String) = packetDispatchHelper.handleRemoteAppCatalogRequest(peerKey)

    internal fun onRemoteAppCatalogReceived(apps: List<RemoteAppEntry>) {
        if (apps.isNotEmpty()) _remoteAppCatalog.value = apps
    }

    internal fun handleLaunchRemoteAppCommand(cmd: ControlPacket.LaunchRemoteAppCommand) =
        packetDispatchHelper.handleLaunchRemoteAppCommand(cmd)

    fun requestRemoteAppCatalog(targetPeerId: String? = null): Boolean =
        packetDispatchHelper.requestRemoteAppCatalog(targetPeerId)

    fun launchRemoteAppOnPeer(app: RemoteAppEntry, targetPeerId: String? = null): Boolean =
        packetDispatchHelper.launchRemoteAppOnPeer(app, targetPeerId)

    internal fun handleRemotePermissionRequest(peerKey: String, packet: ControlPacket.RemotePermissionRequestPacket) {
        healthAndPowerHelper.invalidateCapabilitiesCache()
        sendHeartbeatPulseNow(peerKey)
        refreshHealthInternal("${packet.requesterName.ifBlank { "Companion" }} requested ${packet.permissionScope} access on this device")
    }

    fun handleIncomingSystemAlert(peerKey: String, alert: ControlPacket.SystemAlertPacket) {
        val note = "Alert from ${alert.deviceId}: ${alert.title} - ${alert.message}"
        _health.value = _health.value.copy(lastWatchdogNote = note)
    }

    // -------------------------------------------------------------------------
    // Radio Escalation, Hotspot & QR Pairing Delegations
    // -------------------------------------------------------------------------

    fun escalateToWifiDirect() = radioEscalationHelper.escalateToWifiDirect()

    internal fun isSameIpv4Subnet(ipA: String?, ipB: String?): Boolean = radioEscalationHelper.isSameIpv4Subnet(ipA, ipB)

    fun switchPeerToWifi(peerId: String? = null, preferWifiDirect: Boolean = false, reason: String = "manual"): Boolean =
        radioEscalationHelper.switchPeerToWifi(peerId, preferWifiDirect, reason)

    fun switchPeerToBluetooth(peerId: String? = null, reason: String = "manual"): Boolean =
        radioEscalationHelper.switchPeerToBluetooth(peerId, reason)

    internal fun handleIncomingTransportSwitchCommand(peerKey: String, btAddress: String?, cmd: ControlPacket.TransportSwitchCommand) =
        radioEscalationHelper.handleIncomingTransportSwitchCommand(peerKey, btAddress, cmd)

    fun autoBootstrapWifiDirectOverBt(peerId: String, remoteRequestedSwitch: Boolean = false) =
        radioEscalationHelper.autoBootstrapWifiDirectOverBt(peerId, remoteRequestedSwitch)

    internal fun handleIncomingP2pGroupCredential(peerKey: String, btAddress: String?, packet: ControlPacket.P2pGroupCredentialPacket) =
        radioEscalationHelper.handleIncomingP2pGroupCredential(peerKey, btAddress, packet)

    fun initiateStandaloneWifiDirectConnect(): Boolean = radioEscalationHelper.initiateStandaloneWifiDirectConnect()

    fun escalateToSystemHotspot(preferredBand: HotspotBand = HotspotBand.BAND_5GHZ, targetPeerKey: String? = null) =
        hotspotCoordinator.escalateToSystemHotspot(preferredBand = preferredBand, targetPeerKey = targetPeerKey)

    fun requestHotspotPasswordFromHost(targetPeerId: String? = null): Boolean {
        val packet = ControlPacket.HotspotPasswordRequestPacket(localDeviceId, localDeviceName)
        val sent = sendPacket(packet, targetDeviceId = targetPeerId, preferLowPowerBt = true)
        refreshHealthInternal(if (sent) "Requested Hotspot password from Host over Bluetooth..." else "Unable to send Hotspot password request")
        return sent
    }

    internal fun joinHostHotspotAndConnectTcpInternal(
        ssid: String,
        passphrase: String,
        targetIp: String?,
        preferredBand: HotspotBand,
        expectedPeerId: String?
    ) = hotspotCoordinator.joinHostHotspotAndConnectTcp(ssid, passphrase, targetIp, preferredBand, expectedPeerId)

    internal fun connectTcpOverJoinedHotspotInternal(
        boundTargetIp: String?,
        fallbackTargetIp: String?,
        ssid: String,
        preferredBand: HotspotBand,
        expectedPeerId: String?
    ) = hotspotCoordinator.connectTcpOverJoinedHotspot(boundTargetIp, fallbackTargetIp, ssid, preferredBand, expectedPeerId)

    fun buildLocalQrPairingPayload(mode: QrTransportMode = QrTransportMode.WIFI): ControlPacket.QrPairingPayload =
        pairingAndQrCoordinator.buildLocalQrPairingPayload(mode)

    fun prepareBluetoothQrHost() = pairingAndQrCoordinator.prepareBluetoothQrHost()

    fun prepareWifiDirectQrGroup(onUpdated: (ControlPacket.QrPairingPayload) -> Unit = {}) =
        pairingAndQrCoordinator.prepareWifiDirectQrGroup(onUpdated)

    fun connectFromQrPayload(payload: ControlPacket.QrPairingPayload) =
        pairingAndQrCoordinator.connectFromQrPayload(payload)

    internal data class OutboundPairIntent(
        val sessionId: String,
        val peerDeviceId: String,
        val peerDeviceName: String,
        val peerRole: TopologyMode,
        val transport: TransportType,
        val initiatorNonce: String,
        val btMac: String,
        val ipAddress: String?,
        val savedTokenHmac: String,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    internal fun clearConnectingPeerIfMatches(vararg candidates: String?) =
        pairingAndQrCoordinator.clearConnectingPeerIfMatches(*candidates)

    internal fun scheduleConnectingPeerWatchdogInternal(targetKey: String, timeoutMs: Long = 25_000L) =
        pairingAndQrCoordinator.scheduleConnectingPeerWatchdog(targetKey, timeoutMs)

    internal fun removePendingOutboundPairIntentInternal(peerId: String?, btMac: String?, ipAddress: String?) =
        pairingAndQrCoordinator.removePendingOutboundPairIntent(peerId, btMac, ipAddress)

    internal fun computeSavedTokenHmacHexInternal(token: String, sessionId: String, initiatorNonce: String, initiatorDeviceId: String): String =
        pairingAndQrCoordinator.computeSavedTokenHmacHex(token, sessionId, initiatorNonce, initiatorDeviceId)

    internal fun dispatchPairRequestOnLiveSocket(canonicalId: String, btAddress: String?, transport: TransportType): Boolean =
        pairingAndQrCoordinator.dispatchPairRequestOnLiveSocket(canonicalId, btAddress, transport)

    fun initiatePairingWithPeer(
        peerDeviceId: String,
        peerDeviceName: String,
        peerRole: TopologyMode,
        transport: TransportType,
        btMac: String = "",
        ipAddress: String? = null
    ) = pairingAndQrCoordinator.initiatePairingWithPeer(peerDeviceId, peerDeviceName, peerRole, transport, btMac, ipAddress)

    fun acceptIncomingPairing() = pairingAndQrCoordinator.acceptIncomingPairing()

    fun declineIncomingPairing() = pairingAndQrCoordinator.declineIncomingPairing()

    internal fun hasActivePairingForPeer(canonicalId: String): Boolean =
        pairingAndQrCoordinator.hasActivePairingForPeer(canonicalId)

    internal fun handleIncomingPairRequestInternal(
        peerKey: String,
        btAddress: String?,
        transport: TransportType,
        packet: ControlPacket.PairRequestPacket
    ) = pairingAndQrCoordinator.handleIncomingPairRequestInternal(peerKey, btAddress, transport, packet)

    internal fun handleIncomingPairChallengeResponseInternal(
        peerKey: String,
        btAddress: String?,
        transport: TransportType,
        packet: ControlPacket.PairChallengeResponsePacket
    ) = pairingAndQrCoordinator.handleIncomingPairChallengeResponseInternal(peerKey, btAddress, transport, packet)

    internal fun handleIncomingPairConfirmInternal(
        peerKey: String,
        btAddress: String?,
        transport: TransportType,
        packet: ControlPacket.PairConfirmPacket
    ) = pairingAndQrCoordinator.handleIncomingPairConfirmInternal(peerKey, btAddress, transport, packet)

    // -------------------------------------------------------------------------
    // Health, Identity, Peer Sets, and Internal Bridge Hooks
    // -------------------------------------------------------------------------

    fun getLocalPeerSnapshot(): PeerDeviceState = healthAndPowerHelper.getLocalPeerSnapshot()

    fun stepDownWifiRadiosForEco(reason: String) = healthAndPowerHelper.stepDownWifiRadiosForEco(reason)

    fun reemitCapabilityMatrixToAuthenticatedPeers() = healthAndPowerHelper.reemitCapabilityMatrixToAuthenticatedPeers()

    internal fun refreshHealthInternal(note: String? = null) = healthAndPowerHelper.refreshHealthInternal(note)

    internal fun buildLocalHandshakePacketInternal(): ControlPacket.HandshakeHelloPacket =
        healthAndPowerHelper.buildLocalHandshakePacket()

    internal fun evaluatePowerAndReemitCapabilitiesInternal() =
        healthAndPowerHelper.evaluatePowerAndReemitCapabilities()

    internal fun processIncomingPacketForTest(
        peerKey: String,
        btAddress: String? = null,
        fallbackName: String? = null,
        rawPacket: ControlPacket,
        transport: TransportType
    ) = packetDispatchHelper.handleIncomingPacket(peerKey, btAddress, fallbackName, rawPacket, transport)

    internal fun handleIncomingPacketInternal(
        peerKey: String,
        btAddress: String?,
        fallbackName: String?,
        rawPacket: ControlPacket,
        transport: TransportType
    ) = packetDispatchHelper.handleIncomingPacket(peerKey, btAddress, fallbackName, rawPacket, transport)

    internal fun handleTransportDropInternal(peerId: String, droppedTransport: TransportType) =
        lifecycleHelper.handleTransportDrop(peerId, droppedTransport)

    internal fun pruneStalePeersInternal() = lifecycleHelper.pruneStalePeers()

    internal fun publishPeersInternal() {
        _peers.value = peerMap.values
            .filter { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED || it.isSavedPeer }
            .sortedWith(compareByDescending<PeerDeviceState> { it.isSavedPeer }.thenBy { it.customAliasName ?: it.deviceName })
    }

    internal fun emitPacketInternal(packet: ControlPacket) {
        _packets.tryEmit(packet)
    }

    internal fun emitIncomingPongInternal(pair: Pair<String, ControlPacket.ClockPingPong>) {
        _incomingPongs.tryEmit(pair)
    }

    internal fun onBtAudioStreamConnectedInternal(peerKey: String, input: InputStream, output: OutputStream) {
        activeBtAudioStreams[peerKey] = input to output
        _audioStreams.tryEmit(Triple(peerKey, input, output))
        refreshHealthInternal("BT Audio RFCOMM linked: $peerKey")
    }

    internal fun updateLocalL2capPsmInternal(psm: Int) {
        _localL2capPsm.value = psm
    }

    internal fun putNegotiatedProfileInternal(peerId: String, profile: NegotiatedSessionProfile) {
        _negotiatedProfiles.value = _negotiatedProfiles.value + (peerId to profile)
    }

    internal fun removeNegotiatedProfileInternal(peerId: String) {
        _negotiatedProfiles.value = _negotiatedProfiles.value - peerId
    }

    internal fun clearNegotiatedProfilesInternal() {
        _negotiatedProfiles.value = emptyMap()
    }

    internal fun clearPendingQrBtTargetInternal() {
        pendingQrBtTimeoutJob?.cancel()
        pendingQrBtTimeoutJob = null
        pendingQrBtTargetDeviceId = null
        pendingQrBtTargetName = null
        pendingQrBtTargetPsm = 0
        pendingQrBtRequiresClassic = false
    }

    internal fun getPrimaryLocalIpv4Internal(): String? = lanTransport.getPrimaryLocalIpv4()

    fun isPeerForgotten(peerId: String?, btAddress: String? = null): Boolean {
        val cleanId = peerId?.trim().orEmpty()
        val cleanMac = btAddress?.trim()?.uppercase().orEmpty()
        if (cleanId.isNotEmpty() && forgottenPeers.any { it.equals(cleanId, ignoreCase = true) }) return true
        if (cleanMac.isNotEmpty() && forgottenPeers.any { it.equals(cleanMac, ignoreCase = true) }) return true
        return false
    }

    internal fun markPeerForgottenInternal(peerId: String?, btAddress: String? = null) {
        peerId?.trim()?.takeIf { it.isNotEmpty() }?.let { forgottenPeers.add(it) }
        btAddress?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.let { forgottenPeers.add(it) }
    }

    internal fun clearPeerForgotten(peerId: String?, btAddress: String? = null) {
        val cleanId = peerId?.trim().orEmpty()
        val cleanMac = btAddress?.trim()?.uppercase().orEmpty()
        if (cleanId.isNotEmpty()) forgottenPeers.removeIf { it.equals(cleanId, ignoreCase = true) }
        if (cleanMac.isNotEmpty()) forgottenPeers.removeIf { it.equals(cleanMac, ignoreCase = true) }
    }

    internal fun markPeerDormantStoppedInternal(peerId: String, btAddress: String? = null) {
        if (peerId.isNotBlank()) dormantStoppedPeers.add(peerId)
        if (!btAddress.isNullOrBlank()) dormantStoppedPeers.add(btAddress.trim().uppercase())
        settingsStore.findSavedPeerByIdOrMac(peerId, btAddress)?.let { saved ->
            if (saved.deviceId.isNotBlank()) dormantStoppedPeers.add(saved.deviceId)
            if (saved.btMac.isNotBlank()) dormantStoppedPeers.add(saved.btMac.trim().uppercase())
        }
    }

    internal fun clearDormantStoppedPeer(peerId: String, btAddress: String? = null) {
        if (peerId.isNotBlank()) dormantStoppedPeers.remove(peerId)
        if (!btAddress.isNullOrBlank()) dormantStoppedPeers.remove(btAddress.trim().uppercase())
        settingsStore.findSavedPeerByIdOrMac(peerId, btAddress)?.let { saved ->
            if (saved.deviceId.isNotBlank()) dormantStoppedPeers.remove(saved.deviceId)
            if (saved.btMac.isNotBlank()) dormantStoppedPeers.remove(saved.btMac.trim().uppercase())
        }
    }

    companion object {
        val BACKOFF_STEPS_MS = longArrayOf(3_000L, 6_000L, 15_000L, 30_000L)
    }
}
