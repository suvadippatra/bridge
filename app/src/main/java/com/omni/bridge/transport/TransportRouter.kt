package com.omni.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings
import com.omni.bridge.data.ActivityLogCategory
import com.omni.bridge.data.ActivityLogStore
import com.omni.bridge.data.ConnectionPriority
import com.omni.bridge.data.DeviceFormFactor
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.transport.*
import com.omni.bridge.ui.onboarding.PermissionRequirementChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
 * V4 Multi-Transport Router orchestrating:
 * - [HeartbeatAndSignalMonitor] (512-byte timed probe burst over Bluetooth RFCOMM + 3-sample EMA).
 * - [WifiDirectQrPairingManager] (QR code dedicated to Wi-Fi Direct autonomous group + live Camera2 preview).
 * - [LanDiscoveryAndTcpTransport] (multi-peer TCP mesh + <1s shared Hotspot auto-link).
 * - Lazy [fileAndStreamServer] startup with [com.omni.bridge.files.OfflineFileTransferQueue] auto-drain.
 */
class TransportRouter(
    private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val settingsStore: BridgeSettingsStore = BridgeSettingsStore(context.applicationContext)
    val activityLogStore: ActivityLogStore = ActivityLogStore(context.applicationContext)
    val featureModuleRegistry: FeatureModuleRegistry = FeatureModuleRegistry()
    val localDeviceId: String = resolveLocalDeviceId()
    @Volatile
    private var cachedPreferredLocalDeviceName: String? = null
    val localDeviceName: String
        get() = cachedPreferredLocalDeviceName ?: resolveLocalDeviceName()

    val signalMonitor: HeartbeatAndSignalMonitor = HeartbeatAndSignalMonitor(context.applicationContext)
    val hardwareTelemetryProvider: RealHardwareTelemetryProvider = RealHardwareTelemetryProvider(context.applicationContext)
    val radioLeaseManager: CollaborativeRadioLeaseManager by lazy {
        CollaborativeRadioLeaseManager(
            onStopIdleWifiDirectSearch = {
                wifiDirectTransport.stopPeerDiscovery()
            },
            onQuiesceIdleLanDiscovery = {
                lanTransport.pauseIdleDiscovery()
            },
            onResumeDiscovery = {
                lanTransport.resumeDiscovery()
            },
            onRevertPeerToInitialTransport = { peerId, initialTransport ->
                if (initialTransport == TransportType.BLUETOOTH_RFCOMM || initialTransport == TransportType.BLE_GATT) {
                    switchPeerToBluetooth(peerId = peerId, reason = "chat_transfer_complete_return_initial")
                }
            }
        )
    }
    val remoteActionCoordinator: RemoteActionCoordinator by lazy {
        RemoteActionCoordinator(
            appContext = context.applicationContext,
            localDeviceId = localDeviceId,
            localDeviceNameProvider = { localDeviceName },
            onSendPacketToPeer = { peerId, pkt ->
                sendPacket(pkt, targetDeviceId = peerId, preferLowPowerBt = true)
            },
            onPostBackgroundNotification = { req ->
                MirroredNotificationPoster.postRemoteActionRequestNotification(context.applicationContext, req)
            },
            onDismissBackgroundNotification = { reqId ->
                MirroredNotificationPoster.cancelRemoteActionRequestNotification(context.applicationContext, reqId)
            },
            onRemoteActionGrantedByPeer = { resp ->
                when (resp.actionType) {
                    RemoteActionType.STORAGE_PERMISSION -> {
                        val peerHost = peerMap[resp.responderDeviceId]?.ipAddress
                        if (!peerHost.isNullOrBlank()) {
                            scope.launch(Dispatchers.IO) {
                                delay(900L)
                                fileAndStreamServer.fetchRemoteDirectory(peerHost, remotePath = resp.targetPath)
                            }
                        }
                    }
                    RemoteActionType.ACCESSIBILITY_SERVICE -> {
                        refreshHealthInternal("Other device opened Accessibility settings for Touchpad control")
                    }
                    RemoteActionType.REMOTE_HOTSPOT -> {
                        refreshHealthInternal("Other device activated High-Speed Hotspot")
                    }
                    else -> Unit
                }
            },
            onRequestLocalHotspotActivation = {
                requestHighBandwidthLink()
                true
            }
        )
    }
    val internetProxyServer: com.omni.bridge.network.InternetShareProxyServer =
        com.omni.bridge.network.InternetShareProxyServer(context.applicationContext)
    val notificationFilterManager: AppNotificationFilterManager =
        AppNotificationFilterManager(context.applicationContext, settingsStore)
    val powerTaskGateMonitor: com.omni.bridge.power.PowerTaskGateMonitor =
        com.omni.bridge.power.PowerTaskGateMonitor(context.applicationContext)
    val clipboardAndQuickShareManager: com.omni.bridge.clipboard.InstantDropManager by lazy {
        com.omni.bridge.clipboard.InstantDropManager(
            context = context.applicationContext,
            scope = scope,
            localDeviceIdProvider = { localDeviceId },
            localDeviceNameProvider = { localDeviceName },
            localIpv4Provider = { lanTransport.getPrimaryLocalIpv4() },
            httpPortProvider = { fileAndStreamServer.getListeningPort() },
            isHttpsActiveProvider = { fileAndStreamServer.isTlsActive() },
            lanHttpPortalEnabledProvider = { settingsStore.lanHttpPortalEnabled.value },
            httpCompatPortProvider = { fileAndStreamServer.getHttpCompatibilityPort() },
            isLowBatteryGatedProvider = { powerTaskGateMonitor.shouldPauseNonCriticalSync() },
            onSendPacket = { pkt -> sendPacket(pkt) },
            onEnsureHttpServerStarted = { ensureFileServerStarted() },
            onLocalClipboardPushed = { clipText ->
                if (remoteScreenHost.state.value.isHosting) {
                    remoteScreenHost.pushClipboardToConnectedClients(clipText)
                }
            }
        )
    }
    val universalCastEngine: com.omni.bridge.cast.UniversalCastEngine by lazy {
        com.omni.bridge.cast.UniversalCastEngine(
            context = context.applicationContext,
            scope = scope,
            isLowBatteryGatedProvider = { powerTaskGateMonitor.shouldPauseNonCriticalSync() },
            tlsContextProvider = { deviceTlsKeystore.buildMutualTlsContext() },
            preferredNetworkProvider = { targetIp ->
                if (targetIp.startsWith("192.168.49.")) qrPairingManager.activeWifiDirectNetwork else null
            }
        )
    }
    val deviceTlsKeystore: com.omni.bridge.security.DeviceTlsKeystore by lazy {
        com.omni.bridge.security.DeviceTlsKeystore(
            context = context.applicationContext,
            localDeviceIdProvider = { localDeviceId }
        )
    }
    @Volatile
    private var activeGroupId: String? = null

    @Volatile
    private var activeGroupRootKey: ByteArray? = null

    fun setActiveGroupMeshKey(groupId: String?, groupRootKey: ByteArray?) {
        activeGroupId = groupId?.takeIf { it.isNotBlank() }
        activeGroupRootKey = groupRootKey?.takeIf { it.isNotEmpty() }?.copyOf()
        offlineMeshCoordinator.setActiveGroupMeshKey(activeGroupId, activeGroupRootKey)
    }

    private fun resolveActiveGroupMeshKey(): ByteArray {
        val gId = activeGroupId
        val rootKey = activeGroupRootKey
        if (!gId.isNullOrBlank() && rootKey != null && rootKey.isNotEmpty()) {
            return com.omni.bridge.mesh.OfflineMeshCoordinator.deriveGroupMeshChannelKey(rootKey, gId)
        }
        return com.omni.bridge.mesh.OfflineMeshCoordinator.PUBLIC_OFFLINE_MESH_CHANNEL_KEY
    }

    val offlineMeshCoordinator: com.omni.bridge.mesh.OfflineMeshCoordinator by lazy {
        com.omni.bridge.mesh.OfflineMeshCoordinator(
            context = context.applicationContext,
            scope = scope,
            localDeviceIdProvider = { localDeviceId },
            localDeviceNameProvider = { localDeviceName },
            sharedMeshSecretProvider = { resolveActiveGroupMeshKey() },
            onSendViaBridgeTransports = { pkt -> sendPacket(pkt) },
            onL2capPsmChanged = { bleRoleBeaconManager.refreshAdvertisingIfActive() },
            onIncomingVoiceClipReady = { adpcm -> walkieTalkieController.playOfflineMeshVoiceClip(adpcm) }
        )
    }
    val networkTelemetrySampler: NetworkTelemetrySampler by lazy {
        NetworkTelemetrySampler(scope = scope)
    }
    val remoteScreenHost: com.omni.bridge.remote.RemoteScreenWebSocketServer by lazy {
        com.omni.bridge.remote.RemoteScreenWebSocketServer(
            context = context.applicationContext,
            localIpProvider = { lanTransport.getPrimaryLocalIpv4() },
            clipboardManager = clipboardAndQuickShareManager,
            tlsContextProvider = { deviceTlsKeystore.buildMutualTlsContext() },
            localCertFingerprintProvider = { deviceTlsKeystore.getLocalCertFingerprintHex() },
            onTrafficRecorded = { tx, rx ->
                networkTelemetrySampler.recordWebSocketFrameBytes(txDeltaBytes = tx, rxDeltaBytes = rx)
            }
        )
    }
    val nativeRemoteViewer: com.omni.bridge.remote.NativeRemoteViewerClient by lazy {
        com.omni.bridge.remote.NativeRemoteViewerClient(
            tlsContextProvider = { deviceTlsKeystore.buildMutualTlsContext() },
            localCertFingerprintProvider = { deviceTlsKeystore.getLocalCertFingerprintHex() },
            onRemoteClipboardReceived = { clipText ->
                clipboardAndQuickShareManager.onExternalTextClipboardReceived(clipText, "Remote Host")
            },
            onTrafficRecorded = { tx, rx, rttMs ->
                networkTelemetrySampler.recordWebSocketFrameBytes(txDeltaBytes = tx, rxDeltaBytes = rx)
                if (rttMs > 0f) networkTelemetrySampler.recordLatencySampleMs(rttMs)
            }
        )
    }
    val desktopPresentationManager: com.omni.bridge.desktop.DesktopPresentationManager by lazy {
        com.omni.bridge.desktop.DesktopPresentationManager(context.applicationContext)
    }
    val walkieTalkieController: com.omni.bridge.audio.WalkieTalkieController by lazy {
        com.omni.bridge.audio.WalkieTalkieController(
            scope = scope,
            localDeviceIdProvider = { localDeviceId },
            onSendPacket = { pkt, targetId, preferBt -> sendPacket(pkt, targetDeviceId = targetId, preferLowPowerBt = preferBt) },
            onActivityLog = { title, detail, isErr ->
                activityLogStore.log(ActivityLogCategory.CALLS, title, detail, isError = isErr)
            },
            linkKeyProvider = { resolveActiveGroupMeshKey() }
        )
    }

    private val txPacketCounter = AtomicLong(0L)
    private val rxPacketCounter = AtomicLong(0L)
    private val peerMap = ConcurrentHashMap<String, PeerDeviceState>()

    @Volatile
    private var cachedCapabilities: PeerCapabilityMatrix? = null

    @Volatile
    private var lastCapabilitiesRefreshEpochMs: Long = 0L

    @Volatile
    private var isDestroyed: Boolean = false

    private val _peers = MutableStateFlow<List<PeerDeviceState>>(emptyList())
    val peers: StateFlow<List<PeerDeviceState>> = _peers.asStateFlow()

    private val _connectingPeerId = MutableStateFlow<String?>(null)
    val connectingPeerId: StateFlow<String?> = _connectingPeerId.asStateFlow()

    private val _packets = MutableSharedFlow<ControlPacket>(replay = 0, extraBufferCapacity = 64)
    val packets: SharedFlow<ControlPacket> = _packets.asSharedFlow()

    private val _audioStreams = MutableSharedFlow<Triple<String, InputStream, OutputStream>>(replay = 0, extraBufferCapacity = 8)
    val audioStreams: SharedFlow<Triple<String, InputStream, OutputStream>> = _audioStreams.asSharedFlow()

    private val _incomingPongs = MutableSharedFlow<Pair<String, ControlPacket.ClockPingPong>>(replay = 0, extraBufferCapacity = 64)
    val incomingPongs: SharedFlow<Pair<String, ControlPacket.ClockPingPong>> = _incomingPongs.asSharedFlow()

    private val _remoteAppCatalog = MutableStateFlow<List<RemoteAppEntry>>(emptyList())
    val remoteAppCatalog: StateFlow<List<RemoteAppEntry>> = _remoteAppCatalog.asStateFlow()

    private val activeBtAudioStreams = ConcurrentHashMap<String, Pair<InputStream, OutputStream>>()
    private val dormantStoppedPeers = ConcurrentHashMap.newKeySet<String>()
    private val forgottenPeers = ConcurrentHashMap.newKeySet<String>()
    private val authenticatedPeers = ConcurrentHashMap.newKeySet<String>()

    fun isPeerForgotten(peerId: String?, btAddress: String? = null): Boolean {
        val cleanId = peerId?.trim().orEmpty()
        val cleanMac = btAddress?.trim()?.uppercase().orEmpty()
        if (cleanId.isNotEmpty() && forgottenPeers.any { it.equals(cleanId, ignoreCase = true) }) return true
        if (cleanMac.isNotEmpty() && forgottenPeers.any { it.equals(cleanMac, ignoreCase = true) }) return true
        return false
    }

    private fun markPeerForgotten(peerId: String?, btAddress: String? = null) {
        peerId?.trim()?.takeIf { it.isNotEmpty() }?.let { forgottenPeers.add(it) }
        btAddress?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.let { forgottenPeers.add(it) }
    }

    private fun clearPeerForgotten(peerId: String?, btAddress: String? = null) {
        val cleanId = peerId?.trim().orEmpty()
        val cleanMac = btAddress?.trim()?.uppercase().orEmpty()
        if (cleanId.isNotEmpty()) forgottenPeers.removeIf { it.equals(cleanId, ignoreCase = true) }
        if (cleanMac.isNotEmpty()) forgottenPeers.removeIf { it.equals(cleanMac, ignoreCase = true) }
    }
    private val _negotiatedProfiles = MutableStateFlow<Map<String, NegotiatedSessionProfile>>(emptyMap())
    val negotiatedProfiles: StateFlow<Map<String, NegotiatedSessionProfile>> = _negotiatedProfiles.asStateFlow()
    private var wifiQuiesceJob: Job? = null
    @Volatile
    private var lastPowerTier: PowerTierState = PowerTierState.ACTIVE
    private val _health = MutableStateFlow(TransportHealthState(localDeviceId = localDeviceId))
    val health: StateFlow<TransportHealthState> = _health.asStateFlow()

    private val packetCoordinator = TransportPacketCoordinator(context, this, peerMap)

    private fun getOrRefreshLocalCapabilities(hasSim: Boolean, forceRefresh: Boolean = false): PeerCapabilityMatrix {
        val now = System.currentTimeMillis()
        val existing = cachedCapabilities
        val localFp = deviceTlsKeystore.getLocalCertFingerprintHex()
        if (!forceRefresh && existing != null && (now - lastCapabilitiesRefreshEpochMs) < 60_000L) {
            return existing.copy(
                hasSimCard = hasSim,
                allowReceiverStudioBroadcast = settingsStore.allowReceiverStudioBroadcast.value,
                certFingerprintSha256 = localFp
            )
        }
        val fresh = PermissionRequirementChecker.readLocalCapabilities(
            context = context,
            hasSimCard = hasSim,
            sessionAuthToken = qrPairingManager.getOrCreateSessionAuthToken()
        ).copy(certFingerprintSha256 = localFp)
        cachedCapabilities = fresh
        lastCapabilitiesRefreshEpochMs = now
        return fresh
    }

    @Volatile
    private var isScanningActive: Boolean = false

    @Volatile
    private var activePendingPairing: PendingPairingSession? = null

    private val _localL2capPsm = MutableStateFlow(0)
    val localL2capPsm: StateFlow<Int> = _localL2capPsm.asStateFlow()

    @Volatile
    private var pendingQrBtTargetDeviceId: String? = null

    @Volatile
    private var pendingQrBtTargetName: String? = null

    @Volatile
    private var pendingQrBtTargetPsm: Int = 0

    @Volatile
    private var pendingQrBtRequiresClassic: Boolean = false

    private var pendingQrBtTimeoutJob: Job? = null

    val bleRoleBeaconManager: BleRoleBeaconAndHandoverManager = BleRoleBeaconAndHandoverManager(
        context = context.applicationContext,
        onBeaconPeerDiscovered = { beacon ->
            if (beacon.isPeerStopped) {
                markPeerDormantStopped(beacon.peerDeviceId, beacon.macAddress)
                return@BleRoleBeaconAndHandoverManager
            }
            if (beacon.peerDeviceId.isNotBlank() && dormantStoppedPeers.contains(beacon.peerDeviceId) ||
                dormantStoppedPeers.contains(beacon.macAddress.uppercase())
            ) {
                clearDormantStoppedPeer(beacon.peerDeviceId, beacon.macAddress)
                if (!watchdogHealer.isWatchdogActive && _health.value.isStarted) {
                    watchdogHealer.scheduleBackoffHeal("Peer ${beacon.deviceName} woke via BLE beacon")
                }
            }
            bluetoothTransport.upsertBleBeaconPeer(
                macAddress = beacon.macAddress,
                deviceName = beacon.deviceName,
                rssi = beacon.rssi,
                peerDeviceId = beacon.peerDeviceId,
                advertisedRole = beacon.role,
                isTablet = beacon.isTablet,
                l2capPsm = beacon.l2capPsm,
                bluetoothDevice = beacon.bluetoothDevice
            )
            val qrTargetId = pendingQrBtTargetDeviceId
            val qrTargetName = pendingQrBtTargetName
            val matchesQrTarget = BluetoothRfcommTransport.deviceIdsMatch(qrTargetId.orEmpty(), beacon.peerDeviceId) ||
                BluetoothRfcommTransport.namesLikelySameDevice(qrTargetName.orEmpty(), beacon.deviceName)
            if (matchesQrTarget) {
                val effectivePsm = if (beacon.l2capPsm > 0) beacon.l2capPsm else pendingQrBtTargetPsm
                val canDialL2cap = effectivePsm > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                val knownClassicMac = bluetoothTransport.findMacByDeviceIdOrName(
                    targetDeviceId = qrTargetId.orEmpty(),
                    targetName = qrTargetName.orEmpty(),
                    preferClassicOnly = true
                )
                if (!knownClassicMac.isNullOrBlank()) {
                    pendingQrBtTimeoutJob?.cancel()
                    pendingQrBtTimeoutJob = null
                    pendingQrBtTargetDeviceId = null
                    pendingQrBtTargetName = null
                    pendingQrBtTargetPsm = 0
                    pendingQrBtRequiresClassic = false
                    qrTargetId?.let { tid ->
                        pendingOutboundPairIntents[tid]?.let { intent ->
                            pendingOutboundPairIntents[knownClassicMac.uppercase()] = intent.copy(btMac = knownClassicMac)
                        }
                    }
                    connectBtDevice(knownClassicMac, l2capPsmOverride = effectivePsm)
                } else if (canDialL2cap) {
                    pendingQrBtTimeoutJob?.cancel()
                    pendingQrBtTimeoutJob = null
                    pendingQrBtTargetDeviceId = null
                    pendingQrBtTargetName = null
                    pendingQrBtTargetPsm = 0
                    pendingQrBtRequiresClassic = false
                    qrTargetId?.let { tid ->
                        pendingOutboundPairIntents[tid]?.let { intent ->
                            pendingOutboundPairIntents[beacon.macAddress.uppercase()] = intent.copy(btMac = beacon.macAddress)
                        }
                    }
                    connectBtDevice(beacon.macAddress, l2capPsmOverride = effectivePsm)
                } else {
                    // Android 8/9 Host has no L2CAP CoC — proactively kick off Classic Bluetooth
                    // inquiry (ACTION_FOUND) so we resolve and dial its real Classic BR/EDR MAC immediately.
                    bluetoothTransport.startDiscoveryScan()
                    refreshHealthInternal("Found ${beacon.deviceName} — resolving Classic Bluetooth address...")
                }
            }
        },
        l2capPsmProvider = {
            bluetoothTransport.listeningControlL2capPsm
        },
        blindTagSecretProvider = {
            resolveActiveGroupMeshKey()
        }
    )

    private val localHandshakeFactory: () -> ControlPacket.HandshakeHelloPacket = {
        val (hasSim, _) = signalMonitor.readLocalCellularTelemetry()
        val caps = getOrRefreshLocalCapabilities(hasSim = hasSim, forceRefresh = true)
        val effectiveRole = when (val mode = settingsStore.topologyMode.value) {
            TopologyMode.SIMULTANEOUS -> if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
            else -> mode
        }
        ControlPacket.HandshakeHelloPacket(
            deviceId = localDeviceId,
            deviceName = localDeviceName,
            isTablet = settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET,
            topologyMode = effectiveRole,
            capabilities = caps,
            initialTelemetry = runCatching { getLocalPeerSnapshot() }.getOrNull()
        )
    }

    val hotspotWakeController: HotspotWakeController = HotspotWakeController(context) { ssid, passphrase ->
        val includePassphrase = settingsStore.allowHotspotPasswordSharing.value
        val candidateIp = lanTransport.getPrimaryLocalIpv4()
            ?.takeIf { it.startsWith("192.168.43.") || it.startsWith("192.168.49.") }
        val response = ControlPacket.HotspotWakeCommand(
            enableHotspot = true,
            preferredBand = hotspotWakeController.state.value.activeBand,
            preferredSsid = ssid,
            preferredPassphrase = if (includePassphrase) passphrase else null,
            targetIp = candidateIp
        )
        bluetoothTransport.sendPacket(null, response)
        refreshHealthInternal("Hotspot active: $ssid (${hotspotWakeController.state.value.activeBand.label})")
    }

    private val lanTransport: LanDiscoveryAndTcpTransport = LanDiscoveryAndTcpTransport(
        context = context,
        scope = scope,
        localDeviceId = localDeviceId,
        localDeviceName = localDeviceName,
        localHandshakeProvider = localHandshakeFactory,
        peerAuthVerifier = { peerId, token -> packetCoordinator.verifyPeerAuth(peerId, token) },
        isLowBatteryGatedProvider = { powerTaskGateMonitor.shouldPauseNonCriticalSync() },
        tlsContextProvider = { deviceTlsKeystore.buildMutualTlsContext() },
        blindTagSecretProvider = { resolveActiveGroupMeshKey() },
        localCertFingerprintProvider = { deviceTlsKeystore.getLocalCertFingerprintHex() },
        pairingSecretProvider = { qrPairingManager.getOrCreateSessionAuthToken() },
        onPeerEndpointDiscovered = { peerId, host, tcpPort, transport ->
            packetCoordinator.upsertDiscoveredPeer(peerId, host, tcpPort, transport)
        },
        onPacketReceived = { peerId, packet, transport ->
            handleIncomingPacket(peerId, null, null, packet, transport)
        },
        onPeerDisconnected = { peerId, transport ->
            handleTransportDrop(peerId, transport)
        },
        onSocketConnected = { peerId, remoteIp ->
            val cleanId = peerId.takeUnless { it.startsWith("lan-") }.orEmpty()
            if (cleanId.isNotBlank() && settingsStore.getSavedPeer(cleanId) != null) {
                clearConnectingPeerIfMatches(cleanId, remoteIp)
            }
        },
        onSocketConnectFailed = { peerIdOrHost, reason ->
            clearConnectingPeerIfMatches(peerIdOrHost)
            removePendingOutboundPairIntent(peerIdOrHost, null, peerIdOrHost)
            refreshHealthInternal("Wi-Fi connection failed ($reason)")
        },
        localDeviceNameProvider = { localDeviceName },
        preferredNetworkProvider = { host ->
            when {
                host.startsWith("192.168.49.") -> qrPairingManager.activeWifiDirectNetwork
                else -> hotspotWakeController.activeHotspotNetwork.value
            }
        },
        isPeerPinnedProvider = { peerId ->
            deviceTlsKeystore.state.value.pinnedPeers.containsKey(peerId)
        },
        isPeerForgottenProvider = { peerId ->
            isPeerForgotten(peerId, null)
        }
    )

    private val wifiDirectTransport: WifiDirectTransport = WifiDirectTransport(
        context = context,
        onGroupReady = { isGroupOwner, groupOwnerIp ->
            val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
            if (!lanTransport.isRunning) lanTransport.start(_health.value.isHubRole, effectiveRole)
            ensureFileServerStarted()
            internetProxyServer.start()
            if (!isGroupOwner && groupOwnerIp.isNotBlank()) {
                lanTransport.connectToHost(groupOwnerIp, LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT)
                com.omni.bridge.network.CompanionInternetVpnService.startOrPrepare(
                    context.applicationContext,
                    groupOwnerIp,
                    internetProxyServer.listenPort
                )
            }
            refreshHealthInternal(if (isGroupOwner) "Wi-Fi Direct Group Owner ($groupOwnerIp)" else "Wi-Fi Direct Client -> $groupOwnerIp")
            if (fileAndStreamServer.state.value.isTransportElevating) {
                fileAndStreamServer.onFileExplorerOpened(_peers.value, _health.value)
            }
        },
        onPeersUpdated = { devices ->
            refreshHealthInternal("Wi-Fi Direct peers: ${devices.size}")
        }
    )

    val qrPairingManager: WifiDirectQrPairingManager = WifiDirectQrPairingManager(
        context = context.applicationContext,
        wifiDirectTransport = wifiDirectTransport
    )

    val bluetoothTransport: BluetoothRfcommTransport = BluetoothRfcommTransport(
        context = context,
        scope = scope,
        localHandshakeProvider = localHandshakeFactory,
        signalMonitor = signalMonitor,
        linkKeyProvider = { qrPairingManager.getOrCreateSessionAuthToken().toByteArray(Charsets.UTF_8) },
        savedAppPeerMacsProvider = {
            settingsStore.savedPeers.value.mapNotNull {
                it.btMac.trim().uppercase().takeIf { mac -> mac.isNotEmpty() }
            }.toSet()
        },
        onControlL2capPsmChanged = {
            _localL2capPsm.value = bluetoothTransport.listeningControlL2capPsm
            bleRoleBeaconManager.refreshAdvertisingIfActive()
        },
        onMultiplexedChannelPayload = { _, channelUuid, payload ->
            if (channelUuid == RfcommFrameMux.MESH_CHANNEL_UUID) {
                val raw = runCatching { payload.toString(Charsets.UTF_8) }.getOrNull()
                if (!raw.isNullOrBlank()) {
                    when (val meshPkt = PacketCodec.decodePacket(raw)) {
                        is ControlPacket.MeshEnvelopePacket -> offlineMeshCoordinator.onIncomingMeshEnvelope(meshPkt)
                        is ControlPacket.MeshStoreDigestPacket -> offlineMeshCoordinator.onIncomingStoreDigest(meshPkt)
                        is ControlPacket.TypingIndicatorPacket -> offlineMeshCoordinator.onIncomingTypingIndicator(meshPkt)
                        else -> Unit
                    }
                }
            }
        },
        onPacketReceived = { peerKey, btAddress, btName, packet ->
            handleIncomingPacket(peerKey, btAddress, btName, packet, TransportType.BLUETOOTH_RFCOMM)
        },
        onAudioStreamConnected = { peerKey, input, output ->
            activeBtAudioStreams[peerKey] = input to output
            _audioStreams.tryEmit(Triple(peerKey, input, output))
            refreshHealthInternal("BT Audio RFCOMM linked: $peerKey")
        },
        onPeerDisconnected = { peerKey ->
            activeBtAudioStreams.remove(peerKey)
            handleTransportDrop(peerKey, TransportType.BLUETOOTH_RFCOMM)
        },
        onBluetoothStateChanged = { enabled ->
            refreshHealthInternal(if (enabled) "Bluetooth adapter ON" else "Bluetooth adapter OFF")
            if (enabled && _health.value.isStarted && !_health.value.isBluetoothPausedOnHotspot) {
                triggerSelfHealNow("Bluetooth restored")
            } else if (!enabled && _health.value.isStarted && !_health.value.isBluetoothPausedOnHotspot) {
                scheduleBackoffHeal("Bluetooth dropped")
            }
        },
        onSocketConnected = { peerKey, macAddress ->
            val cleanId = peerKey.takeUnless { it.startsWith("bt-") }.orEmpty()
            val isSaved = (cleanId.isNotBlank() && settingsStore.getSavedPeer(cleanId) != null) ||
                settingsStore.savedPeers.value.any { it.btMac.equals(macAddress, ignoreCase = true) }
            if (isSaved) {
                clearConnectingPeerIfMatches(cleanId, macAddress)
            }
        },
        onSocketConnectFailed = { macAddress, reason ->
            clearConnectingPeerIfMatches(macAddress)
            removePendingOutboundPairIntent(null, macAddress, null)
            if (isScanningActive) {
                bleRoleBeaconManager.startRoleFilteredScan()
            }
            refreshHealthInternal("Bluetooth connection failed ($reason)")
        },
        onClassicPeerDiscovered = { classicDev ->
            val qrTargetId = pendingQrBtTargetDeviceId
            val qrTargetName = pendingQrBtTargetName
            if (!qrTargetId.isNullOrBlank() || !qrTargetName.isNullOrBlank()) {
                val matched = BluetoothRfcommTransport.deviceIdsMatch(qrTargetId.orEmpty(), classicDev.peerDeviceId) ||
                    BluetoothRfcommTransport.namesLikelySameDevice(qrTargetName.orEmpty(), classicDev.name) ||
                    classicDev.supportsBridgeUuid
                if (matched) {
                    val dialMac = classicDev.classicMacAddress.ifBlank { classicDev.macAddress }
                    val psmOverride = if (classicDev.l2capPsm > 0) classicDev.l2capPsm else pendingQrBtTargetPsm
                    pendingQrBtTimeoutJob?.cancel()
                    pendingQrBtTimeoutJob = null
                    pendingQrBtTargetDeviceId = null
                    pendingQrBtTargetName = null
                    pendingQrBtTargetPsm = 0
                    pendingQrBtRequiresClassic = false
                    qrTargetId?.let { tid ->
                        pendingOutboundPairIntents[tid]?.let { intent ->
                            pendingOutboundPairIntents[dialMac.uppercase()] = intent.copy(btMac = dialMac)
                        }
                    }
                    connectBtDevice(dialMac, l2capPsmOverride = psmOverride)
                }
            }
        }
    )

    val discoveredBtDevices: StateFlow<List<DiscoveredBtDevice>> = bluetoothTransport.discoveredDevices
    val discoveredLanPeers: StateFlow<List<DiscoveredLanPeer>> = lanTransport.discoveredLanPeers
    val discoveredWifiDirectPeers: StateFlow<List<WifiDirectPeerInfo>> = wifiDirectTransport.discoveredBridgePeers
    val wifiDirectDnsSdRoles: StateFlow<Map<String, TopologyMode>> = wifiDirectTransport.dnsSdRolesByAddress

    val idlePowerController: IdlePowerStateController by lazy {
        IdlePowerStateController(
            onAlertTriggered = { alert ->
                sendPacket(alert.copy(deviceId = localDeviceId), targetDeviceId = null, preferLowPowerBt = true)
            }
        )
    }

    val watchdogHealer: TransportWatchdogHealer by lazy {
        TransportWatchdogHealer(
            scope = scope,
            settingsStore = settingsStore,
            backpackManager = backpackManager,
            bluetoothTransport = bluetoothTransport,
            lanTransport = lanTransport,
            wifiDirectTransport = wifiDirectTransport,
            signalMonitor = signalMonitor,
            healthStateReader = { _health.value },
            healthStateUpdater = { updater -> _health.value = _health.value.updater() },
            snapshotProvider = {
                val base = getLocalPeerSnapshot()
                val isBusy = audioEngine.state.value.isPlayingLocalMedia ||
                    audioEngine.state.value.isStreamingRemoteFile ||
                    fileAndStreamServer.state.value.activeTransfers.isNotEmpty()
                val isScreenOn = runCatching {
                    context.applicationContext.getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true
                }.getOrDefault(true)
                val fw = backpackManager.state.value
                idlePowerController.evaluatePowerState(
                    batteryPct = base.batteryPct,
                    tempCelsius = base.tempCelsius,
                    isBackpackMode = _health.value.isBackpackMode,
                    hasActiveTransfersOrStreams = isBusy,
                    isScreenInteractive = isScreenOn,
                    isBatterySaverActive = fw.isBatterySaverActive,
                    isDozeModeActive = fw.isDozeModeActive,
                    isPlatformThermalThrottled = fw.isThermalStatusThrottled
                )
                base
            },
            reconnectSavedBtPeers = { reconnectSavedBluetoothPeers() },
            pruneStalePeersAction = { pruneStalePeers() },
            refreshHealthAction = { note -> refreshHealthInternal(note) },
            txCounterIncrement = { txPacketCounter.incrementAndGet() },
            meshPeersProvider = { peers.value },
            heartbeatIntervalProvider = { idlePowerController.powerState.value.heartbeatIntervalMs },
            wifiThrottledProvider = { idlePowerController.powerState.value.isWifiRadioThrottled },
            isIdleEcoProvider = { idlePowerController.powerState.value.isIdleEcoMode },
            dormantStoppedPeersProvider = { dormantStoppedPeers.toSet() },
            onTransitionToPassiveBleScan = { targetMacs ->
                val power = idlePowerController.powerState.value
                bleRoleBeaconManager.startPassiveWakeScan(
                    savedPeerMacs = targetMacs,
                    useOpportunistic = power.isDozeModeActive || power.tier == PowerTierState.DEEP_DORMANT
                )
            },
            onHealEvent = { title, detail, isErr ->
                activityLogStore.log(ActivityLogCategory.HEALS, title, detail, isError = isErr)
            }
        )
    }

    val hotspotCoordinator: HotspotConnectionCoordinator by lazy {
        HotspotConnectionCoordinator(
            context = context.applicationContext,
            scope = scope,
            hotspotWakeController = hotspotWakeController,
            lanTransport = lanTransport,
            internetProxyServer = internetProxyServer,
            ensureFileServerStartedAction = { ensureFileServerStarted() },
            requestRemoteHotspotOverBtAction = { peerKey, enable, band ->
                requestRemoteHotspotOverBt(targetPeerKey = peerKey, enableHotspot = enable, preferredBand = band)
            },
            healthStateReader = { _health.value },
            healthStateUpdater = { updater -> _health.value = _health.value.updater() },
            packetCoordinatorProvider = { packetCoordinator },
            sendPacketAction = { pkt, target, preferBt -> sendPacket(pkt, target, preferBt) },
            refreshHealthAction = { note -> refreshHealthInternal(note) },
            hasActivePeersProvider = { peerMap.isNotEmpty() || lanTransport.connectedPeerIds().isNotEmpty() }
        )
    }
    private var stateCollectorsJob: Job? = null

    @Volatile
    private var isBackpackMode: Boolean = false

    val audioEngine: MultiSpeakerAudioEngine by lazy {
        MultiSpeakerAudioEngine(context = context, localDeviceId = localDeviceId, routerProvider = { this })
    }
    val tempNearbyEngine: TempNearbyBroadcastEngine by lazy {
        TempNearbyBroadcastEngine(
            context = context.applicationContext,
            scope = scope,
            localDeviceId = localDeviceId,
            localDeviceNameProvider = { localDeviceName },
            localIpv4Provider = {
                _health.value.localIpv4?.takeIf { it.isNotBlank() }
                    ?: _health.value.wifiDirectStatus.groupOwnerIp?.takeIf { it.isNotBlank() }
                    ?: lanTransport.getPrimaryLocalIpv4().orEmpty()
            },
            quickShareUrlProvider = {
                clipboardAndQuickShareManager.uiState.value.activeShareUrl
                    .ifBlank { clipboardAndQuickShareManager.uiState.value.authenticatedWebDropUrl }
            },
            activeMemberCountProvider = {
                (audioEngine.state.value.joinedGroupMemberIds.size + 1).coerceAtLeast(1)
            },
            isLowBatteryGatedProvider = { powerTaskGateMonitor.shouldPauseNonCriticalSync() },
            localCertFingerprintProvider = { deviceTlsKeystore.getLocalCertFingerprintHex() },
            onPinTempHostCert = { hostId, hostName, certFp ->
                deviceTlsKeystore.verifyOrPinPeerFingerprint(hostId, hostName, certFp)
            },
            onAllowedControlPacketReceived = { _, packet ->
                when (packet) {
                    is ControlPacket.MediaSyncCommand -> audioEngine.handleIncomingMediaSyncCommand(packet)
                    is ControlPacket.QuickShareOfferPacket -> {
                        val hostIp = tempNearbyEngine.state.value.activeGuestSession?.hostIp
                        clipboardAndQuickShareManager.onQuickShareOfferReceived(packet = packet, fallbackIp = hostIp)
                    }
                    is ControlPacket.StudioGroupUpdatePacket -> audioEngine.handleIncomingStudioGroupUpdate(packet)
                    is ControlPacket.StudioSpeakerConfigCommand -> audioEngine.handleIncomingSpeakerConfigCommand(packet)
                    is ControlPacket.StudioMemberMuteCommand -> audioEngine.handleIncomingMemberMuteCommand(packet)
                    else -> Unit
                }
            },
            wifiDirectTransport = wifiDirectTransport,
            qrPairingManager = qrPairingManager
        )
    }
    val headphoneController: HeadphoneMultipointController by lazy {
        HeadphoneMultipointController(
            context = context,
            onSendPacket = { sendPacket(it) }
        ).apply {
            onHardwareMultipointAction = { mac, isClaimingForCall ->
                audioAccessoryCoordinator.coordinateHardwareMultipointSwitch(mac, isClaimingForCall)
            }
        }
    }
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
    val personalDataSyncManager: PersonalDataSyncManager by lazy {
        PersonalDataSyncManager(
            context = context,
            localDeviceIdProvider = { localDeviceId },
            autoCopyOtpProvider = { settingsStore.autoCopyIncomingOtp.value },
            isBluetoothOnlyProvider = {
                val list = _peers.value
                list.isNotEmpty() && list.all {
                    it.ipAddress.isNullOrBlank() && it.activeTransport == TransportType.BLUETOOTH_RFCOMM
                }
            },
            onIncomingSmsForVoiceAnnouncement = { senderName, body, ts ->
                voiceAnnouncementEngine.announceIncomingSmsIfEligible(
                    senderDisplayName = senderName,
                    body = body,
                    timestampMs = ts,
                    autoReadEnabled = settingsStore.autoReadIncomingSmsAloud.value
                )
            },
            onSendPacket = { pkt ->
                val candidatePeerId = personalDataSyncManager.state.value.activePeerId.takeIf { it.isNotBlank() }
                val liveTargetPeerId = candidatePeerId?.takeIf { peerMap.containsKey(it) }
                    ?: candidatePeerId
                sendPacket(pkt, targetDeviceId = liveTargetPeerId)
            }
        )
    }
    val telecomBridge: CallerIdAndTelecomBridge by lazy {
        CallerIdAndTelecomBridge(
            context = context,
            headphoneController = headphoneController,
            onSendPacket = { sendPacket(it) },
            onCallEnded = { personalDataSyncManager.onCallEnded() },
            onHostIncomingCallHook = { packet ->
                val hasActiveAccessory = voiceAnnouncementEngine.isHostAudioAccessoryConnected(
                    extraBondedConnectedCheck = audioAccessoryCoordinator.uiState.value.liveStatesByMac.values.any {
                        it.connectionState == com.omni.bridge.audioaccessory.AudioAccessoryConnectionState.CONNECTED
                    } || headphoneController.state.value.bondedHeadphones.any { it.isConnected }
                )
                voiceAnnouncementEngine.announceIncomingCallIfEligible(
                    callId = packet.callId,
                    callerDisplayName = CallerIdAndTelecomBridge.resolveBestDisplayName(packet),
                    phoneNumber = packet.phoneNumber,
                    isSpam = packet.isSpam,
                    isReceiverDevice = false,
                    enabledOnReceiver = settingsStore.announceCallerIdOnReceiver.value,
                    enabledOnHostAccessories = settingsStore.announceCallerIdOnHostAccessories.value,
                    isHostAccessoryConnected = hasActiveAccessory
                )
            },
            onRemoteIncomingCallHook = { packet ->
                voiceAnnouncementEngine.announceIncomingCallIfEligible(
                    callId = packet.callId,
                    callerDisplayName = CallerIdAndTelecomBridge.resolveBestDisplayName(packet),
                    phoneNumber = packet.phoneNumber,
                    isSpam = packet.isSpam,
                    isReceiverDevice = true,
                    enabledOnReceiver = settingsStore.announceCallerIdOnReceiver.value,
                    enabledOnHostAccessories = settingsStore.announceCallerIdOnHostAccessories.value
                )
            },
            onCallTerminatedHook = { callId ->
                voiceAnnouncementEngine.stopSpeaking()
                voiceAnnouncementEngine.clearCallAnnouncementHistory(callId)
            }
        )
    }
    /**
     * Fixes FILE-1: Wires `sessionTokenProvider = { qrPairingManager.getOrCreateSessionAuthToken() }`
     * and expands `authorizedPeerIpsProvider` to include both live and saved peer IPs so HTTP
     * `/api/list`, `/api/stream`, and `/api/upload` never fail with `403 Forbidden`!
     */
    val fileAndStreamServer: RemoteFileAndStreamServer by lazy {
        RemoteFileAndStreamServer(
            context = context,
            port = RemoteFileAndStreamServer.HTTP_PORT,
            onRequestHighBandwidthElevation = { requestHighBandwidthLink() },
            sessionTokenProvider = { qrPairingManager.getOrCreateSessionAuthToken() },
            authorizedPeerIpsProvider = {
                // Public Wi-Fi isolation: allow ONLY currently connected & authenticated peer IPs, never stale saved IPs
                val liveIps = peerMap.values
                    .filter { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
                    .mapNotNull { it.ipAddress }
                val activeTcpIps = lanTransport.connectedRemoteIps()
                (liveIps + activeTcpIps).toSet()
            },
            requireUserApprovalProvider = { settingsStore.requireFileAcceptConfirmation.value },
            tlsContextProvider = { deviceTlsKeystore.buildMutualTlsContext() },
            tlsSocketFactoryProvider = { deviceTlsKeystore.buildMutualTlsContext()?.socketFactory },
            tempStreamGrantValidator = { token -> tempNearbyEngine.isValidTempStreamGrant(token) },
            onRemoteStoragePermissionNeeded = { peerHost, remotePath ->
                val targetPeerId = peerMap.values.firstOrNull { it.ipAddress == peerHost }?.deviceId
                    ?: peerMap.keys.firstOrNull()
                if (!targetPeerId.isNullOrBlank()) {
                    remoteActionCoordinator.sendSilentActionRequest(
                        peerId = targetPeerId,
                        actionType = RemoteActionType.STORAGE_PERMISSION,
                        reason = "Requested access to browse files on this device",
                        targetPath = remotePath
                    )
                }
            }
        ).apply {
            setLanHttpPortalEnabled(settingsStore.lanHttpPortalEnabled.value)
            quickShareResolver = { token -> clipboardAndQuickShareManager.resolveQuickShareToken(token) }
            quickDropAuthValidator = { candidate -> clipboardAndQuickShareManager.validateQuickDropKeyOrPin(candidate) }
            stagedQuickShareItemsProvider = { clipboardAndQuickShareManager.getHostedQuickShareItems() }
            onRequestBtFileList = { path ->
                sendPacket(ControlPacket.BtFileListPacket(requestPath = path), preferLowPowerBt = true)
            }
            activityLogger = { title, detail, isErr ->
                activityLogStore.log(ActivityLogCategory.FILES, title, detail, isError = isErr)
            }
            peerTokenResolver = { targetIp ->
                peerMap.values.firstOrNull { it.ipAddress == targetIp }?.capabilities?.sessionAuthToken?.takeIf { it.isNotBlank() }
                    ?: settingsStore.savedPeers.value.firstOrNull { it.lastIp == targetIp }?.sessionAuthToken?.takeIf { it.isNotBlank() }
                    ?: peerMap.values.firstOrNull { it.capabilities.sessionAuthToken.isNotBlank() }?.capabilities?.sessionAuthToken
                    ?: settingsStore.savedPeers.value.firstOrNull { it.sessionAuthToken.isNotBlank() }?.sessionAuthToken
            }
        }
    }

    val deviceChatHubStore: com.omni.bridge.data.DeviceChatAndMediaHubStore by lazy {
        com.omni.bridge.data.DeviceChatAndMediaHubStore(
            context = context.applicationContext,
            scope = scope,
            localDeviceIdProvider = { localDeviceId },
            localDeviceNameProvider = { localDeviceName },
            connectedPeerResolver = { peerId -> peerMap[peerId] },
            fileServerProvider = { fileAndStreamServer },
            onSendPacket = { pkt, targetId ->
                sendPacket(pkt, targetDeviceId = targetId, preferLowPowerBt = true)
            },
            onTriggerContinuousDiscoveryForOfflineTarget = { targetPeerId ->
                wakeAndReconnectDefaultPeer(targetPeerId)
            },
            autoSwitchWifiForFilesProvider = { settingsStore.chatAutoSwitchWifiForFiles.value },
            autoDownloadIncomingFilesProvider = { settingsStore.chatAutoDownloadIncomingFiles.value },
            onRequestInstantWifiForPeer = { targetPeerId ->
                switchPeerToWifi(
                    peerId = targetPeerId,
                    preferWifiDirect = false,
                    reason = "chat_file_transfer"
                )
            },
            onAcquireChatWifiLease = { targetPeerId, initialTransport ->
                radioLeaseManager.acquireLease(
                    reason = RadioLeaseReason.CHAT_FILE_TRANSFER,
                    peerId = targetPeerId,
                    initialTransport = initialTransport
                )
            },
            onReleaseChatWifiLease = { targetPeerId ->
                radioLeaseManager.releaseLease(
                    reason = RadioLeaseReason.CHAT_FILE_TRANSFER,
                    peerId = targetPeerId
                )
            }
        )
    }

    val backpackManager: BackpackAndPowerManager = BackpackAndPowerManager(
        context = context,
        localDeviceId = localDeviceId,
        onSendPacket = { packet -> sendPacket(packet, preferLowPowerBt = true) },
        onBackpackChanged = { enabled ->
            isBackpackMode = enabled
            _health.value = _health.value.copy(isBackpackMode = enabled)
        },
        moduleController = object : ModuleLifecycleController {
            override fun onTruecallerScraperToggled(enabled: Boolean) = telecomBridge.setTruecallerHarvesterEnabled(enabled)
            override fun onSingleHeadphoneBypassToggled(enabled: Boolean) {
                headphoneController.setRoutingMode(if (enabled) HeadphoneRoutingMode.SINGLE_POINT_BYPASS else HeadphoneRoutingMode.MULTIPOINT)
            }
        },
        onPowerConstraintsChanged = {
            scope.launch { evaluatePowerAndReemitCapabilities() }
        }
    )

    fun start(hubMode: Boolean = settingsStore.resolveIsHubRole(), backpackMode: Boolean = false) {
        isDestroyed = false
        isBackpackMode = backpackMode
        val priority = settingsStore.connectionPriority.value
        val btLowPowerOnlyOnStartup = priority == ConnectionPriority.BLUETOOTH_LOW_POWER

        _health.value = _health.value.copy(
            isStarted = true,
            isHubRole = hubMode,
            isBackpackMode = backpackMode,
            isBluetoothPausedOnHotspot = false,
            localIpv4 = lanTransport.getPrimaryLocalIpv4(),
            isBluetoothEnabled = bluetoothTransport.isBluetoothEnabled()
        )

        val savedModules = settingsStore.powerModules.value
        val savedCalibration = settingsStore.audioCalibration.value
        val savedRoutingMode = settingsStore.headphoneRoutingMode.value
        val savedMac = settingsStore.savedHeadphoneMac.value

        powerTaskGateMonitor.start()
        clipboardAndQuickShareManager.start()
        val effectiveRole = if (hubMode) TopologyMode.HOST else TopologyMode.RECEIVER

        if (btLowPowerOnlyOnStartup) {
            // Respect Bluetooth preference: do NOT start Wi-Fi Direct or hotspot proxy in the background.
            bluetoothTransport.start()
            bleRoleBeaconManager.startAdvertisingRole(
                localDeviceId = localDeviceId,
                localDeviceName = localDeviceName,
                role = effectiveRole,
                isTablet = settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
            )
            wifiDirectTransport.stop()
        } else {
            lanTransport.start(hubMode, settingsStore.topologyMode.value)
            wifiDirectTransport.start()
            wifiDirectTransport.registerDnsSdRoleService(localDeviceId, localDeviceName, effectiveRole)
            internetProxyServer.start()
            // When Wi-Fi is preferred, never rely on Bluetooth; only passively observe if BT is already enabled.
            if (bluetoothTransport.isBluetoothEnabled() && bluetoothTransport.hasConnectPermission()) {
                bluetoothTransport.start()
                bleRoleBeaconManager.startAdvertisingRole(
                    localDeviceId = localDeviceId,
                    localDeviceName = localDeviceName,
                    role = effectiveRole,
                    isTablet = settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
                )
            }
        }

        backpackManager.startWatchdogs()
        backpackManager.initializeModules(savedModules)
        backpackManager.setSpeakerFirewallEnabled(settingsStore.backpackSpeakerFirewallEnabled.value)
        backpackManager.setBackpackMode(backpackMode, broadcastToPeers = false)
        audioEngine.attachToRouter()
        audioEngine.applyCalibrationSettings(
            actionDelayMs = savedCalibration.actionDelayMs,
            masterSpeakerDelayMs = savedCalibration.masterSpeakerDelayMs,
            perDeviceOffsetMap = savedCalibration.perDeviceOffsetMap
        )
        audioEngine.setLocalSpeakerMonitorEnabled(settingsStore.localSpeakerMonitorEnabled.value)
        audioEngine.setAudioQualityPreset(settingsStore.audioQualityPreset.value)
        audioEngine.setAudioEqPreset(settingsStore.audioEqPreset.value)
        audioEngine.setEngineEnabled(true)
        headphoneController.start()
        headphoneController.setRoutingMode(savedRoutingMode)
        if (savedMac.isNotBlank()) headphoneController.selectTargetHeadphone(savedMac)
        telecomBridge.start()
        telecomBridge.setTruecallerHarvesterEnabled(savedModules.isTruecallerScraperEnabled)
        telecomBridge.setSelectedSimSlotIndex(settingsStore.preferredOutgoingSimSlot.value)
        personalDataSyncManager.start()
        personalDataSyncManager.setSmsSyncEnabled(true)
        personalDataSyncManager.setSelectedSimSlotIndex(settingsStore.preferredOutgoingSimSlot.value)
        CallNotificationListener.onNotificationCallback = { pkt ->
            if (pkt.isRemoved || notificationFilterManager.shouldForwardNotification(pkt.packageName)) {
                sendPacket(pkt.copy(sourceDeviceId = localDeviceId))
            }
        }
        fileAndStreamServer.setModuleEnabled(true)
        fileAndStreamServer.setRequireFileAcceptConfirmation(settingsStore.requireFileAcceptConfirmation.value)
        fileAndStreamServer.setLanHttpPortalEnabled(settingsStore.lanHttpPortalEnabled.value)
        scope.launch(Dispatchers.IO) {
            audioAccessoryCoordinator.start()
            desktopPresentationManager.startMonitoring()
            offlineMeshCoordinator.start()
            featureModuleRegistry.startAll()
        }

        observeSubStates()
        startHeartbeatLoop()
        startWatchdogLoop()
        networkTelemetrySampler.start(
            peersProvider = { _peers.value },
            wsHostActiveProvider = { remoteScreenHost.state.value.isHosting },
            wsHostClientsProvider = { remoteScreenHost.state.value.connectedClients },
            wsViewerConnectedProvider = { nativeRemoteViewer.state.value.isConnected },
            txPacketsProvider = { txPacketCounter.get() },
            rxPacketsProvider = { rxPacketCounter.get() },
            activeFileTransferBytesProvider = {
                fileAndStreamServer.state.value.transferRecords.sumOf { it.bytesTransferred.coerceAtLeast(0L) }
            }
        )
        refreshHealthInternal(
            if (btLowPowerOnlyOnStartup) "Bluetooth Low-Power Mode active (Wi-Fi & HTTP port 45457 dormant)"
            else "Hybrid transports active"
        )
    }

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

    fun stop() {
        flushLifecycleSignalAndCloseStreams(
            signal = PeerLifecycleSignal.PEER_SERVICE_STOPPED,
            targetPeerId = null,
            reason = "Service stopped"
        )
        wifiQuiesceJob?.cancel()
        wifiQuiesceJob = null
        signalMonitor.unregister()
        networkTelemetrySampler.stop()
        watchdogHealer.cancelAll()
        stateCollectorsJob?.cancel()
        stateCollectorsJob = null
        CallNotificationListener.onNotificationCallback = null
        qrPairingManager.stopCameraQrScanner()
        universalCastEngine.stopAll()
        clipboardAndQuickShareManager.stop()
        powerTaskGateMonitor.stop()
        internetProxyServer.stop()
        fileAndStreamServer.stopServer()
        personalDataSyncManager.stop()
        telecomBridge.stop()
        headphoneController.stop()
        audioAccessoryCoordinator.stop()
        remoteScreenHost.stopHosting()
        nativeRemoteViewer.disconnect(keepViewerOpen = false)
        desktopPresentationManager.stopMonitoring()
        offlineMeshCoordinator.stop()
        try {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(1_500L) {
                    featureModuleRegistry.stopAll()
                }
            }
        } catch (_: Throwable) {
        }
        backpackManager.stopWatchdogs()
        hotspotCoordinator.stopAllTethering("Service stopped")
        lanTransport.stop()
        wifiDirectTransport.stop()
        bleRoleBeaconManager.stopScanning()
        bluetoothTransport.stop()
        isScanningActive = false
        activePendingPairing = null
        pendingQrBtTargetDeviceId = null
        pendingQrBtTargetName = null
        pendingQrBtTargetPsm = 0
        pendingOutboundPairIntents.clear()
        authenticatedPeers.clear()
        _negotiatedProfiles.value = emptyMap()
        _connectingPeerId.value = null
        peerMap.clear()
        _peers.value = emptyList()
        _health.value = TransportHealthState(isStarted = false, localDeviceId = localDeviceId, lastWatchdogNote = "Stopped")
    }

    fun destroy() {
        isDestroyed = true
        CallNotificationListener.onNotificationCallback = null
        qrPairingManager.stopCameraQrScanner()
        notificationFilterManager.destroy()
        fileAndStreamServer.destroy()
        personalDataSyncManager.destroy()
        telecomBridge.destroy()
        voiceAnnouncementEngine.destroy()
        headphoneController.destroy()
        walkieTalkieController.destroy()
        tempNearbyEngine.stopAll()
        audioEngine.release()
        packetCoordinator.destroy()
        stop()
        featureModuleRegistry.clear()
        scope.cancel()
    }

    /**
     * Registers a [BridgeFeatureModule] dynamically with [featureModuleRegistry].
     * If the router is already started and the module is enabled, starts it on [scope].
     */
    fun registerFeatureModule(module: BridgeFeatureModule): BridgeFeatureModule? {
        val previous = featureModuleRegistry.register(module)
        if (_health.value.isStarted) {
            scope.launch(Dispatchers.IO) {
                previous?.onStop()
                if (module.isEnabled) {
                    module.onStart()
                }
            }
        }
        return previous
    }

    /**
     * Unregisters the [BridgeFeatureModule] identified by [moduleId] and stops it if active.
     */
    fun unregisterFeatureModule(moduleId: String): BridgeFeatureModule? {
        val removed = featureModuleRegistry.unregister(moduleId)
        if (removed != null && _health.value.isStarted) {
            scope.launch(Dispatchers.IO) {
                removed.onStop()
            }
        }
        return removed
    }

    /**
     * Updates the enabled state of a registered [BridgeFeatureModule] and syncs its lifecycle
     * when the router is started.
     */
    fun setFeatureModuleEnabled(moduleId: String, enabled: Boolean): Boolean {
        val updated = featureModuleRegistry.setModuleEnabled(moduleId, enabled)
        if (updated && _health.value.isStarted) {
            val module = featureModuleRegistry.get(moduleId)
            if (module != null) {
                scope.launch(Dispatchers.IO) {
                    if (enabled) module.onStart() else module.onStop()
                }
            }
        }
        return updated
    }

    /**
     * Applies a map of module toggle states to all matching registered [BridgeFeatureModule]s.
     */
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

    fun setRole(hubMode: Boolean) {
        val effectiveRole = if (hubMode) TopologyMode.HOST else TopologyMode.RECEIVER
        val preferBtOnly = settingsStore.connectionPriority.value == ConnectionPriority.BLUETOOTH_LOW_POWER
        scope.launch(Dispatchers.IO) {
            if (!preferBtOnly) {
                if (lanTransport.isRunning) {
                    lanTransport.updateRoleFilter(hubMode, effectiveRole)
                } else {
                    lanTransport.start(hubMode, effectiveRole)
                }
                wifiDirectTransport.start()
                wifiDirectTransport.registerDnsSdRoleService(localDeviceId, localDeviceName, effectiveRole)
            } else {
                // Bluetooth preference: never keep Wi-Fi Direct active in the background
                wifiDirectTransport.stop()
                if (lanTransport.isRunning) {
                    lanTransport.updateRoleFilter(hubMode, effectiveRole)
                }
            }
            if (bluetoothTransport.isBluetoothEnabled()) {
                bleRoleBeaconManager.startAdvertisingRole(
                    localDeviceId = localDeviceId,
                    localDeviceName = localDeviceName,
                    role = effectiveRole,
                    isTablet = settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
                )
            }
        }
        cachedCapabilities = null
        _health.value = _health.value.copy(isHubRole = hubMode)
        refreshHealthInternal(if (hubMode) "Switched to Host role" else "Switched to Receiver role")
    }

    fun connectLanPeer(peer: DiscoveredLanPeer) {
        clearPeerForgotten(peer.deviceId)
        clearDormantStoppedPeer(peer.deviceId)
        _connectingPeerId.value = peer.deviceId.ifBlank { peer.host }
        scheduleConnectingPeerWatchdog(peer.deviceId.ifBlank { peer.host })
        scope.launch(Dispatchers.IO) {
            if (!lanTransport.isRunning) {
                lanTransport.start(_health.value.isHubRole, settingsStore.topologyMode.value)
            }
            ensureFileServerStarted()
            lanTransport.connectToHost(peer.host, peer.tcpPort, expectedPeerId = peer.deviceId)
            refreshHealthInternal("Connecting to ${peer.deviceName} (${peer.host})...")
        }
    }

    fun setBackpackMode(enabled: Boolean) {
        backpackManager.setBackpackMode(enabled, broadcastToPeers = true)
        refreshHealthInternal(if (enabled) "Backpack Mode armed" else "Backpack Mode disarmed")
    }

    fun getActiveBtAudioStreams(): Map<String, Pair<InputStream, OutputStream>> = activeBtAudioStreams.toMap()

    fun sendBtAudioFrame(framedPayload: ByteArray, allowedPeerIds: Set<String>? = null): Boolean {
        if (activeBtAudioStreams.isEmpty()) return false
        var sentAny = false
        activeBtAudioStreams.forEach { (peerKey, pair) ->
            if (allowedPeerIds != null && allowedPeerIds.isNotEmpty() && !allowedPeerIds.contains(peerKey)) return@forEach
            val ok = runCatching {
                synchronized(pair.second) {
                    pair.second.write(framedPayload)
                    pair.second.flush()
                }
                true
            }.getOrDefault(false)
            if (ok) {
                sentAny = true
                networkTelemetrySampler.recordTransportBytes(txDeltaBytes = framedPayload.size.toLong())
            } else {
                activeBtAudioStreams.remove(peerKey)
            }
        }
        return sentAny
    }

    private data class QueuedWakeCommand(
        val packet: ControlPacket,
        val targetDeviceId: String?,
        val preferLowPowerBt: Boolean,
        val enqueuedAtMs: Long = System.currentTimeMillis()
    )

    private val pendingWakeCommandQueue = ArrayDeque<QueuedWakeCommand>()
    private val wakeQueueLock = Any()

    private fun isWakeEligibleCommand(packet: ControlPacket): Boolean = when (packet) {
        is ControlPacket.CallActionCommand,
        is ControlPacket.SendSmsCommand,
        is ControlPacket.DataSyncRequest,
        is ControlPacket.DeltaSyncRequestPacket,
        is ControlPacket.NotificationActionCommand,
        is ControlPacket.NotificationDismissCommand -> true
        is ControlPacket.BtFileListPacket -> packet.listing == null
        is ControlPacket.BtSmallFileTransferPacket -> packet.isDownloadRequest
        else -> false
    }

    fun wakeAndReconnectDefaultPeer(preferredPeerId: String? = null): Boolean {
        if (isDestroyed) return false
        val savedList = settingsStore.savedPeers.value
        if (savedList.isEmpty()) return false
        val targetRecord = preferredPeerId?.takeIf { it.isNotBlank() }?.let { id ->
            savedList.firstOrNull { it.deviceId == id }
        } ?: settingsStore.resolvePrimarySavedPeer() ?: return false

        var wokeAny = false
        if (targetRecord.btMac.isNotBlank() && !_health.value.isBluetoothPausedOnHotspot) {
            runCatching {
                if (!bluetoothTransport.isRunning) bluetoothTransport.start()
                bluetoothTransport.connectToDevice(targetRecord.btMac)
                wokeAny = true
            }
        }
        val savedIp = targetRecord.lastIp
        if (!savedIp.isNullOrBlank()) {
            runCatching {
                if (!lanTransport.isRunning) {
                    lanTransport.start(_health.value.isHubRole, settingsStore.topologyMode.value)
                }
                ensureFileServerStarted()
                lanTransport.connectToHost(
                    host = savedIp,
                    port = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                    expectedPeerId = targetRecord.deviceId
                )
                wokeAny = true
            }
        }
        if (wokeAny && !isDestroyed) {
            refreshHealthInternal("Waking ${targetRecord.customName ?: targetRecord.deviceId}...")
        }
        return wokeAny
    }

    fun sendHeartbeatPulseNow(preferredPeerId: String? = null): Boolean {
        val pulseSent = sendPacket(
            ControlPacket.HeartbeatPacket(
                state = getLocalPeerSnapshot(),
                sentAtEpochMs = System.currentTimeMillis()
            ),
            targetDeviceId = preferredPeerId?.takeIf { it.isNotBlank() }
        )
        val woke = if (!pulseSent) {
            wakeAndReconnectDefaultPeer(preferredPeerId)
        } else {
            false
        }
        if (pulseSent) {
            refreshHealthInternal("Heartbeat keep-alive pulse sent")
        }
        return pulseSent || woke
    }

    fun flushPendingWakeCommands(connectedPeerId: String? = null) {
        val now = System.currentTimeMillis()
        val toSend = mutableListOf<QueuedWakeCommand>()
        val remainingCount: Int
        synchronized(wakeQueueLock) {
            val iterator = pendingWakeCommandQueue.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (now - item.enqueuedAtMs > WAKE_COMMAND_TTL_MS) {
                    iterator.remove()
                } else if (connectedPeerId == null || item.targetDeviceId.isNullOrBlank() || item.targetDeviceId == connectedPeerId) {
                    toSend.add(item)
                    iterator.remove()
                }
            }
            remainingCount = pendingWakeCommandQueue.size
        }
        if (toSend.isNotEmpty()) {
            var delivered = 0
            for (cmd in toSend) {
                if (sendPacketDirectInternal(cmd.packet, cmd.targetDeviceId ?: connectedPeerId, cmd.preferLowPowerBt)) {
                    delivered++
                }
            }
            activityLogStore.log(
                ActivityLogCategory.HEALS,
                "Queue flushed",
                "Dispatched $delivered/${toSend.size} queued task(s) after wake",
                isError = delivered == 0
            )
        }
        _health.value = _health.value.copy(pendingWakeCommandCount = remainingCount)
    }

    fun pendingWakeCommandCountForTest(): Int = synchronized(wakeQueueLock) { pendingWakeCommandQueue.size }

    internal fun dormantStoppedPeersForTest(): Set<String> = dormantStoppedPeers.toSet()

    private fun sendPacketDirectInternal(packet: ControlPacket, targetDeviceId: String? = null, preferLowPowerBt: Boolean = false): Boolean {
        val forceBt = preferLowPowerBt ||
            packet is ControlPacket.HeartbeatBurstPing ||
            packet is ControlPacket.HotspotWakeCommand ||
            packet is ControlPacket.HotspotPasswordRequestPacket ||
            packet is ControlPacket.HotspotPasswordResponsePacket
        val sent = if (forceBt) {
            bluetoothTransport.sendPacket(targetDeviceId, packet) || lanTransport.sendPacket(targetDeviceId, packet)
        } else {
            lanTransport.sendPacket(targetDeviceId, packet) || bluetoothTransport.sendPacket(targetDeviceId, packet)
        }
        if (sent) txPacketCounter.incrementAndGet()
        return sent
    }

    fun sendPacket(packet: ControlPacket, targetDeviceId: String? = null, preferLowPowerBt: Boolean = false): Boolean {
        if (isDestroyed) return false
        if (isExpressPriorityPacket(packet)) {
            lastExpressPacketEpochMs.set(System.currentTimeMillis())
        }
        if (packet !is ControlPacket.HeartbeatPacket && packet !is ControlPacket.HeartbeatBurstPing && packet !is ControlPacket.ClockPingPong) {
            idlePowerController.notifyUserActivity()
        }
        val isMainThread = runCatching {
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        }.getOrDefault(false)
        if (isMainThread) {
            if (peerMap.isEmpty()) {
                // No live sockets connected: enqueue wake-eligible commands synchronously (pure in-memory)
                // and offload radio reconnect onto IO so Main Thread never blocks on sockets.
                val queued = enqueueWakeCommandIfEligible(packet, targetDeviceId, preferLowPowerBt)
                if (queued) {
                    scope.launch(Dispatchers.IO) {
                        if (!isDestroyed) runCatching { wakeAndReconnectDefaultPeer(targetDeviceId) }
                    }
                }
                return queued
            }
            scope.launch(Dispatchers.IO) {
                if (!isDestroyed) {
                    runCatching { sendPacketInternalWithWakeFallback(packet, targetDeviceId, preferLowPowerBt) }
                }
            }
            return true
        }
        return sendPacketInternalWithWakeFallback(packet, targetDeviceId, preferLowPowerBt)
    }

    private fun enqueueWakeCommandIfEligible(
        packet: ControlPacket,
        targetDeviceId: String?,
        preferLowPowerBt: Boolean
    ): Boolean {
        if (!settingsStore.wakeOnDemandCommandsEnabled.value ||
            !isWakeEligibleCommand(packet) ||
            settingsStore.savedPeers.value.isEmpty()
        ) {
            return false
        }
        val now = System.currentTimeMillis()
        val queueSize: Int
        synchronized(wakeQueueLock) {
            pendingWakeCommandQueue.removeAll { now - it.enqueuedAtMs > WAKE_COMMAND_TTL_MS }
            if (pendingWakeCommandQueue.size >= MAX_WAKE_QUEUE_SIZE) {
                pendingWakeCommandQueue.removeFirst()
            }
            pendingWakeCommandQueue.addLast(QueuedWakeCommand(packet, targetDeviceId, preferLowPowerBt, now))
            queueSize = pendingWakeCommandQueue.size
        }
        _health.value = _health.value.copy(pendingWakeCommandCount = queueSize)
        activityLogStore.log(
            ActivityLogCategory.HEALS,
            "Queued task for wake",
            "Queued ${packet::class.simpleName} ($queueSize pending)"
        )
        return true
    }

    private fun sendPacketInternalWithWakeFallback(
        packet: ControlPacket,
        targetDeviceId: String?,
        preferLowPowerBt: Boolean
    ): Boolean {
        if (isDestroyed) return false
        val sent = sendPacketDirectInternal(packet, targetDeviceId, preferLowPowerBt)
        if (!sent && enqueueWakeCommandIfEligible(packet, targetDeviceId, preferLowPowerBt)) {
            wakeAndReconnectDefaultPeer(targetDeviceId)
            return true
        }
        return sent
    }

    fun escalateToWifiDirect() {
        scope.launch(Dispatchers.IO) {
            if (!lanTransport.isRunning) lanTransport.start(_health.value.isHubRole)
            ensureFileServerStarted()
            internetProxyServer.start()
            wifiDirectTransport.start()
            val connectedBtPeers = bluetoothTransport.connectedControlPeers()
            if (connectedBtPeers.isNotEmpty()) {
                autoBootstrapWifiDirectOverBt(connectedBtPeers.first())
            } else if (_health.value.isHubRole) {
                wifiDirectTransport.createGroupOnDemand()
            } else {
                wifiDirectTransport.discoverPeers()
            }
            refreshHealthInternal("Escalating link to Wi-Fi Direct P2P...")
        }
    }

    /**
     * Automatically bootstraps a high-speed Wi-Fi Direct P2P link over an active Bluetooth connection:
     * - First tries a fast LAN/Hotspot TCP probe if the peer already advertised an IP.
     * - Deterministically elects one side (Hub role or lexicographically higher `localDeviceId`) as
     *   the autonomous Wi-Fi Direct Group Owner, creates the 5GHz/Auto P2P group, and sends the
     *   encrypted [ControlPacket.P2pGroupCredentialPacket] over Bluetooth so the companion joins
     *   without any user prompt.
     */
    private val manualBluetoothPinnedPeers = ConcurrentHashMap<String, Long>()
    private val lastSameWifiAutoUpgradeAttemptMs = ConcurrentHashMap<String, Long>()

    internal fun isSameIpv4Subnet(ipA: String?, ipB: String?): Boolean {
        val a = ipA?.trim().orEmpty()
        val b = ipB?.trim().orEmpty()
        if (a.isBlank() || b.isBlank()) return false
        if (a.startsWith("127.") || b.startsWith("127.")) return false
        val partsA = a.split(".")
        val partsB = b.split(".")
        if (partsA.size != 4 || partsB.size != 4) return false
        return partsA[0] == partsB[0] && partsA[1] == partsB[1] && partsA[2] == partsB[2]
    }

    /**
     * Instantly switches [peerId] (or the active connected peer if null) from Bluetooth to high-speed Wi-Fi:
     * 1. Clears any manual Bluetooth-only pin for this peer.
     * 2. Checks if the peer is already reachable on the same Wi-Fi LAN (via UDP/NSD discovery or same /24 subnet)
     *    and exchanges live LAN IPv4 via [ControlPacket.TransportSwitchCommand] for sub-second TCP handover.
     * 3. If not on the same Wi-Fi (or [preferWifiDirect] is true), initiates a bidirectional Wi-Fi Direct
     *    handover where EITHER device (Host or Receiver) can trigger immediate P2P group creation & join.
     */
    fun switchPeerToWifi(
        peerId: String? = null,
        preferWifiDirect: Boolean = false,
        reason: String = "manual"
    ): Boolean {
        val resolvedPeerId = peerId?.takeIf { it.isNotBlank() }
            ?: peerMap.keys.firstOrNull()
            ?: settingsStore.resolvePrimarySavedPeer()?.deviceId
            ?: return false

        manualBluetoothPinnedPeers.remove(resolvedPeerId)
        val existingPeer = peerMap[resolvedPeerId]
        if (existingPeer != null &&
            !existingPeer.ipAddress.isNullOrBlank() &&
            lanTransport.hasPeer(resolvedPeerId) &&
            (!preferWifiDirect || existingPeer.activeTransport == TransportType.WIFI_DIRECT)
        ) {
            refreshHealthInternal("Wi-Fi link already active (${existingPeer.ipAddress})")
            return true
        }

        if (!lanTransport.isRunning) {
            lanTransport.start(_health.value.isHubRole, settingsStore.topologyMode.value)
        }
        ensureFileServerStarted()
        internetProxyServer.start()
        wifiDirectTransport.start()
        lanTransport.broadcastDiscoveryBeaconOnce()

        val localLanIp = lanTransport.getPrimaryLocalIpv4().orEmpty()
        val discoveredLan = lanTransport.discoveredLanPeers.value.firstOrNull { it.deviceId == resolvedPeerId }
        val savedPeer = settingsStore.getSavedPeer(resolvedPeerId)
        val sameSubnetSavedIp = savedPeer?.lastIp?.takeIf { isSameIpv4Subnet(localLanIp, it) }
        val targetLanIp = if (!preferWifiDirect) discoveredLan?.host ?: sameSubnetSavedIp else null
        val targetLanPort = discoveredLan?.tcpPort ?: LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT

        val targetTransport = if (preferWifiDirect || targetLanIp.isNullOrBlank()) {
            TransportType.WIFI_DIRECT
        } else {
            TransportType.LAN_MDNS
        }

        val switchCmd = ControlPacket.TransportSwitchCommand(
            requesterDeviceId = localDeviceId,
            requesterDeviceName = localDeviceName,
            targetTransport = targetTransport,
            requesterLanIp = localLanIp,
            requesterTcpPort = lanTransport.getBoundTcpPort(),
            requesterHttpPort = fileAndStreamServer.getListeningPort(),
            preferWifiDirect = preferWifiDirect,
            reason = reason
        )
        sendPacket(switchCmd, targetDeviceId = resolvedPeerId, preferLowPowerBt = true)

        if (!preferWifiDirect && !targetLanIp.isNullOrBlank()) {
            refreshHealthInternal("Switching ${existingPeer?.deviceName ?: resolvedPeerId} to Same Wi-Fi ($targetLanIp)...")
            lanTransport.connectToHost(
                host = targetLanIp,
                port = targetLanPort,
                expectedPeerId = resolvedPeerId
            )
            // Fast 2.5s watchdog: if Same-Wi-Fi TCP doesn't establish (e.g. client isolation / different AP),
            // automatically escalate to bidirectional Wi-Fi Direct P2P without requiring a second tap.
            scope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(2_500L)
                val peerNow = peerMap[resolvedPeerId]
                val hasWifiNow = lanTransport.hasPeer(resolvedPeerId) || !peerNow?.ipAddress.isNullOrBlank()
                if (!hasWifiNow && !manualBluetoothPinnedPeers.containsKey(resolvedPeerId)) {
                    val p2pCmd = switchCmd.copy(
                        targetTransport = TransportType.WIFI_DIRECT,
                        preferWifiDirect = true,
                        reason = "${reason}_lan_fallback"
                    )
                    sendPacket(p2pCmd, targetDeviceId = resolvedPeerId, preferLowPowerBt = true)
                    autoBootstrapWifiDirectOverBt(resolvedPeerId)
                }
            }
            return true
        }

        refreshHealthInternal("Switching ${existingPeer?.deviceName ?: resolvedPeerId} to Wi-Fi Direct...")
        autoBootstrapWifiDirectOverBt(resolvedPeerId)
        return true
    }

    /**
     * Instantly switches [peerId] (or active connected peer) back to low-power Bluetooth RFCOMM
     * without disconnecting the peer session, and pins the peer against automatic Same-Wi-Fi bounce-back
     * until the user taps "Switch to Wi-Fi" or Chat auto-switches for a file transfer.
     */
    fun switchPeerToBluetooth(
        peerId: String? = null,
        reason: String = "manual"
    ): Boolean {
        val resolvedPeerId = peerId?.takeIf { it.isNotBlank() }
            ?: peerMap.keys.firstOrNull()
            ?: settingsStore.resolvePrimarySavedPeer()?.deviceId
            ?: return false

        manualBluetoothPinnedPeers[resolvedPeerId] = System.currentTimeMillis()
        val switchCmd = ControlPacket.TransportSwitchCommand(
            requesterDeviceId = localDeviceId,
            requesterDeviceName = localDeviceName,
            targetTransport = TransportType.BLUETOOTH_RFCOMM,
            reason = reason
        )
        sendPacket(switchCmd, targetDeviceId = resolvedPeerId, preferLowPowerBt = false)

        scope.launch(Dispatchers.IO) {
            if (!bluetoothTransport.isRunning) {
                bluetoothTransport.start()
            }
            val savedMac = settingsStore.getSavedPeer(resolvedPeerId)?.btMac
                ?: bluetoothTransport.getPeerMacAddress(resolvedPeerId)
            if (!bluetoothTransport.hasPeer(resolvedPeerId) && !savedMac.isNullOrBlank()) {
                bluetoothTransport.connectToDevice(savedMac)
                var waitedMs = 0L
                while (waitedMs < 5_000L && !bluetoothTransport.hasPeer(resolvedPeerId)) {
                    kotlinx.coroutines.delay(250L)
                    waitedMs += 250L
                }
            }

            if (bluetoothTransport.hasPeer(resolvedPeerId) || !savedMac.isNullOrBlank()) {
                lanTransport.disconnectPeer(resolvedPeerId)
                val otherWifiDirectPeers = peerMap.values.any {
                    it.deviceId != resolvedPeerId && it.activeTransport == TransportType.WIFI_DIRECT
                }
                if (!otherWifiDirectPeers && !radioLeaseManager.hasActiveWifiDataLease()) {
                    qrPairingManager.releaseClientWifiDirectCallback()
                    wifiDirectTransport.stopPeerDiscovery()
                    lanTransport.pauseIdleDiscovery()
                }
                peerMap[resolvedPeerId]?.let { existing ->
                    peerMap[resolvedPeerId] = existing.copy(
                        activeTransport = TransportType.BLUETOOTH_RFCOMM,
                        ipAddress = null,
                        lastSeenEpochMs = System.currentTimeMillis()
                    )
                    publishPeersInternal()
                }
                refreshHealthInternal("Switched ${peerMap[resolvedPeerId]?.deviceName ?: resolvedPeerId} to Bluetooth")
            } else {
                refreshHealthInternal("Pair Bluetooth first to switch ${peerMap[resolvedPeerId]?.deviceName ?: resolvedPeerId} to Bluetooth")
            }
        }
        return true
    }

    /**
     * Handles a bidirectional [ControlPacket.TransportSwitchCommand] sent from ANY connected peer
     * (Host, Receiver, or Simultaneous) to switch immediately between Bluetooth, Same-Wi-Fi LAN,
     * and Wi-Fi Direct.
     */
    internal fun handleIncomingTransportSwitchCommand(
        peerKey: String,
        btAddress: String?,
        cmd: ControlPacket.TransportSwitchCommand
    ) {
        val canonicalId = cmd.requesterDeviceId.ifBlank { peerKey }
        if (canonicalId.isBlank()) return

        when (cmd.targetTransport) {
            TransportType.BLUETOOTH_RFCOMM, TransportType.BLE_GATT -> {
                manualBluetoothPinnedPeers[canonicalId] = System.currentTimeMillis()
                scope.launch(Dispatchers.IO) {
                    if (!bluetoothTransport.isRunning) bluetoothTransport.start()
                    val mac = btAddress?.takeIf { it.isNotBlank() }
                        ?: settingsStore.getSavedPeer(canonicalId)?.btMac
                        ?: bluetoothTransport.getPeerMacAddress(canonicalId)
                    if (!bluetoothTransport.hasPeer(canonicalId) && !mac.isNullOrBlank()) {
                        bluetoothTransport.connectToDevice(mac)
                        var waitedMs = 0L
                        while (waitedMs < 4_500L && !bluetoothTransport.hasPeer(canonicalId)) {
                            kotlinx.coroutines.delay(250L)
                            waitedMs += 250L
                        }
                    }
                    if (bluetoothTransport.hasPeer(canonicalId)) {
                        lanTransport.disconnectPeer(canonicalId)
                        peerMap[canonicalId]?.let { existing ->
                            peerMap[canonicalId] = existing.copy(
                                activeTransport = TransportType.BLUETOOTH_RFCOMM,
                                ipAddress = null,
                                lastSeenEpochMs = System.currentTimeMillis()
                            )
                            publishPeersInternal()
                        }
                        refreshHealthInternal("${cmd.requesterDeviceName.ifBlank { canonicalId }} switched link to Bluetooth")
                    }
                }
            }

            TransportType.LAN_MDNS, TransportType.WIFI_DIRECT, TransportType.HOTSPOT_AP -> {
                manualBluetoothPinnedPeers.remove(canonicalId)
                if (!lanTransport.isRunning) {
                    lanTransport.start(_health.value.isHubRole, settingsStore.topologyMode.value)
                }
                ensureFileServerStarted()
                internetProxyServer.start()
                wifiDirectTransport.start()

                val localLanIp = lanTransport.getPrimaryLocalIpv4().orEmpty()
                val sameSubnet = !cmd.preferWifiDirect &&
                    cmd.requesterLanIp.isNotBlank() &&
                    isSameIpv4Subnet(localLanIp, cmd.requesterLanIp)

                if (sameSubnet) {
                    refreshHealthInternal("Same Wi-Fi switch requested by ${cmd.requesterDeviceName.ifBlank { canonicalId }} (${cmd.requesterLanIp})")
                    lanTransport.connectToHost(
                        host = cmd.requesterLanIp,
                        port = cmd.requesterTcpPort.takeIf { it > 0 } ?: LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                        expectedPeerId = canonicalId
                    )
                    return
                }

                // Not on the same Wi-Fi (or Wi-Fi Direct explicitly requested):
                // Deterministically spin up P2P group immediately if we are the Group Owner (or fallback owner)
                // and push encrypted credentials right back over Bluetooth!
                refreshHealthInternal("Wi-Fi Direct switch requested by ${cmd.requesterDeviceName.ifBlank { canonicalId }}...")
                autoBootstrapWifiDirectOverBt(canonicalId, remoteRequestedSwitch = true)
            }

            else -> Unit
        }
    }

    /**
     * Automatically bootstraps a high-speed Wi-Fi Direct P2P link over an active Bluetooth connection:
     * - Deterministically elects one side (Hub role or lexicographically higher `localDeviceId`) as
     *   the autonomous Wi-Fi Direct Group Owner, creates the P2P group, and sends the
     *   encrypted [ControlPacket.P2pGroupCredentialPacket] over Bluetooth so the companion joins
     *   without any user prompt.
     * - When [remoteRequestedSwitch] is true and we are NOT the elected owner, gives the remote
     *   owner a short 2.2s window before taking over as fallback Group Owner so bidirectional switches
     *   never stall regardless of which side tapped first.
     */
    fun autoBootstrapWifiDirectOverBt(
        peerId: String,
        remoteRequestedSwitch: Boolean = false
    ) {
        if (peerId.isBlank()) return
        val existingPeer = peerMap[peerId]
        if (existingPeer != null && !existingPeer.ipAddress.isNullOrBlank() && lanTransport.hasPeer(peerId)) {
            return
        }
        if (!lanTransport.isRunning) {
            lanTransport.start(_health.value.isHubRole, settingsStore.topologyMode.value)
        }
        ensureFileServerStarted()
        internetProxyServer.start()
        wifiDirectTransport.start()

        val shouldBeGroupOwner = when {
            _health.value.isHubRole && existingPeer?.topologyMode == TopologyMode.RECEIVER -> true
            !_health.value.isHubRole && existingPeer?.topologyMode == TopologyMode.HOST -> false
            else -> localDeviceId >= peerId
        }

        if (shouldBeGroupOwner) {
            wifiDirectTransport.createGroupWithCredentials(
                onFailed = {
                    refreshHealthInternal("Wi-Fi Direct group creation unavailable — check Wi-Fi is enabled")
                }
            ) { ssid, passphrase, ownerIp ->
                val token = qrPairingManager.getOrCreateSessionAuthToken()
                val credPacket = ControlPacket.P2pGroupCredentialPacket(
                    hostDeviceId = localDeviceId,
                    hostDeviceName = localDeviceName,
                    ssid = ssid,
                    passphrase = passphrase,
                    groupOwnerIp = ownerIp.ifBlank { WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP },
                    controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                    httpPort = fileAndStreamServer.getListeningPort(),
                    sessionAuthToken = token
                )
                sendPacket(credPacket, targetDeviceId = peerId, preferLowPowerBt = true)
                refreshHealthInternal("Sent Wi-Fi Direct P2P credentials ($ssid) over Bluetooth")
            }
        } else {
            wifiDirectTransport.discoverPeers()
            val fallbackDelayMs = if (remoteRequestedSwitch) 2_200L else 3_000L
            scope.launch {
                kotlinx.coroutines.delay(fallbackDelayMs)
                val peerNow = peerMap[peerId]
                val hasTcpLink = lanTransport.hasPeer(peerId) || (!peerNow?.ipAddress.isNullOrBlank() && _health.value.tcpConnectedCount > 0)
                if (!hasTcpLink && bluetoothTransport.hasPeer(peerId) && !manualBluetoothPinnedPeers.containsKey(peerId)) {
                    wifiDirectTransport.createGroupWithCredentials { ssid, passphrase, ownerIp ->
                        val token = qrPairingManager.getOrCreateSessionAuthToken()
                        val credPacket = ControlPacket.P2pGroupCredentialPacket(
                            hostDeviceId = localDeviceId,
                            hostDeviceName = localDeviceName,
                            ssid = ssid,
                            passphrase = passphrase,
                            groupOwnerIp = ownerIp.ifBlank { WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP },
                            controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                            httpPort = fileAndStreamServer.getListeningPort(),
                            sessionAuthToken = token
                        )
                        sendPacket(credPacket, targetDeviceId = peerId, preferLowPowerBt = true)
                        refreshHealthInternal("Fallback: Sent Wi-Fi Direct P2P credentials ($ssid) over Bluetooth")
                    }
                }
            }
        }
    }

    /**
     * Joins an autonomous Wi-Fi Direct P2P group whose credentials arrived over Bluetooth,
     * then opens the encrypted TCP control channel and HTTP file server link automatically.
     */
    internal fun handleIncomingP2pGroupCredential(
        peerKey: String,
        btAddress: String?,
        packet: ControlPacket.P2pGroupCredentialPacket
    ) {
        val canonicalId = packet.hostDeviceId.ifBlank { peerKey }
        if (packet.ssid.isBlank() || packet.passphrase.isBlank()) return
        manualBluetoothPinnedPeers.remove(canonicalId)
        if (!lanTransport.isRunning) {
            lanTransport.start(_health.value.isHubRole, settingsStore.topologyMode.value)
        }
        ensureFileServerStarted()
        internetProxyServer.start()

        val qrCompatPayload = ControlPacket.QrPairingPayload(
            deviceId = canonicalId,
            deviceName = packet.hostDeviceName.ifBlank { peerMap[canonicalId]?.deviceName ?: canonicalId },
            wifiDirectSsid = packet.ssid,
            wifiDirectPassphrase = packet.passphrase,
            groupOwnerIp = packet.groupOwnerIp.ifBlank { WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP },
            controlPort = if (packet.controlPort > 0) packet.controlPort else LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
            sessionAuthToken = packet.sessionAuthToken
        )

        qrPairingManager.joinScannedWifiDirectGroup(
            payload = qrCompatPayload,
            onGroupJoined = { ownerIp, port ->
                lanTransport.connectToHost(host = ownerIp, port = port, expectedPeerId = canonicalId)
                packetCoordinator.upsertDiscoveredPeer(
                    peerId = canonicalId,
                    host = ownerIp,
                    tcpPort = port,
                    transport = TransportType.WIFI_DIRECT
                )
                refreshHealthInternal("Auto-elevated Bluetooth to Wi-Fi Direct P2P ($ownerIp)")
            },
            onFailed = { reason ->
                refreshHealthInternal("Wi-Fi Direct join failed: $reason")
            }
        )
    }

    /**
     * Standalone Wi-Fi Direct P2P connection initiator when Bluetooth is not used.
     * Starts P2P DNS-SD advertisement, peer discovery, and autonomous group negotiation.
     */
    fun initiateStandaloneWifiDirectConnect(): Boolean {
        startWifiDiscoveryScan()
        val discoveredP2p = wifiDirectTransport.discoveredPeers.value
        if (discoveredP2p.isNotEmpty()) {
            val firstPeer = discoveredP2p.first()
            val intent = if (_health.value.isHubRole) {
                WifiDirectTransport.HUB_GROUP_OWNER_INTENT
            } else {
                WifiDirectTransport.COMPANION_GROUP_OWNER_INTENT
            }
            wifiDirectTransport.connectToWifiP2pPeer(firstPeer.deviceAddress, intent)
            refreshHealthInternal("Connecting standalone Wi-Fi Direct to ${firstPeer.deviceName}...")
        } else {
            wifiDirectTransport.createGroupWithCredentials { ssid, passphrase, ownerIp ->
                val token = qrPairingManager.getOrCreateSessionAuthToken()
                val credPacket = ControlPacket.P2pGroupCredentialPacket(
                    hostDeviceId = localDeviceId,
                    hostDeviceName = localDeviceName,
                    ssid = ssid,
                    passphrase = passphrase,
                    groupOwnerIp = ownerIp.ifBlank { WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP },
                    controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                    httpPort = fileAndStreamServer.getListeningPort(),
                    sessionAuthToken = token
                )
                bluetoothTransport.connectedControlPeers().forEach { btPeer ->
                    sendPacket(credPacket, targetDeviceId = btPeer, preferLowPowerBt = true)
                }
                refreshHealthInternal("Standalone Wi-Fi Direct Group ready ($ssid @ $ownerIp)")
            }
        }
        return true
    }

    private val lastExpressPacketEpochMs = AtomicLong(0L)

    fun isExpressPriorityPacket(packet: ControlPacket): Boolean = when (packet) {
        is ControlPacket.CallEventPacket,
        is ControlPacket.CallActionCommand,
        is ControlPacket.MirroredNotificationPacket,
        is ControlPacket.NotificationActionCommand,
        is ControlPacket.NotificationDismissCommand,
        is ControlPacket.SendSmsCommand,
        is ControlPacket.SmsDeliveryUpdatePacket,
        is ControlPacket.ClipboardSyncPacket -> true
        else -> false
    }

    /**
     * Automatically synchronizes SMS conversations, Call History, Contacts, and active Notifications
     * as soon as a peer connection is verified so all tabs are populated immediately, while
     * staggering bulk sync payloads so Express-Lane packets (Calls, Notifications, Live SMS)
     * never experience head-of-line blocking on Bluetooth RFCOMM.
     */
    internal fun triggerAutoPersonalDataSyncOnConnect(peerId: String) {
        if (peerId.isBlank() || peerId.startsWith("bt-") || peerId.startsWith("lan-")) return
        personalDataSyncManager.setActivePeerId(peerId)
        replayActiveNotificationsToPeer(peerId)
        scope.launch {
            kotlinx.coroutines.delay(150L)
            if (System.currentTimeMillis() - lastExpressPacketEpochMs.get() < 400L) {
                kotlinx.coroutines.delay(250L)
            }
            personalDataSyncManager.syncSmsThreadsToPeers()
            kotlinx.coroutines.delay(120L)
            if (System.currentTimeMillis() - lastExpressPacketEpochMs.get() < 400L) {
                kotlinx.coroutines.delay(250L)
            }
            personalDataSyncManager.syncCallHistoryToPeers()
            kotlinx.coroutines.delay(120L)
            personalDataSyncManager.syncContactsToPeers()
            kotlinx.coroutines.delay(80L)
            personalDataSyncManager.requestAllDataFromHost(DataSyncScope.ALL)
            sendPacket(
                ControlPacket.RemoteAppCatalogRequestPacket(requesterDeviceId = localDeviceId),
                targetDeviceId = peerId
            )
        }
    }

    internal fun handleRemotePermissionRequest(
        peerKey: String,
        packet: ControlPacket.RemotePermissionRequestPacket
    ) {
        cachedCapabilities = null
        sendHeartbeatPulseNow(peerKey)
        refreshHealthInternal("${packet.requesterName.ifBlank { "Companion" }} requested ${packet.permissionScope} access on this device")
    }

    fun queryLocalLaunchableApps(): List<RemoteAppEntry> = runCatching {
        val pm = context.packageManager
        val mainIntent = android.content.Intent(android.content.Intent.ACTION_MAIN, null).apply {
            addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        }
        val resolved = pm.queryIntentActivities(mainIntent, 0)
        resolved.asSequence()
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != context.packageName } ?: return@mapNotNull null
                val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault(pkg).ifBlank { pkg }
                val isSys = ((info.activityInfo?.applicationInfo?.flags ?: 0) and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                RemoteAppEntry(
                    packageName = pkg,
                    label = label,
                    category = if (isSys) "System" else "App",
                    isSystemApp = isSys
                )
            }
            .distinctBy { it.packageName }
            .sortedWith(compareBy<RemoteAppEntry> { it.isSystemApp }.thenBy { it.label.lowercase() })
            .take(80)
            .toList()
    }.getOrDefault(emptyList())

    internal fun handleRemoteAppCatalogRequest(peerKey: String) {
        scope.launch {
            val apps = queryLocalLaunchableApps()
            val target = peerKey.takeUnless { it.startsWith("bt-") || it.startsWith("lan-") }
            sendPacket(
                ControlPacket.RemoteAppCatalogResponsePacket(
                    hostDeviceId = localDeviceId,
                    apps = apps
                ),
                targetDeviceId = target
            )
        }
    }

    internal fun onRemoteAppCatalogReceived(apps: List<RemoteAppEntry>) {
        if (apps.isNotEmpty()) {
            _remoteAppCatalog.value = apps
        }
    }

    internal fun handleLaunchRemoteAppCommand(cmd: ControlPacket.LaunchRemoteAppCommand) {
        runCatching {
            val launchedOnVirtual = if (cmd.preferVirtualDisplay && desktopPresentationManager.state.value.isPresentationActive) {
                desktopPresentationManager.launchAppOnExternalDisplay(cmd.packageName)
            } else {
                false
            }
            if (!launchedOnVirtual) {
                val launchIntent = context.packageManager.getLaunchIntentForPackage(cmd.packageName)?.apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (launchIntent != null) {
                    context.startActivity(launchIntent)
                }
            }
            refreshHealthInternal("Streaming app: ${cmd.appLabel.ifBlank { cmd.packageName }}")
        }.onFailure { err ->
            AppErrorReporter.reportException(
                category = AppErrorCategory.AUDIO_STREAM,
                userTitle = "Unable to launch ${cmd.appLabel.ifBlank { cmd.packageName }}",
                throwable = err
            )
        }
    }

    fun requestRemoteAppCatalog(targetPeerId: String? = null): Boolean {
        return sendPacket(
            ControlPacket.RemoteAppCatalogRequestPacket(requesterDeviceId = localDeviceId),
            targetDeviceId = targetPeerId
        )
    }

    fun launchRemoteAppOnPeer(app: RemoteAppEntry, targetPeerId: String? = null): Boolean {
        val sent = sendPacket(
            ControlPacket.LaunchRemoteAppCommand(
                packageName = app.packageName,
                appLabel = app.label,
                preferVirtualDisplay = true
            ),
            targetDeviceId = targetPeerId
        )
        if (sent) {
            val peerIp = targetPeerId?.let { peerMap[it]?.ipAddress }
                ?: _peers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
            if (!peerIp.isNullOrBlank() && !nativeRemoteViewer.state.value.isConnected) {
                val token = qrPairingManager.getOrCreateSessionAuthToken()
                nativeRemoteViewer.openAndConnect(
                    hostIp = peerIp,
                    port = com.omni.bridge.remote.RemoteScreenWebSocketServer.WS_PORT,
                    pairingCode = token
                )
            } else if (peerIp.isNullOrBlank()) {
                requestHighBandwidthLink()
            }
            refreshHealthInternal("Launching ${app.label} on connected device...")
        }
        return sent
    }

    fun escalateToSystemHotspot(preferredBand: HotspotBand = HotspotBand.BAND_5GHZ, targetPeerKey: String? = null) {
        hotspotCoordinator.escalateToSystemHotspot(
            preferredBand = preferredBand,
            targetPeerKey = targetPeerKey
        )
    }

    fun setBluetoothEnabledWhileOnHotspot(enabled: Boolean, peerId: String? = null) {
        scope.launch(Dispatchers.IO) {
            if (!enabled) {
                // Keep Bluetooth RFCOMM control spine alive in low-power background mode so instant
                // bidirectional Wi-Fi <-> Bluetooth handovers and remote triggers never lose reachability.
                _health.value = _health.value.copy(isBluetoothPausedOnHotspot = true)
                refreshHealthInternal("Bluetooth Control Spine in low-power standby (Wi-Fi active)")
            } else {
                _health.value = _health.value.copy(isBluetoothPausedOnHotspot = false)
                if (!bluetoothTransport.isRunning) bluetoothTransport.start()
                val savedMac = peerId?.let { settingsStore.getSavedPeer(it)?.btMac }
                if (!savedMac.isNullOrBlank()) {
                    bluetoothTransport.connectToDevice(savedMac)
                } else {
                    reconnectSavedBluetoothPeers()
                    bluetoothTransport.connectToPairedDevices()
                }
                refreshHealthInternal("Bluetooth RFCOMM active via saved MAC")
            }
        }
    }

    fun requestHotspotPasswordFromHost(targetPeerId: String? = null): Boolean {
        val packet = ControlPacket.HotspotPasswordRequestPacket(localDeviceId, localDeviceName)
        val sent = sendPacket(packet, targetDeviceId = targetPeerId, preferLowPowerBt = true)
        refreshHealthInternal(if (sent) "Requested Hotspot password from Host over Bluetooth..." else "Unable to send Hotspot password request")
        return sent
    }

    fun buildLocalQrPairingPayload(mode: QrTransportMode = QrTransportMode.WIFI): ControlPacket.QrPairingPayload {
        val activeGroup = qrPairingManager.activeGroupPayload.value
        val wfStatus = _health.value.wifiDirectStatus
        val (hasSim, _) = signalMonitor.readLocalCellularTelemetry()
        val currentLanIp = lanTransport.getPrimaryLocalIpv4()
        val token = qrPairingManager.getOrCreateSessionAuthToken()
        val pin6 = PacketCodec.computeSixDigitVerificationCode(
            deviceIdA = localDeviceId,
            deviceIdB = "QR",
            nonceA = token,
            nonceB = mode.name,
            transport = if (mode == QrTransportMode.BLUETOOTH) TransportType.BLUETOOTH_RFCOMM else TransportType.WIFI_DIRECT
        )
        val localBtMac = bluetoothTransport.getLocalMacAddressOrFallback()
        return ControlPacket.QrPairingPayload(
            deviceId = localDeviceId,
            deviceName = localDeviceName,
            btMac = if (mode == QrTransportMode.BLUETOOTH) localBtMac else "",
            wifiDirectMac = "",
            topologyMode = settingsStore.topologyMode.value,
            lastKnownIp = if (mode == QrTransportMode.BLUETOOTH) null else currentLanIp,
            lanIpv4 = if (mode == QrTransportMode.BLUETOOTH) "" else currentLanIp.orEmpty(),
            lanPrefixLength = 24,
            wifiDirectSsid = if (mode == QrTransportMode.BLUETOOTH) "" else (activeGroup?.wifiDirectSsid?.ifBlank { wfStatus.groupNetworkName.orEmpty() } ?: wfStatus.groupNetworkName.orEmpty()),
            wifiDirectPassphrase = if (mode == QrTransportMode.BLUETOOTH) "" else activeGroup?.wifiDirectPassphrase.orEmpty(),
            groupOwnerIp = wfStatus.groupOwnerIp ?: WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP,
            controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
            sessionAuthToken = token,
            hasSimCard = hasSim,
            qrTransportMode = mode,
            verificationCode6Digit = pin6,
            l2capPsm = if (mode == QrTransportMode.BLUETOOTH) bluetoothTransport.listeningControlL2capPsm else 0
        )
    }

    fun prepareBluetoothQrHost() {
        val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        scope.launch(Dispatchers.IO) {
            // Strictly Bluetooth only — do NOT start LAN or Wi-Fi Direct when hosting a Bluetooth QR!
            bluetoothTransport.start()
            bluetoothTransport.stopDiscoveryScan()
            bleRoleBeaconManager.startAdvertisingRole(
                localDeviceId = localDeviceId,
                localDeviceName = localDeviceName,
                role = effectiveRole,
                isTablet = settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
            )
            refreshHealthInternal("Bluetooth QR host ready (RFCOMM & L2CAP listening)")
        }
    }

    fun prepareWifiDirectQrGroup(onUpdated: (ControlPacket.QrPairingPayload) -> Unit = {}) {
        scope.launch(Dispatchers.IO) {
            if (!lanTransport.isRunning) lanTransport.start(_health.value.isHubRole)
            ensureFileServerStarted()
            lanTransport.broadcastDiscoveryBeaconOnce()
            internetProxyServer.start()
            wifiDirectTransport.start()
            qrPairingManager.prepareWifiDirectGroupForQr(buildLocalQrPairingPayload(QrTransportMode.WIFI), onUpdated)
        }
    }

    fun connectFromQrPayload(payload: ControlPacket.QrPairingPayload) {
        clearPeerForgotten(payload.deviceId, payload.btMac)
        clearDormantStoppedPeer(payload.deviceId, payload.btMac)
        val existingSaved = settingsStore.getSavedPeer(payload.deviceId)
        val discoveredLanMatchIp = discoveredLanPeers.value.firstOrNull {
            it.deviceId.equals(payload.deviceId, ignoreCase = true) ||
                it.deviceName.equals(payload.deviceName, ignoreCase = true)
        }?.host.orEmpty()
        val fastLanIp = payload.lanIpv4
            .ifBlank { payload.lastKnownIp.orEmpty() }
            .ifBlank { discoveredLanMatchIp }
        val targetIp = fastLanIp.ifBlank {
            payload.groupOwnerIp.ifBlank { WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP }
        }
        val targetPort = if (payload.controlPort > 0) payload.controlPort else LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT
        val preferClassicOnly = payload.qrTransportMode == QrTransportMode.BLUETOOTH &&
            (payload.l2capPsm <= 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)
        val effectiveBtMac = payload.btMac.ifBlank {
            bluetoothTransport.findMacByDeviceIdOrName(
                targetDeviceId = payload.deviceId,
                targetName = payload.deviceName,
                preferClassicOnly = preferClassicOnly
            ) ?: existingSaved?.btMac.orEmpty()
        }

        _connectingPeerId.value = payload.deviceId.ifBlank { effectiveBtMac.ifBlank { targetIp } }
        scheduleConnectingPeerWatchdog(_connectingPeerId.value.orEmpty(), timeoutMs = 35_000L)

        val qrToken = payload.sessionAuthToken.ifBlank { existingSaved?.sessionAuthToken.orEmpty() }
        val pendingRecord = SavedPeerRecord(
            deviceId = payload.deviceId,
            customName = existingSaved?.customName ?: payload.deviceName,
            btMac = effectiveBtMac,
            wifiDirectMac = payload.wifiDirectMac.ifBlank { existingSaved?.wifiDirectMac.orEmpty() },
            lastIp = if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) existingSaved?.lastIp else targetIp,
            isDefault = existingSaved?.isDefault ?: settingsStore.savedPeers.value.isEmpty(),
            savedHotspotSsid = payload.wifiDirectSsid.ifBlank { existingSaved?.savedHotspotSsid },
            savedHotspotPassword = payload.wifiDirectPassphrase.ifBlank { existingSaved?.savedHotspotPassword },
            hasSimCard = payload.hasSimCard || (existingSaved?.hasSimCard == true),
            topologyMode = payload.topologyMode,
            sessionAuthToken = qrToken
        )
        if (payload.deviceId.isNotBlank()) {
            pendingQrPeerRecords[payload.deviceId] = pendingRecord
        }

        val qrSessionId = "qr-${System.currentTimeMillis()}"
        val qrInitiatorNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
        val qrPairIntent = OutboundPairIntent(
            sessionId = qrSessionId,
            peerDeviceId = payload.deviceId.ifBlank { effectiveBtMac.ifBlank { targetIp } },
            peerDeviceName = payload.deviceName,
            peerRole = payload.topologyMode,
            transport = if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) TransportType.BLUETOOTH_RFCOMM else TransportType.WIFI_DIRECT,
            initiatorNonce = qrInitiatorNonce,
            btMac = effectiveBtMac,
            ipAddress = if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) null else targetIp.takeIf { it.isNotBlank() },
            savedTokenHmac = computeSavedTokenHmacHex(
                token = qrToken,
                sessionId = qrSessionId,
                initiatorNonce = qrInitiatorNonce,
                initiatorDeviceId = localDeviceId
            )
        )
        if (payload.deviceId.isNotBlank()) pendingOutboundPairIntents[payload.deviceId] = qrPairIntent
        if (effectiveBtMac.isNotBlank()) pendingOutboundPairIntents[effectiveBtMac.uppercase()] = qrPairIntent
        if (payload.qrTransportMode != QrTransportMode.BLUETOOTH && targetIp.isNotBlank()) {
            pendingOutboundPairIntents[targetIp] = qrPairIntent
        }

        if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) {
            scope.launch(Dispatchers.IO) {
                // Bluetooth QR strictly uses Bluetooth — never start LAN/Wi-Fi Direct here.
                bluetoothTransport.start()
                if (effectiveBtMac.isNotBlank()) {
                    pendingQrBtTimeoutJob?.cancel()
                    pendingQrBtTimeoutJob = null
                    pendingQrBtTargetDeviceId = null
                    pendingQrBtTargetName = null
                    pendingQrBtTargetPsm = 0
                    pendingQrBtRequiresClassic = false
                    connectBtDevice(effectiveBtMac, l2capPsmOverride = payload.l2capPsm)
                    refreshHealthInternal("Connecting Bluetooth QR -> ${payload.deviceName}")
                } else {
                    pendingQrBtTimeoutJob?.cancel()
                    pendingQrBtTargetDeviceId = payload.deviceId
                    pendingQrBtTargetName = payload.deviceName
                    pendingQrBtTargetPsm = payload.l2capPsm
                    pendingQrBtRequiresClassic = preferClassicOnly
                    startBtDiscoveryScan(forceActiveClassicInquiry = true)
                    refreshHealthInternal("Searching Bluetooth for ${payload.deviceName}...")
                    pendingQrBtTimeoutJob = scope.launch {
                        kotlinx.coroutines.delay(18_000L)
                        if (pendingQrBtTargetDeviceId == payload.deviceId &&
                            !bluetoothTransport.hasPeer(payload.deviceId)
                        ) {
                            pendingQrBtTargetDeviceId = null
                            pendingQrBtTargetName = null
                            pendingQrBtTargetPsm = 0
                            pendingQrBtRequiresClassic = false
                            clearConnectingPeerIfMatches(payload.deviceId, payload.deviceName)
                            removePendingOutboundPairIntent(payload.deviceId, null, null)
                            refreshHealthInternal("Host not found over Bluetooth — tap Make Visible on Host and retry")
                        }
                    }
                }
            }
            return
        }

        scope.launch(Dispatchers.IO) {
            if (!lanTransport.isRunning) lanTransport.start(_health.value.isHubRole)
            ensureFileServerStarted()
            internetProxyServer.start()
            if (fastLanIp.isNotBlank() && fastLanIp != WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP) {
                refreshHealthInternal("Checking shared Wi-Fi / Hotspot fast link to $fastLanIp...")
                val fastConnected = lanTransport.tryFastConnectToHost(
                    host = fastLanIp,
                    port = targetPort,
                    expectedPeerId = payload.deviceId,
                    timeoutMs = 1800
                )
                if (fastConnected) {
                    packetCoordinator.upsertDiscoveredPeer(
                        peerId = payload.deviceId,
                        host = fastLanIp,
                        tcpPort = targetPort,
                        transport = TransportType.LAN_MDNS
                    )
                    dispatchPairRequestOnLiveSocket(
                        canonicalId = payload.deviceId,
                        btAddress = null,
                        transport = TransportType.LAN_MDNS
                    )
                    clearConnectingPeerIfMatches(payload.deviceId, fastLanIp)
                    sendPacket(
                        ControlPacket.HeartbeatPacket(
                            state = getLocalPeerSnapshot(),
                            sentAtEpochMs = System.currentTimeMillis()
                        ),
                        targetDeviceId = payload.deviceId
                    )
                    refreshHealthInternal("Fast QR paired over shared Wi-Fi/Hotspot -> ${payload.deviceName} ($fastLanIp)")
                    return@launch
                }
            }
            if (payload.wifiDirectSsid.isNotBlank()) {
                refreshHealthInternal("Joining Wi-Fi Direct (${payload.wifiDirectSsid})...")
                val joinedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
                val joinGuardJob = scope.launch {
                    kotlinx.coroutines.delay(38_000L)
                    if (!joinedFlag.get() && !lanTransport.hasPeer(payload.deviceId)) {
                        clearConnectingPeerIfMatches(payload.deviceId, targetIp)
                        removePendingOutboundPairIntent(payload.deviceId, null, targetIp)
                        refreshHealthInternal("Wi-Fi Direct join timed out — keep Host QR open and confirm Android Wi-Fi prompt")
                    }
                }
                qrPairingManager.joinScannedWifiDirectGroup(
                    payload = payload,
                    onGroupJoined = { groupOwnerIp, port ->
                        joinedFlag.set(true)
                        joinGuardJob.cancel()
                        scope.launch {
                            var connected = false
                            for (attempt in 1..10) {
                                val ok = lanTransport.tryFastConnectToHost(
                                    host = groupOwnerIp,
                                    port = port,
                                    expectedPeerId = payload.deviceId,
                                    timeoutMs = 1800
                                )
                                if (ok) {
                                    connected = true
                                    packetCoordinator.upsertDiscoveredPeer(
                                        peerId = payload.deviceId,
                                        host = groupOwnerIp,
                                        tcpPort = port,
                                        transport = TransportType.WIFI_DIRECT
                                    )
                                    dispatchPairRequestOnLiveSocket(
                                        canonicalId = payload.deviceId,
                                        btAddress = null,
                                        transport = TransportType.WIFI_DIRECT
                                    )
                                    clearConnectingPeerIfMatches(payload.deviceId, groupOwnerIp)
                                    break
                                }
                                kotlinx.coroutines.delay(650L)
                            }
                            if (!connected && !lanTransport.hasPeer(payload.deviceId)) {
                                lanTransport.connectToHost(host = groupOwnerIp, port = port, expectedPeerId = payload.deviceId)
                            }
                        }
                        refreshHealthInternal("QR Wi-Fi Direct connecting -> ${payload.deviceName} ($groupOwnerIp:$port)")
                    },
                    onFailed = { reason ->
                        joinGuardJob.cancel()
                        clearConnectingPeerIfMatches(payload.deviceId, targetIp)
                        removePendingOutboundPairIntent(payload.deviceId, null, targetIp)
                        refreshHealthInternal(reason.ifBlank { "Wi-Fi Direct join failed — confirm Android Wi-Fi prompt" })
                    }
                )
            } else if (fastLanIp.isNotBlank()) {
                lanTransport.connectToHost(host = fastLanIp, port = targetPort, expectedPeerId = payload.deviceId)
                refreshHealthInternal("QR TCP connecting -> ${payload.deviceName} ($fastLanIp:$targetPort)")
            } else {
                startWifiDiscoveryScan()
                if (effectiveBtMac.isNotBlank()) {
                    if (!bluetoothTransport.isRunning) bluetoothTransport.start()
                    connectBtDevice(effectiveBtMac)
                } else {
                    clearConnectingPeerIfMatches(payload.deviceId, targetIp)
                    refreshHealthInternal("Host Wi-Fi QR had no address yet — reopen Host Wi-Fi QR and rescan")
                }
            }
        }
    }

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

    private val pendingOutboundPairIntents = ConcurrentHashMap<String, OutboundPairIntent>()

    internal fun clearConnectingPeerIfMatches(vararg candidates: String?) {
        val current = _connectingPeerId.value ?: return
        val matched = candidates.filterNotNull().any { candidate ->
            candidate.isNotBlank() && current.equals(candidate, ignoreCase = true)
        }
        if (matched || candidates.isEmpty()) {
            _connectingPeerId.value = null
        }
    }

    private fun scheduleConnectingPeerWatchdog(targetKey: String, timeoutMs: Long = 25_000L) {
        if (targetKey.isBlank()) return
        scope.launch {
            kotlinx.coroutines.delay(timeoutMs)
            clearConnectingPeerIfMatches(targetKey)
        }
    }

    private fun removePendingOutboundPairIntent(peerId: String?, btMac: String?, ipAddress: String?) {
        pendingOutboundPairIntents.entries.removeIf { (key, intent) ->
            (!peerId.isNullOrBlank() && (key.equals(peerId, ignoreCase = true) || intent.peerDeviceId.equals(peerId, ignoreCase = true))) ||
                (!btMac.isNullOrBlank() && (key.equals(btMac, ignoreCase = true) || intent.btMac.equals(btMac, ignoreCase = true))) ||
                (!ipAddress.isNullOrBlank() && (key == ipAddress || intent.ipAddress == ipAddress))
        }
    }

    internal val pendingQrPeerRecords = ConcurrentHashMap<String, SavedPeerRecord>()

    private fun promoteVerifiedPeer(
        peerId: String,
        peerName: String,
        peerRole: TopologyMode,
        transport: TransportType,
        btMac: String?,
        ipAddress: String?,
        sessionAuthToken: String
    ) {
        if (peerId.isBlank()) return
        val pendingQr = pendingQrPeerRecords.remove(peerId)
            ?: pendingQrPeerRecords.entries.firstOrNull { (key, rec) ->
                peerId.startsWith(key, ignoreCase = true) ||
                    key.startsWith(peerId, ignoreCase = true) ||
                    (!btMac.isNullOrBlank() && rec.btMac.equals(btMac, ignoreCase = true))
            }?.let { (matchedKey, rec) ->
                pendingQrPeerRecords.remove(matchedKey)
                rec
            }
        val existingSaved = settingsStore.getSavedPeer(peerId) ?: pendingQr
        val resolvedMac = btMac?.takeIf { it.isNotBlank() }
            ?: bluetoothTransport.getPeerMacAddress(peerId)
            ?: existingSaved?.btMac.orEmpty()
        val resolvedIp = ipAddress?.takeIf { it.isNotBlank() }
            ?: peerMap[peerId]?.ipAddress
            ?: existingSaved?.lastIp
        val resolvedToken = sessionAuthToken.ifBlank {
            existingSaved?.sessionAuthToken?.takeIf { it.isNotBlank() }
                ?: qrPairingManager.getOrCreateSessionAuthToken()
        }
        settingsStore.upsertSavedPeer(
            SavedPeerRecord(
                deviceId = peerId,
                customName = existingSaved?.customName?.ifBlank { peerName } ?: peerName,
                btMac = resolvedMac,
                wifiDirectMac = existingSaved?.wifiDirectMac.orEmpty(),
                lastIp = resolvedIp,
                isDefault = existingSaved?.isDefault ?: settingsStore.savedPeers.value.isEmpty(),
                savedHotspotSsid = existingSaved?.savedHotspotSsid,
                savedHotspotPassword = existingSaved?.savedHotspotPassword,
                hasSimCard = (peerMap[peerId]?.hasSimCard == true) || (existingSaved?.hasSimCard == true),
                topologyMode = peerRole,
                androidSdkVersion = existingSaved?.androidSdkVersion ?: (peerMap[peerId]?.capabilities?.androidSdkVersion ?: 0),
                simSlotLabels = existingSaved?.simSlotLabels.orEmpty(),
                sessionAuthToken = resolvedToken
            )
        )
        val existingState = peerMap[peerId]
        val promoted = (existingState ?: PeerDeviceState(
            deviceId = peerId,
            deviceName = peerName.ifBlank { peerId },
            batteryPct = 0,
            tempCelsius = 0f,
            isCharging = false,
            isBackpackMode = false,
            activeTransport = transport,
            ipAddress = resolvedIp,
            topologyMode = peerRole,
            hasLiveTelemetry = false
        )).copy(
            deviceId = peerId,
            deviceName = existingState?.deviceName?.takeIf { it.isNotBlank() && it != peerId } ?: peerName.ifBlank { peerId },
            ipAddress = resolvedIp ?: existingState?.ipAddress,
            topologyMode = peerRole,
            activeTransport = packetCoordinator.pickHigherTransport(existingState?.activeTransport, transport),
            isSavedPeer = true,
            lastSeenEpochMs = System.currentTimeMillis(),
            connectionLifecycleState = ConnectionLifecycleState.CONNECTED
        )
        peerMap[peerId] = packetCoordinator.enrichPeerWithSavedRecord(promoted, resolvedMac.ifBlank { null })
        clearConnectingPeerIfMatches(peerId, resolvedMac, resolvedIp)
    }

    internal fun dispatchPairRequestOnLiveSocket(
        canonicalId: String,
        btAddress: String?,
        transport: TransportType
    ): Boolean {
        val now = System.currentTimeMillis()
        val peerShortId = if (canonicalId.startsWith("node-")) {
            "node-${canonicalId.removePrefix("node-").take(6)}"
        } else {
            canonicalId.take(6)
        }
        val peerIp = peerMap[canonicalId]?.ipAddress
        val intent = pendingOutboundPairIntents.remove(canonicalId)
            ?: (btAddress?.uppercase()?.let { pendingOutboundPairIntents.remove(it) })
            ?: pendingOutboundPairIntents.values.firstOrNull {
                (btAddress != null && it.btMac.equals(btAddress, ignoreCase = true)) ||
                    it.peerDeviceId.equals(canonicalId, ignoreCase = true) ||
                    (it.peerDeviceId.isNotBlank() && (
                        canonicalId.startsWith(it.peerDeviceId, ignoreCase = true) ||
                            it.peerDeviceId.equals(peerShortId, ignoreCase = true)
                        )) ||
                    (!peerIp.isNullOrBlank() && it.ipAddress == peerIp) ||
                    (!peerIp.isNullOrBlank() && peerIp.startsWith("192.168.49.") && it.transport == TransportType.WIFI_DIRECT) ||
                    ((now - it.createdAtMs) < 35_000L && (
                        it.transport == transport ||
                            (it.transport == TransportType.BLE_GATT && transport == TransportType.BLUETOOTH_RFCOMM) ||
                            (it.transport == TransportType.WIFI_DIRECT && (transport == TransportType.LAN_MDNS || transport == TransportType.WIFI_DIRECT))
                        ))
            }?.also { found ->
                pendingOutboundPairIntents.entries.removeIf { it.value.sessionId == found.sessionId }
            }

        if (intent != null) {
            pendingOutboundPairIntents.entries.removeIf { it.value.sessionId == intent.sessionId }
            val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
            val req = ControlPacket.PairRequestPacket(
                sessionId = intent.sessionId,
                initiatorDeviceId = localDeviceId,
                initiatorDeviceName = localDeviceName,
                initiatorRole = effectiveRole,
                initiatorNonce = intent.initiatorNonce,
                transport = transport,
                savedTokenHmac = intent.savedTokenHmac
            )
            val sent = sendPacketDirectInternal(
                packet = req,
                targetDeviceId = canonicalId.ifBlank { intent.peerDeviceId.takeIf { it.isNotBlank() } },
                preferLowPowerBt = intent.btMac.isNotBlank() || transport == TransportType.BLUETOOTH_RFCOMM
            )
            if (sent) {
                refreshHealthInternal("Socket connected to ${intent.peerDeviceName} — awaiting pairing confirmation...")
            }
            return sent
        }

        // If a saved peer (e.g., from QR scan or prior pairing) or user-initiated direct socket connects
        // without a queued OutboundPairIntent, dispatch PairRequestPacket so both sides synchronize their
        // pairing/saved state instead of leaving the remote peer stuck in VERIFYING.
        val savedRecord = settingsStore.findSavedPeerByIdOrMac(canonicalId, btAddress)
            ?: pendingQrPeerRecords[canonicalId]
        val userInitiatedConnection = _connectingPeerId.value != null
        val shouldAutoInitiateHandshake = savedRecord != null ||
            (activePendingPairing == null && userInitiatedConnection)
        if (!shouldAutoInitiateHandshake) return false

        val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        val autoSessionId = "auto-pair-$now"
        val autoInitiatorNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
        val autoReq = ControlPacket.PairRequestPacket(
            sessionId = autoSessionId,
            initiatorDeviceId = localDeviceId,
            initiatorDeviceName = localDeviceName,
            initiatorRole = effectiveRole,
            initiatorNonce = autoInitiatorNonce,
            transport = transport,
            savedTokenHmac = computeSavedTokenHmacHex(
                token = savedRecord?.sessionAuthToken.orEmpty(),
                sessionId = autoSessionId,
                initiatorNonce = autoInitiatorNonce,
                initiatorDeviceId = localDeviceId
            )
        )
        return sendPacketDirectInternal(
            packet = autoReq,
            targetDeviceId = canonicalId.takeIf { it.isNotBlank() },
            preferLowPowerBt = transport == TransportType.BLUETOOTH_RFCOMM
        )
    }

    /**
     * Initiates a 6-digit mutual verification handshake with a discovered Bluetooth or Wi-Fi peer.
     * Replicates Android's Bluetooth pairing flow: first connects the underlying RFCOMM or TCP socket,
     * and only displays the 6-digit PIN / Accept-Decline prompt once the live socket handshake succeeds.
     */
    fun initiatePairingWithPeer(
        peerDeviceId: String,
        peerDeviceName: String,
        peerRole: TopologyMode,
        transport: TransportType,
        btMac: String = "",
        ipAddress: String? = null
    ) {
        val targetConnectKey = peerDeviceId.ifBlank { btMac.ifBlank { ipAddress.orEmpty() } }
        if (targetConnectKey.isNotBlank()) {
            _connectingPeerId.value = targetConnectKey
            scheduleConnectingPeerWatchdog(targetConnectKey)
        }
        val sessionId = "pair-${System.currentTimeMillis()}"
        val initiatorNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
        val saved = settingsStore.getSavedPeer(peerDeviceId)
            ?: btMac.takeIf { it.isNotBlank() }?.let { mac ->
                settingsStore.savedPeers.value.firstOrNull { it.btMac.equals(mac, ignoreCase = true) }
            }
        val intent = OutboundPairIntent(
            sessionId = sessionId,
            peerDeviceId = targetConnectKey,
            peerDeviceName = peerDeviceName,
            peerRole = peerRole,
            transport = transport,
            initiatorNonce = initiatorNonce,
            btMac = btMac,
            ipAddress = ipAddress,
            savedTokenHmac = computeSavedTokenHmacHex(
                token = saved?.sessionAuthToken.orEmpty(),
                sessionId = sessionId,
                initiatorNonce = initiatorNonce,
                initiatorDeviceId = localDeviceId
            )
        )
        if (peerDeviceId.isNotBlank()) pendingOutboundPairIntents[peerDeviceId] = intent
        if (btMac.isNotBlank()) pendingOutboundPairIntents[btMac.uppercase()] = intent
        if (!ipAddress.isNullOrBlank()) pendingOutboundPairIntents[ipAddress] = intent

        val alreadyConnectedOnSocket = (peerDeviceId.isNotBlank() && (bluetoothTransport.hasPeer(peerDeviceId) || lanTransport.hasPeer(peerDeviceId))) ||
            (btMac.isNotBlank() && bluetoothTransport.hasPeer(btMac))

        if (btMac.isNotBlank() && (transport == TransportType.BLUETOOTH_RFCOMM || transport == TransportType.BLE_GATT)) {
            connectBtDevice(btMac)
        } else if (!ipAddress.isNullOrBlank()) {
            connectSavedPeerByIp(peerDeviceId, ipAddress)
        }

        if (alreadyConnectedOnSocket) {
            dispatchPairRequestOnLiveSocket(
                canonicalId = peerDeviceId.ifBlank { btMac },
                btAddress = btMac.ifBlank { null },
                transport = transport
            )
        } else {
            refreshHealthInternal("Connecting socket to $peerDeviceName...")
        }
    }

    fun acceptIncomingPairing() {
        val pending = activePendingPairing ?: return
        val token = qrPairingManager.getOrCreateSessionAuthToken()
        val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        val confirm = ControlPacket.PairConfirmPacket(
            sessionId = pending.sessionId,
            senderDeviceId = localDeviceId,
            senderDeviceName = localDeviceName,
            senderRole = effectiveRole,
            accepted = true,
            verificationCode = pending.verificationCode,
            sessionAuthToken = token
        )
        sendPacket(
            confirm,
            targetDeviceId = pending.peerDeviceId.takeIf { it.isNotBlank() },
            preferLowPowerBt = pending.transport == TransportType.BLUETOOTH_RFCOMM
        )
        promoteVerifiedPeer(
            peerId = pending.peerDeviceId,
            peerName = pending.peerDeviceName,
            peerRole = pending.peerRole,
            transport = pending.transport,
            btMac = pending.peerBtMac.ifBlank { null },
            ipAddress = pending.peerIpAddress,
            sessionAuthToken = token
        )
        activePendingPairing = null
        sendPacket(
            ControlPacket.HeartbeatPacket(
                state = getLocalPeerSnapshot(),
                sentAtEpochMs = System.currentTimeMillis()
            ),
            targetDeviceId = pending.peerDeviceId.takeIf { it.isNotBlank() }
        )
        publishPeersInternal()
        flushPendingWakeCommands(pending.peerDeviceId)
        refreshHealthInternal("Paired & verified with ${pending.peerDeviceName}")
        triggerAutoPersonalDataSyncOnConnect(pending.peerDeviceId)
    }

    fun declineIncomingPairing() {
        val pending = activePendingPairing ?: return
        val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        val confirm = ControlPacket.PairConfirmPacket(
            sessionId = pending.sessionId,
            senderDeviceId = localDeviceId,
            senderDeviceName = localDeviceName,
            senderRole = effectiveRole,
            accepted = false,
            verificationCode = pending.verificationCode,
            sessionAuthToken = ""
        )
        sendPacket(
            confirm,
            targetDeviceId = pending.peerDeviceId.takeIf { it.isNotBlank() },
            preferLowPowerBt = pending.transport == TransportType.BLUETOOTH_RFCOMM
        )
        if (peerMap[pending.peerDeviceId]?.connectionLifecycleState == ConnectionLifecycleState.VERIFYING) {
            peerMap.remove(pending.peerDeviceId)
        }
        activePendingPairing = null
        clearConnectingPeerIfMatches(pending.peerDeviceId, pending.peerBtMac, pending.peerIpAddress)
        publishPeersInternal()
        refreshHealthInternal("Declined pairing with ${pending.peerDeviceName}")
    }

    internal fun hasActivePairingForPeer(canonicalId: String): Boolean {
        if (canonicalId.isBlank()) return false
        if (activePendingPairing?.peerDeviceId?.equals(canonicalId, ignoreCase = true) == true) return true
        if (pendingQrPeerRecords.containsKey(canonicalId)) return true
        if (pendingOutboundPairIntents.containsKey(canonicalId)) return true
        return pendingOutboundPairIntents.values.any { it.peerDeviceId.equals(canonicalId, ignoreCase = true) }
    }

    private fun computeSavedTokenHmacHex(
        token: String,
        sessionId: String,
        initiatorNonce: String,
        initiatorDeviceId: String
    ): String {
        if (token.isBlank()) return ""
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val payload = "$sessionId|$initiatorNonce|$initiatorDeviceId".toByteArray(Charsets.UTF_8)
        return mac.doFinal(payload).joinToString("") { "%02x".format(it) }
    }

    private fun verifySavedTokenHmacHex(
        candidateToken: String,
        packet: ControlPacket.PairRequestPacket
    ): Boolean {
        if (candidateToken.isBlank() || packet.savedTokenHmac.isBlank()) return false
        val expected = computeSavedTokenHmacHex(
            token = candidateToken,
            sessionId = packet.sessionId,
            initiatorNonce = packet.initiatorNonce,
            initiatorDeviceId = packet.initiatorDeviceId
        ).lowercase().toByteArray(Charsets.UTF_8)
        val submitted = packet.savedTokenHmac.trim().lowercase().toByteArray(Charsets.UTF_8)
        return expected.size == submitted.size && java.security.MessageDigest.isEqual(expected, submitted)
    }

    internal fun handleIncomingPairRequestInternal(
        peerKey: String,
        btAddress: String?,
        transport: TransportType,
        packet: ControlPacket.PairRequestPacket
    ) {
        val saved = settingsStore.findSavedPeerByIdOrMac(packet.initiatorDeviceId, btAddress)
        val localQrToken = qrPairingManager.getOrCreateSessionAuthToken()
        val hasValidQrToken = verifySavedTokenHmacHex(localQrToken, packet)
        val isForgotten = isPeerForgotten(packet.initiatorDeviceId, btAddress)
        val hasValidSavedToken = !isForgotten && saved != null && (
            saved.sessionAuthToken.isBlank() || verifySavedTokenHmacHex(saved.sessionAuthToken, packet)
            )
        if (hasValidQrToken && isForgotten) {
            clearPeerForgotten(packet.initiatorDeviceId, btAddress)
        }
        val autoAccept = hasValidSavedToken || hasValidQrToken

        val responderNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
        val code = PacketCodec.computeSixDigitVerificationCode(
            deviceIdA = packet.initiatorDeviceId,
            deviceIdB = localDeviceId,
            nonceA = packet.initiatorNonce,
            nonceB = responderNonce,
            transport = transport
        )
        val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        val token = localQrToken

        if (autoAccept) {
            val confirm = ControlPacket.PairConfirmPacket(
                sessionId = packet.sessionId,
                senderDeviceId = localDeviceId,
                senderDeviceName = localDeviceName,
                senderRole = effectiveRole,
                accepted = true,
                verificationCode = code,
                sessionAuthToken = token
            )
            sendPacket(
                confirm,
                targetDeviceId = packet.initiatorDeviceId.takeIf { it.isNotBlank() },
                preferLowPowerBt = transport == TransportType.BLUETOOTH_RFCOMM
            )
            promoteVerifiedPeer(
                peerId = packet.initiatorDeviceId,
                peerName = packet.initiatorDeviceName,
                peerRole = packet.initiatorRole,
                transport = transport,
                btMac = btAddress,
                ipAddress = peerMap[packet.initiatorDeviceId]?.ipAddress,
                sessionAuthToken = token
            )
            sendPacket(
                ControlPacket.HeartbeatPacket(
                    state = getLocalPeerSnapshot(),
                    sentAtEpochMs = System.currentTimeMillis()
                ),
                targetDeviceId = packet.initiatorDeviceId.takeIf { it.isNotBlank() }
            )
            publishPeersInternal()
            flushPendingWakeCommands(packet.initiatorDeviceId)
            replayActiveNotificationsToPeer(packet.initiatorDeviceId)
            triggerAutoPersonalDataSyncOnConnect(packet.initiatorDeviceId)
        } else {
            activePendingPairing = PendingPairingSession(
                sessionId = packet.sessionId,
                peerDeviceId = packet.initiatorDeviceId,
                peerDeviceName = packet.initiatorDeviceName,
                peerRole = packet.initiatorRole,
                transport = transport,
                verificationCode = code,
                isIncoming = true,
                peerBtMac = btAddress.orEmpty(),
                peerIpAddress = peerMap[packet.initiatorDeviceId]?.ipAddress
            )
        }

        val challenge = ControlPacket.PairChallengeResponsePacket(
            sessionId = packet.sessionId,
            responderDeviceId = localDeviceId,
            responderDeviceName = localDeviceName,
            responderRole = effectiveRole,
            initiatorNonce = packet.initiatorNonce,
            responderNonce = responderNonce,
            verificationCode = code,
            autoAcceptedSavedPeer = autoAccept,
            sessionAuthToken = if (autoAccept) token else ""
        )
        sendPacket(
            challenge,
            targetDeviceId = packet.initiatorDeviceId.ifBlank { peerKey },
            preferLowPowerBt = transport == TransportType.BLUETOOTH_RFCOMM
        )
        refreshHealthInternal(
            if (autoAccept) "Reconnected saved device ${packet.initiatorDeviceName}"
            else "Incoming connection request from ${packet.initiatorDeviceName} (Code: ${PacketCodec.formatSixDigitCode(code)})"
        )
    }

    internal fun handleIncomingPairChallengeResponseInternal(
        peerKey: String,
        btAddress: String?,
        transport: TransportType,
        packet: ControlPacket.PairChallengeResponsePacket
    ) {
        val responderId = packet.responderDeviceId.ifBlank { peerKey }
        val isSavedLocally = settingsStore.findSavedPeerByIdOrMac(responderId, btAddress) != null
        val isForgotten = isPeerForgotten(responderId, btAddress)
        val hasFreshQrIntent = pendingQrPeerRecords.containsKey(responderId) ||
            pendingOutboundPairIntents.values.any { it.sessionId == packet.sessionId && it.sessionId.startsWith("qr-") }
        val isActiveOutboundPair = _connectingPeerId.value == responderId ||
            pendingOutboundPairIntents.containsKey(responderId) ||
            pendingOutboundPairIntents.values.any { it.peerDeviceId == responderId || it.sessionId == packet.sessionId }
        val allowAutoAccept = !isForgotten && (isSavedLocally || (packet.autoAcceptedSavedPeer && (hasFreshQrIntent || isActiveOutboundPair)))
        if (allowAutoAccept) {
            promoteVerifiedPeer(
                peerId = responderId,
                peerName = packet.responderDeviceName,
                peerRole = packet.responderRole,
                transport = transport,
                btMac = btAddress ?: activePendingPairing?.peerBtMac,
                ipAddress = peerMap[responderId]?.ipAddress ?: activePendingPairing?.peerIpAddress,
                sessionAuthToken = packet.sessionAuthToken
            )
            activePendingPairing = null
            publishPeersInternal()
            flushPendingWakeCommands(responderId)
            sendPacket(
                ControlPacket.HeartbeatPacket(
                    state = getLocalPeerSnapshot(),
                    sentAtEpochMs = System.currentTimeMillis()
                ),
                targetDeviceId = responderId
            )
            refreshHealthInternal("Connected to saved peer ${packet.responderDeviceName}")
            replayActiveNotificationsToPeer(responderId)
            triggerAutoPersonalDataSyncOnConnect(responderId)
            return
        }
        val code = PacketCodec.computeSixDigitVerificationCode(
            deviceIdA = localDeviceId,
            deviceIdB = responderId,
            nonceA = packet.initiatorNonce,
            nonceB = packet.responderNonce,
            transport = transport
        )
        clearConnectingPeerIfMatches(responderId, btAddress, peerMap[responderId]?.ipAddress)
        activePendingPairing = PendingPairingSession(
            sessionId = packet.sessionId,
            peerDeviceId = responderId,
            peerDeviceName = packet.responderDeviceName,
            peerRole = packet.responderRole,
            transport = transport,
            verificationCode = code,
            isIncoming = false,
            peerBtMac = btAddress ?: activePendingPairing?.peerBtMac.orEmpty(),
            peerIpAddress = peerMap[responderId]?.ipAddress ?: activePendingPairing?.peerIpAddress
        )
        refreshHealthInternal("Confirm 6-digit code ${PacketCodec.formatSixDigitCode(code)} on ${packet.responderDeviceName}")
    }

    internal fun handleIncomingPairConfirmInternal(
        peerKey: String,
        btAddress: String?,
        transport: TransportType,
        packet: ControlPacket.PairConfirmPacket
    ) {
        val senderId = packet.senderDeviceId.ifBlank { peerKey }
        if (!packet.accepted) {
            val pendingIp = activePendingPairing?.peerIpAddress
            if (peerMap[senderId]?.connectionLifecycleState == ConnectionLifecycleState.VERIFYING) {
                peerMap.remove(senderId)
            }
            activePendingPairing = null
            clearConnectingPeerIfMatches(senderId, btAddress, pendingIp)
            publishPeersInternal()
            refreshHealthInternal("${packet.senderDeviceName} declined the connection")
            return
        }
        promoteVerifiedPeer(
            peerId = senderId,
            peerName = packet.senderDeviceName,
            peerRole = packet.senderRole,
            transport = transport,
            btMac = btAddress ?: activePendingPairing?.peerBtMac,
            ipAddress = peerMap[senderId]?.ipAddress ?: activePendingPairing?.peerIpAddress,
            sessionAuthToken = packet.sessionAuthToken
        )
        activePendingPairing = null
        sendPacket(
            ControlPacket.HeartbeatPacket(
                state = getLocalPeerSnapshot(),
                sentAtEpochMs = System.currentTimeMillis()
            ),
            targetDeviceId = senderId
        )
        publishPeersInternal()
        flushPendingWakeCommands(senderId)
        refreshHealthInternal("Connected & verified with ${packet.senderDeviceName}")
        replayActiveNotificationsToPeer(senderId)
        triggerAutoPersonalDataSyncOnConnect(senderId)
    }

    fun connectSavedPeerByIp(peerId: String, ipAddress: String) {
        clearPeerForgotten(peerId)
        clearDormantStoppedPeer(peerId)
        if (_connectingPeerId.value == null) {
            _connectingPeerId.value = peerId.ifBlank { ipAddress }
            scheduleConnectingPeerWatchdog(peerId.ifBlank { ipAddress })
        }
        scope.launch(Dispatchers.IO) {
            if (!lanTransport.isRunning) lanTransport.start(_health.value.isHubRole)
            ensureFileServerStarted()
            lanTransport.broadcastDiscoveryBeaconOnce()
            lanTransport.connectToHost(
                host = ipAddress,
                port = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                expectedPeerId = peerId
            )
            refreshHealthInternal("Connecting over Wi-Fi TCP -> $ipAddress")
        }
    }

    fun reconnectSavedBluetoothPeers() {
        settingsStore.savedPeers.value
            .sortedByDescending { it.isDefault }
            .forEach { record ->
                if (record.btMac.isNotBlank() && !isPeerForgotten(record.deviceId, record.btMac)) {
                    bluetoothTransport.connectToDevice(record.btMac)
                }
            }
    }

    fun requestHighBandwidthLink(targetPeerId: String? = null) {
        scope.launch(Dispatchers.IO) {
            ensureFileServerStarted()
            val resolvedPeerId = targetPeerId?.takeIf { it.isNotBlank() } ?: peerMap.keys.firstOrNull()
            if (resolvedPeerId != null && lanTransport.hasPeer(resolvedPeerId)) {
                refreshHealthInternal("High-bandwidth Wi-Fi link already active")
                return@launch
            }
            if (resolvedPeerId == null && lanTransport.connectedPeerIds().isNotEmpty()) {
                refreshHealthInternal("High-bandwidth TCP link already active")
                return@launch
            }
            if (!lanTransport.isRunning) lanTransport.start(_health.value.isHubRole)
            lanTransport.broadcastDiscoveryBeaconOnce()
            wifiDirectTransport.start()

            // Always try Same-Wi-Fi LAN first if a connected peer is visible on the same network!
            if (resolvedPeerId != null) {
                val localLanIp = lanTransport.getPrimaryLocalIpv4().orEmpty()
                val discoveredLan = lanTransport.discoveredLanPeers.value.firstOrNull { it.deviceId == resolvedPeerId }
                val savedSameSubnetIp = settingsStore.getSavedPeer(resolvedPeerId)?.lastIp?.takeIf {
                    isSameIpv4Subnet(localLanIp, it)
                }
                if (discoveredLan != null || !savedSameSubnetIp.isNullOrBlank()) {
                    switchPeerToWifi(resolvedPeerId, preferWifiDirect = false, reason = "high_bandwidth_request")
                    return@launch
                }
            }

            when (settingsStore.connectionPriority.value) {
                ConnectionPriority.WIFI_HOTSPOT_FIRST -> {
                    if (settingsStore.hotspotAutoWakeEnabled.value) {
                        escalateToSystemHotspot(HotspotBand.BAND_5GHZ, targetPeerKey = resolvedPeerId)
                    } else if (resolvedPeerId != null) {
                        switchPeerToWifi(resolvedPeerId, preferWifiDirect = true, reason = "high_bandwidth_request")
                    } else {
                        escalateToWifiDirect()
                    }
                }
                ConnectionPriority.WIFI_DIRECT_FIRST, ConnectionPriority.BLUETOOTH_LOW_POWER -> {
                    if (resolvedPeerId != null) {
                        switchPeerToWifi(resolvedPeerId, preferWifiDirect = true, reason = "high_bandwidth_request")
                    } else {
                        escalateToWifiDirect()
                    }
                }
            }
        }
    }

    fun triggerBluetoothReconnect() {
        scope.launch(Dispatchers.IO) {
            reconnectSavedBluetoothPeers()
            bluetoothTransport.connectToPairedDevices()
            refreshHealthInternal("Bluetooth RFCOMM scan/connect triggered")
        }
    }

    fun startBtDiscoveryScan(forceActiveClassicInquiry: Boolean = false): Boolean {
        isScanningActive = true
        val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        scope.launch(Dispatchers.IO) {
            // Strictly Bluetooth only — do NOT touch Wi-Fi Direct when user searches over Bluetooth!
            bluetoothTransport.start()
            bleRoleBeaconManager.startAdvertisingRole(
                localDeviceId = localDeviceId,
                localDeviceName = localDeviceName,
                role = effectiveRole,
                isTablet = settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
            )
            bleRoleBeaconManager.startRoleFilteredScan()
            val started = bluetoothTransport.startDiscoveryScan()
            refreshHealthInternal(
                if (started) {
                    if (effectiveRole == TopologyMode.HOST) {
                        "Host advertising & scanning nearby Bluetooth Receivers..."
                    } else {
                        "Searching nearby Bluetooth Hosts..."
                    }
                } else {
                    "BLE discovery scan active"
                }
            )
        }
        return true
    }

    fun startWifiDiscoveryScan(): Boolean {
        isScanningActive = true
        if (pendingOutboundPairIntents.isEmpty()) {
            _connectingPeerId.value = null
        }
        val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        scope.launch(Dispatchers.IO) {
            // Strictly Wi-Fi + Wi-Fi Direct — do NOT start Bluetooth discovery!
            if (!lanTransport.isRunning) {
                lanTransport.start(_health.value.isHubRole, effectiveRole)
            } else {
                lanTransport.updateRoleFilter(_health.value.isHubRole, effectiveRole)
            }
            ensureFileServerStarted()
            lanTransport.refreshDiscoveryNow()
            wifiDirectTransport.start()
            wifiDirectTransport.registerDnsSdRoleService(localDeviceId, localDeviceName, effectiveRole)
            wifiDirectTransport.discoverPeers()
            refreshHealthInternal("Searching Wi-Fi & Wi-Fi Direct for Bridge peers...")
        }
        return true
    }

    fun stopBtDiscoveryScan() {
        isScanningActive = false
        bleRoleBeaconManager.stopScanning()
        bluetoothTransport.stopDiscoveryScan()
        refreshHealthInternal("Discovery scan stopped")
    }

    fun connectBtDevice(macAddress: String, l2capPsmOverride: Int = 0) {
        val normalized = macAddress.trim().uppercase()
        clearPeerForgotten(normalized, normalized)
        settingsStore.findSavedPeerByIdOrMac(null, normalized)?.let { clearPeerForgotten(it.deviceId, it.btMac) }
        clearDormantStoppedPeer(normalized, normalized)
        bleRoleBeaconManager.stopScanning()
        if (normalized.isNotBlank()) {
            if (_connectingPeerId.value == null) {
                _connectingPeerId.value = normalized
                scheduleConnectingPeerWatchdog(normalized)
            }
            if (!pendingOutboundPairIntents.containsKey(normalized)) {
                val saved = settingsStore.findSavedPeerByIdOrMac(null, normalized)
                val peerRole = if (_health.value.isHubRole) TopologyMode.RECEIVER else TopologyMode.HOST
                val sessionId = "bt-pair-${System.currentTimeMillis()}"
                val initiatorNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
                val savedHmac = computeSavedTokenHmacHex(
                    token = saved?.sessionAuthToken.orEmpty(),
                    sessionId = sessionId,
                    initiatorNonce = initiatorNonce,
                    initiatorDeviceId = localDeviceId
                )
                pendingOutboundPairIntents[normalized] = OutboundPairIntent(
                    sessionId = sessionId,
                    peerDeviceId = saved?.deviceId?.ifBlank { normalized } ?: normalized,
                    peerDeviceName = saved?.customName ?: normalized,
                    peerRole = saved?.topologyMode ?: peerRole,
                    transport = TransportType.BLUETOOTH_RFCOMM,
                    initiatorNonce = initiatorNonce,
                    btMac = normalized,
                    ipAddress = null,
                    savedTokenHmac = savedHmac
                )
            }
        }
        scope.launch(Dispatchers.IO) {
            if (!bluetoothTransport.isRunning) bluetoothTransport.start()
            bluetoothTransport.connectToDevice(macAddress, l2capPsmOverride = l2capPsmOverride)
            refreshHealthInternal("Connecting Bluetooth -> $macAddress")
        }
    }

    fun disconnectBtDevice(macAddress: String) {
        scope.launch(Dispatchers.IO) {
            bluetoothTransport.disconnectDevice(macAddress)
            refreshHealthInternal("Disconnected Bluetooth RFCOMM -> $macAddress")
        }
    }

    fun disconnectPeerKeepSaved(peerId: String) {
        scope.launch(Dispatchers.IO) {
            flushLifecycleSignalAndCloseStreams(
                signal = PeerLifecycleSignal.PEER_MANUAL_DISCONNECT,
                targetPeerId = peerId,
                reason = "Manual disconnect"
            )
            authenticatedPeers.remove(peerId)
            _negotiatedProfiles.value = _negotiatedProfiles.value - peerId
            peerMap[peerId]?.let { packetCoordinator.autoPersistConnectedPeer(it, btAddress = null) }
            settingsStore.disconnectPeerKeepSaved(peerId)
            val btMac = settingsStore.getSavedPeer(peerId)?.btMac ?: bluetoothTransport.getPeerMacAddress(peerId)
            if (!btMac.isNullOrBlank()) bluetoothTransport.disconnectDevice(btMac) else bluetoothTransport.disconnectDevice(peerId)
            lanTransport.disconnectPeer(peerId)
            peerMap.remove(peerId)
            if (lanTransport.connectedPeerIds().isEmpty()) {
                wifiDirectTransport.teardownGroup()
                qrPairingManager.releaseClientWifiDirectCallback()
                hotspotCoordinator.onPeerServiceStopped(peerId)
            }
            publishPeersInternal()
            refreshHealthInternal("Disconnected $peerId (kept in saved devices)")
        }
    }

    /**
     * Permanently forgets a peer device (two-way):
     * 1. Notifies remote peer via [PeerLifecycleSignal.PEER_FORGOT_TRUST] so it forgets too.
     * 2. Disconnects all transports, wipes trust keys (TLS cert pin + rotated QR token), and blocks auto-reconnect.
     * 3. Wipes all associated chats, media files, cached calls, SMS, contacts, and mirrored notifications.
     */
    fun forgetPeerPermanently(
        peerId: String,
        notifyRemotePeer: Boolean = true,
        onPeerWiped: (() -> Unit)? = null
    ) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val saved = settingsStore.getSavedPeer(cleanId)
            val btMac = saved?.btMac?.takeIf { it.isNotBlank() } ?: bluetoothTransport.getPeerMacAddress(cleanId)
            val livePeer = peerMap[cleanId]
            val aliasIds = buildSet {
                add(cleanId)
                btMac?.takeIf { it.isNotBlank() }?.let { add(it); add("bt-$it") }
                livePeer?.ipAddress?.takeIf { it.isNotBlank() }?.let { add(it) }
                saved?.lastIp?.takeIf { it.isNotBlank() }?.let { add(it) }
            }

            if (notifyRemotePeer) {
                flushLifecycleSignalAndCloseStreams(
                    signal = PeerLifecycleSignal.PEER_FORGOT_TRUST,
                    targetPeerId = cleanId,
                    reason = "Peer forgotten by user"
                )
            }

            markPeerForgotten(cleanId, btMac)
            markPeerDormantStopped(cleanId, btMac)
            authenticatedPeers.remove(cleanId)
            _negotiatedProfiles.value = _negotiatedProfiles.value - cleanId
            removePendingOutboundPairIntent(cleanId, btMac, livePeer?.ipAddress ?: saved?.lastIp)
            pendingQrPeerRecords.remove(cleanId)
            if (activePendingPairing?.peerDeviceId?.equals(cleanId, ignoreCase = true) == true) {
                activePendingPairing = null
            }

            // Disconnect sockets cleanly
            if (!btMac.isNullOrBlank()) bluetoothTransport.disconnectDevice(btMac)
            bluetoothTransport.disconnectDevice(cleanId)
            lanTransport.disconnectPeer(cleanId)
            peerMap.remove(cleanId)

            // Wipe trust keys & saved peer record
            settingsStore.removeSavedPeer(cleanId)
            deviceTlsKeystore.removePinnedPeer(cleanId)
            qrPairingManager.rotateSessionAuthToken()
            cachedCapabilities = null

            // Wipe all peer chats, media, calls, SMS, contacts, and mirrored notifications
            deviceChatHubStore.deleteAllChatsForPeer(cleanId, aliasIds)
            personalDataSyncManager.clearPeerCache(cleanId)
            notificationFilterManager.clearNotificationsForPeer(cleanId)

            if (lanTransport.connectedPeerIds().isEmpty()) {
                wifiDirectTransport.teardownGroup()
                qrPairingManager.releaseClientWifiDirectCallback()
                hotspotCoordinator.onPeerServiceStopped(cleanId)
            }

            clearConnectingPeerIfMatches(cleanId, btMac)
            publishPeersInternal()
            onPeerWiped?.invoke()
            refreshHealthInternal("Forgot device and wiped trust keys & cached data")
        }
    }

    fun sendNotificationAction(
        notifKey: String,
        dismiss: Boolean = false,
        replyText: String? = null,
        targetDeviceId: String? = null,
        actionLabel: String? = null
    ): Boolean {
        val resolvedTarget = targetDeviceId?.takeIf { it.isNotBlank() && peerMap.containsKey(it) }
        val sent = sendPacket(
            ControlPacket.NotificationActionCommand(
                notifKey = notifKey,
                dismiss = dismiss,
                replyText = replyText,
                actionLabel = actionLabel
            ),
            targetDeviceId = resolvedTarget
        )
        if (dismiss) {
            notificationFilterManager.removeLocalNotification(notifKey)
            MirroredNotificationPoster.cancelMirroredNotification(context, notifKey)
        }
        return sent
    }

    fun requestRemoteHotspotOverBt(targetPeerKey: String? = null, enableHotspot: Boolean = true, preferredBand: HotspotBand = HotspotBand.BAND_5GHZ): Boolean {
        val sent = bluetoothTransport.sendHotspotWake(targetPeerKey = targetPeerKey, enableHotspot = enableHotspot, preferredBand = preferredBand)
        refreshHealthInternal(if (sent) "Sent Hotspot wake (${preferredBand.label}) over Bluetooth RFCOMM" else "No Bluetooth peer for HotspotWakeCommand")
        return sent
    }

    fun connectToWifiP2pPeer(deviceAddress: String, groupOwnerIntent: Int = if (_health.value.isHubRole) WifiDirectTransport.HUB_GROUP_OWNER_INTENT else WifiDirectTransport.COMPANION_GROUP_OWNER_INTENT) {
        val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        if (!lanTransport.isRunning) lanTransport.start(_health.value.isHubRole, effectiveRole)
        wifiDirectTransport.start()
        wifiDirectTransport.connectToWifiP2pPeer(deviceAddress, groupOwnerIntent)
    }

    fun initiateWifiDirectPairing(peer: WifiDirectPeerInfo) {
        val targetId = peer.peerDeviceId.ifBlank { peer.deviceAddress }
        _connectingPeerId.value = targetId
        scheduleConnectingPeerWatchdog(targetId, timeoutMs = 28_000L)
        val saved = settingsStore.getSavedPeer(targetId)
        val sessionId = "p2p-pair-${System.currentTimeMillis()}"
        val initiatorNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
        val savedHmac = computeSavedTokenHmacHex(
            token = saved?.sessionAuthToken.orEmpty(),
            sessionId = sessionId,
            initiatorNonce = initiatorNonce,
            initiatorDeviceId = localDeviceId
        )
        val p2pIntent = OutboundPairIntent(
            sessionId = sessionId,
            peerDeviceId = targetId,
            peerDeviceName = peer.deviceName,
            peerRole = peer.role ?: (if (_health.value.isHubRole) TopologyMode.RECEIVER else TopologyMode.HOST),
            transport = TransportType.WIFI_DIRECT,
            initiatorNonce = initiatorNonce,
            btMac = "",
            ipAddress = WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP,
            savedTokenHmac = savedHmac
        )
        if (targetId.isNotBlank()) pendingOutboundPairIntents[targetId] = p2pIntent
        if (peer.deviceAddress.isNotBlank()) pendingOutboundPairIntents[peer.deviceAddress.uppercase()] = p2pIntent
        pendingOutboundPairIntents[WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP] = p2pIntent

        val intent = if (_health.value.isHubRole) {
            WifiDirectTransport.HUB_GROUP_OWNER_INTENT
        } else {
            WifiDirectTransport.COMPANION_GROUP_OWNER_INTENT
        }
        connectToWifiP2pPeer(peer.deviceAddress, intent)
        refreshHealthInternal("Connecting Wi-Fi Direct -> ${peer.deviceName}...")
    }

    fun handleIncomingSystemAlert(peerKey: String, alert: ControlPacket.SystemAlertPacket) {
        val note = "Alert from ${alert.deviceId}: ${alert.title} - ${alert.message}"
        _health.value = _health.value.copy(lastWatchdogNote = note)
    }

    fun getLocalPeerSnapshot(): PeerDeviceState {
        val fwState = backpackManager.state.value
        val audioState = audioEngine.state.value
        val activeTransport = when {
            _health.value.wifiDirectStatus.isGroupFormed -> TransportType.WIFI_DIRECT
            _health.value.hotspotWakeState.isActive || _health.value.hotspotWakeState.isClientBoundToRemoteHotspot -> TransportType.HOTSPOT_AP
            lanTransport.connectedPeerIds().isNotEmpty() -> TransportType.LAN_MDNS
            bluetoothTransport.connectedControlPeers().isNotEmpty() -> TransportType.BLUETOOTH_RFCOMM
            else -> TransportType.NONE
        }
        val firstBtPeer = bluetoothTransport.connectedControlPeers().firstOrNull()
        val sig = signalMonitor.readLocalSignalSnapshot(firstBtPeer)
        val hw = hardwareTelemetryProvider.readLiveTelemetry()
        val caps = getOrRefreshLocalCapabilities(hasSim = sig.hasSimCard)
        val effectiveRole = when (val mode = settingsStore.topologyMode.value) {
            TopologyMode.SIMULTANEOUS -> if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
            else -> mode
        }
        val realBatteryPct = hw.batteryPercent.takeIf { it >= 0 } ?: fwState.batteryThermal.batteryPct
        val realTempC = hw.batteryTempCelsius.takeIf { it > 0f } ?: fwState.batteryThermal.tempCelsius
        val realCellType = sig.cellularNetworkType.ifBlank {
            if (hw.isMobileDataActive) hw.networkLabel.substringAfter("Wi-Fi + ").takeUnless { it == "Wi-Fi" || it == "Offline" }.orEmpty() else ""
        }
        return PeerDeviceState(
            deviceId = localDeviceId,
            deviceName = localDeviceName,
            batteryPct = realBatteryPct,
            tempCelsius = realTempC,
            isCharging = hw.isCharging,
            isBackpackMode = fwState.isBackpackMode,
            activeTransport = activeTransport,
            connectedHeadsetName = fwState.connectedHeadsetName ?: headphoneController.state.value.targetHeadphoneName,
            isMultipointEnabled = headphoneController.state.value.routingMode == HeadphoneRoutingMode.MULTIPOINT,
            ipAddress = lanTransport.getPrimaryLocalIpv4(),
            httpStreamPort = fileAndStreamServer.getListeningPort(),
            lastSeenEpochMs = System.currentTimeMillis(),
            isTablet = settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET,
            isAudioPlaying = audioState.isCapturing || audioState.isReceiving || audioState.isPlayingLocalMedia,
            hasSimCard = sig.hasSimCard,
            cellularSignalBars = sig.cellularSignalBars,
            cellularNetworkType = realCellType,
            wifiSignalPercent = sig.wifiSignalPercent,
            btSignalPercent = sig.btSignalPercent,
            isWifiConnected = hw.isWifiConnected,
            isMobileDataActive = hw.isMobileDataActive,
            isBluetoothActive = hw.isBluetoothActive,
            thermalStatus = hw.thermalStatus,
            topologyMode = effectiveRole,
            capabilities = caps,
            hasLiveTelemetry = true
        )
    }

    private fun observeSubStates() {
        stateCollectorsJob?.cancel()
        stateCollectorsJob = scope.launch {
            launch { wifiDirectTransport.status.collect { _health.value = _health.value.copy(wifiDirectStatus = it) } }
            launch { hotspotWakeController.state.collect { _health.value = _health.value.copy(hotspotWakeState = it) } }
            launch { settingsStore.savedPeers.collect { refreshPeersSavedMetadata() } }
            launch {
                lanTransport.discoveredLanPeers.collect { discoveredList ->
                    if (!settingsStore.autoSwitchSameWifiEnabled.value) return@collect
                    val now = System.currentTimeMillis()
                    discoveredList.forEach { lanPeer ->
                        val livePeer = peerMap[lanPeer.deviceId] ?: return@forEach
                        val isBluetoothOnly = (livePeer.activeTransport == TransportType.BLUETOOTH_RFCOMM ||
                            livePeer.activeTransport == TransportType.BLE_GATT) &&
                            livePeer.ipAddress.isNullOrBlank() &&
                            !lanTransport.hasPeer(lanPeer.deviceId)
                        if (!isBluetoothOnly) return@forEach
                        if (manualBluetoothPinnedPeers.containsKey(lanPeer.deviceId)) return@forEach
                        val lastAttempt = lastSameWifiAutoUpgradeAttemptMs[lanPeer.deviceId] ?: 0L
                        if (now - lastAttempt < 8_000L) return@forEach
                        lastSameWifiAutoUpgradeAttemptMs[lanPeer.deviceId] = now
                        ensureFileServerStarted()
                        internetProxyServer.start()
                        lanTransport.connectToHost(
                            host = lanPeer.host,
                            port = lanPeer.tcpPort,
                            expectedPeerId = lanPeer.deviceId
                        )
                        refreshHealthInternal("Same Wi-Fi detected — upgrading ${lanPeer.deviceName} to LAN...")
                    }
                }
            }
            launch {
                bluetoothTransport.discoveredDevices.collect {
                    val qrId = pendingQrBtTargetDeviceId
                    val qrName = pendingQrBtTargetName
                    if (!qrId.isNullOrBlank() || !qrName.isNullOrBlank()) {
                        val matchedMac = bluetoothTransport.findMacByDeviceIdOrName(qrId.orEmpty(), qrName.orEmpty())
                        if (!matchedMac.isNullOrBlank()) {
                            val psmOverride = pendingQrBtTargetPsm
                            pendingQrBtTargetDeviceId = null
                            pendingQrBtTargetName = null
                            pendingQrBtTargetPsm = 0
                            connectBtDevice(matchedMac, l2capPsmOverride = psmOverride)
                        }
                    }
                }
            }
            launch {
                var prevWifiThrottled = false
                idlePowerController.powerState.collect { power ->
                    if (power.isWifiRadioThrottled && !prevWifiThrottled) {
                        prevWifiThrottled = true
                        stepDownWifiRadiosForEco(power.statusNote)
                    } else if (!power.isWifiRadioThrottled && prevWifiThrottled) {
                        prevWifiThrottled = false
                        refreshHealthInternal("Active performance tier restored")
                    }
                }
            }
            launch {
                var lastSavedPath: String? = null
                var hadActiveTransfers = false
                fileAndStreamServer.state.collect { f ->
                    val savedPath = f.lastDownloadedFilePath
                    if (!savedPath.isNullOrBlank() && savedPath != lastSavedPath) {
                        lastSavedPath = savedPath
                        val savedFile = java.io.File(savedPath)
                        if (savedFile.exists()) {
                            deviceChatHubStore.onFileSavedLocally(savedFile.name, savedFile)
                        }
                    }
                    val hasTransfers = f.activeTransfers.isNotEmpty()
                    if (hadActiveTransfers && !hasTransfers) {
                        scheduleWifiQuiesceAfterTransfer()
                    } else if (hasTransfers) {
                        wifiQuiesceJob?.cancel()
                    }
                    hadActiveTransfers = hasTransfers
                }
            }
        }
    }

    fun stepDownWifiRadiosForEco(reason: String) {
        val isThermalEmergency = idlePowerController.powerState.value.isThermalThrottled
        // Never step down intentional Hotspot/LAN during normal Backpack Mode unless overheating
        if (!isThermalEmergency && (isBackpackMode || hotspotWakeController.state.value.isActive || lanTransport.connectedPeerIds().isNotEmpty())) {
            return
        }
        runCatching {
            if (_health.value.wifiDirectStatus.isGroupFormed) {
                wifiDirectTransport.teardownGroup()
            }
            hotspotWakeController.disconnectRemoteHotspot()
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.bindProcessToNetwork(null)
            refreshHealthInternal("Eco step-down: $reason")
        }
    }

    private fun refreshPeersSavedMetadata() {
        var changed = false
        peerMap.keys.toList().forEach { peerId ->
            peerMap.computeIfPresent(peerId) { _, existing ->
                val enriched = packetCoordinator.enrichPeerWithSavedRecord(existing, btAddress = null)
                if (enriched != existing) changed = true
                enriched
            }
        }
        if (changed) publishPeersInternal()
    }

    private fun startHeartbeatLoop() = watchdogHealer.startHeartbeatLoop()

    private fun startWatchdogLoop() = watchdogHealer.startWatchdogLoop()

    private fun triggerSelfHealNow(reason: String) = watchdogHealer.triggerSelfHealNow(reason)

    private fun scheduleBackoffHeal(reason: String) = watchdogHealer.scheduleBackoffHeal(reason)

    internal fun processIncomingPacketForTest(
        peerKey: String,
        btAddress: String? = null,
        fallbackName: String? = null,
        rawPacket: ControlPacket,
        transport: TransportType
    ) {
        handleIncomingPacket(peerKey, btAddress, fallbackName, rawPacket, transport)
    }

    private fun handleIncomingPacket(
        peerKey: String,
        btAddress: String?,
        fallbackName: String?,
        rawPacket: ControlPacket,
        transport: TransportType
    ) {
        rxPacketCounter.incrementAndGet()
        val effective = packetCoordinator.handleIncomingPacket(peerKey, btAddress, fallbackName, rawPacket, transport)
        if (effective is ControlPacket.CapabilityMatrixPacket && !handleCapabilityMatrixPacket(peerKey, effective)) {
            return
        }
        val handledByCore = dispatchCoreControlPacket(btAddress, fallbackName, effective)
        if (!handledByCore) {
            dispatchFeaturePacket(peerKey, effective)
        }
        _packets.tryEmit(effective)
    }

    private fun dispatchCoreControlPacket(
        btAddress: String?,
        fallbackName: String?,
        packet: ControlPacket
    ): Boolean {
        return when (packet) {
            is ControlPacket.HandshakeHelloPacket -> {
                handleHandshakeHelloPacket(packet, btAddress)
                true
            }
            is ControlPacket.SecurityProofPacket -> {
                authenticatedPeers.add(packet.senderDeviceId)
                sendCapabilityMatrixIfAuthenticated(packet.senderDeviceId)
                true
            }
            is ControlPacket.CapabilityMatrixPacket -> true
            is ControlPacket.PeerLifecycleSignalPacket -> {
                handlePeerLifecycleSignalPacket(packet, btAddress)
                true
            }
            is ControlPacket.SafetyNumberSyncPacket -> {
                handleSafetyNumberSyncPacket(fallbackName, packet)
                true
            }
            else -> false
        }
    }

    private fun handleHandshakeHelloPacket(
        packet: ControlPacket.HandshakeHelloPacket,
        btAddress: String?
    ) {
        clearDormantStoppedPeer(packet.deviceId, btAddress)
        val peerFp = packet.capabilities.certFingerprintSha256
        if (peerFp.isNotBlank()) {
            val verified = deviceTlsKeystore.verifyOrPinPeerFingerprint(
                peerId = packet.deviceId,
                peerName = packet.deviceName,
                observedFingerprintSha256 = peerFp
            )
            if (verified) {
                authenticatedPeers.add(packet.deviceId)
                sendCapabilityMatrixIfAuthenticated(packet.deviceId)
            }
        }
        offlineMeshCoordinator.onBridgePeerConnected(packet.deviceId, packet.deviceName)
    }

    private fun handleCapabilityMatrixPacket(
        peerKey: String,
        packet: ControlPacket.CapabilityMatrixPacket
    ): Boolean {
        val isAuth = authenticatedPeers.contains(packet.senderDeviceId) ||
            authenticatedPeers.contains(peerKey)
        if (!isAuth) {
            android.util.Log.w(
                "TransportRouter",
                "Rejected CapabilityMatrixPacket from unauthenticated peer ${packet.senderDeviceId} ($peerKey)"
            )
            return false
        }
        val profile = NegotiatedSessionProfile.intersect(
            local = buildLocalCapabilityMatrixPacket(),
            remote = packet
        )
        _negotiatedProfiles.value = _negotiatedProfiles.value + (packet.senderDeviceId to profile)
        return true
    }

    private fun handlePeerLifecycleSignalPacket(
        packet: ControlPacket.PeerLifecycleSignalPacket,
        btAddress: String?
    ) {
        when (packet.signal) {
            PeerLifecycleSignal.PEER_SERVICE_STOPPED,
            PeerLifecycleSignal.PEER_MANUAL_DISCONNECT -> {
                markPeerDormantStopped(packet.senderDeviceId, btAddress)
                authenticatedPeers.remove(packet.senderDeviceId)
                _negotiatedProfiles.value = _negotiatedProfiles.value - packet.senderDeviceId
                peerMap.remove(packet.senderDeviceId)
                hotspotCoordinator.onPeerServiceStopped(packet.senderDeviceId)
                publishPeersInternal()
                refreshHealthInternal("${packet.senderDeviceId} stopped cleanly (${packet.signal.name})")
            }
            PeerLifecycleSignal.PEER_FORGOT_TRUST -> {
                forgetPeerPermanently(
                    peerId = packet.senderDeviceId,
                    notifyRemotePeer = false
                )
            }
            PeerLifecycleSignal.PEER_SLEEP -> {
                refreshHealthInternal("${packet.senderDeviceId} entered low-power sleep")
            }
            PeerLifecycleSignal.PEER_RESUMED -> {
                clearDormantStoppedPeer(packet.senderDeviceId, btAddress)
                refreshHealthInternal("${packet.senderDeviceId} resumed")
            }
        }
    }

    private fun handleSafetyNumberSyncPacket(
        fallbackName: String?,
        packet: ControlPacket.SafetyNumberSyncPacket
    ) {
        if (packet.senderCertFingerprintSha256.isNotBlank()) {
            deviceTlsKeystore.verifyOrPinPeerFingerprint(
                peerId = packet.senderDeviceId,
                peerName = fallbackName ?: packet.senderDeviceId,
                observedFingerprintSha256 = packet.senderCertFingerprintSha256
            )
        }
    }

    private fun dispatchFeaturePacket(peerKey: String, packet: ControlPacket) {
        if (packet is ControlPacket.ModeToggleCommand &&
            (packet.targetDeviceId == "*" || packet.targetDeviceId == localDeviceId) &&
            packet.moduleToggles.isNotEmpty()
        ) {
            applyFeatureModuleToggles(packet.moduleToggles)
        }
        when (packet) {
            is ControlPacket.MeshEnvelopePacket -> offlineMeshCoordinator.onIncomingMeshEnvelope(packet)
            is ControlPacket.MeshStoreDigestPacket -> offlineMeshCoordinator.onIncomingStoreDigest(packet)
            is ControlPacket.TypingIndicatorPacket -> offlineMeshCoordinator.onIncomingTypingIndicator(packet)
            is ControlPacket.RemoteInputCommandPacket -> AutoBypassAccessibilityService.executeRemoteInputCommand(packet.commandJson)
            else -> Unit
        }
        scope.launch(Dispatchers.IO) {
            featureModuleRegistry.dispatchPacket(peerKey, packet)
        }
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

    private fun handleTransportDrop(peerId: String, droppedTransport: TransportType) {
        val stillOnTcp = lanTransport.hasPeer(peerId)
        val stillOnBt = bluetoothTransport.hasPeer(peerId)
        if (!stillOnTcp && !stillOnBt) {
            authenticatedPeers.remove(peerId)
            peerMap.remove(peerId)
            publishPeersInternal()
            val shouldHeal = !dormantStoppedPeers.contains(peerId) &&
                (isBackpackMode ||
                    (settingsStore.backgroundAutoReconnectDefault.value && settingsStore.savedPeers.value.isNotEmpty()))
            if (shouldHeal) scheduleBackoffHeal("Peer $peerId dropped ($droppedTransport)")
        } else {
            val fallback = if (stillOnTcp) TransportType.LAN_MDNS else TransportType.BLUETOOTH_RFCOMM
            peerMap[peerId]?.let {
                peerMap[peerId] = it.copy(activeTransport = fallback)
                publishPeersInternal()
            }
        }
        refreshHealthInternal()
    }

    private fun pruneStalePeers() {
        val cutoff = System.currentTimeMillis() - PEER_STALE_TIMEOUT_MS
        var changed = false
        peerMap.entries.removeIf { (id, state) ->
            val stale = state.lastSeenEpochMs < cutoff && !lanTransport.hasPeer(id) && !bluetoothTransport.hasPeer(id)
            if (stale) changed = true
            stale
        }
        if (changed) publishPeersInternal()
    }

    internal fun publishPeersInternal() {
        _peers.value = peerMap.values
            .filter { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED || it.isSavedPeer }
            .sortedWith(compareByDescending<PeerDeviceState> { it.isSavedPeer }.thenBy { it.customAliasName ?: it.deviceName })
    }

    internal fun emitIncomingPongInternal(pair: Pair<String, ControlPacket.ClockPingPong>) {
        _incomingPongs.tryEmit(pair)
    }

    internal fun getPrimaryLocalIpv4Internal(): String? = lanTransport.getPrimaryLocalIpv4()

    internal fun refreshHealthInternal(note: String? = null) {
        val current = _health.value
        val power = idlePowerController.powerState.value
        val btConnected = bluetoothTransport.connectedControlPeers().size
        val tcpConnected = lanTransport.connectedPeerIds().size
        val hasVerifiedPeer = peerMap.values.any { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED || it.isSavedPeer }
        val lifecycleState = when {
            activePendingPairing != null -> ConnectionLifecycleState.VERIFYING
            hasVerifiedPeer -> ConnectionLifecycleState.CONNECTED
            isScanningActive -> ConnectionLifecycleState.SEARCHING
            else -> ConnectionLifecycleState.IDLE
        }
        val pendingCount = synchronized(wakeQueueLock) { pendingWakeCommandQueue.size }
        _health.value = current.copy(
            localIpv4 = lanTransport.getPrimaryLocalIpv4(),
            isBluetoothEnabled = bluetoothTransport.isBluetoothEnabled(),
            bluetoothConnectedCount = btConnected,
            tcpConnectedCount = tcpConnected,
            txPacketCount = txPacketCounter.get(),
            rxPacketCount = rxPacketCounter.get(),
            lastWatchdogNote = note ?: current.lastWatchdogNote,
            powerTier = power.tier,
            heartbeatIntervalMs = power.heartbeatIntervalMs,
            powerStatusNote = power.statusNote,
            connectionLifecycleState = lifecycleState,
            pendingPairingSession = activePendingPairing,
            pendingWakeCommandCount = pendingCount
        )
    }

    internal fun replayActiveNotificationsToPeer(peerId: String) {
        val target = peerId.takeUnless { it.isBlank() }
        scope.launch {
            val activePackets = CallNotificationListener.collectActiveMirroredNotifications(
                context = context.applicationContext,
                settingsStore = settingsStore
            )
            activePackets.forEach { pkt ->
                sendPacket(pkt.copy(sourceDeviceId = localDeviceId), targetDeviceId = target)
            }
        }
    }

    fun requestInstantNotificationSync(targetPeerId: String? = null) {
        val cleanTarget = targetPeerId?.takeIf { it.isNotBlank() }
        sendPacket(
            ControlPacket.DataSyncRequest(scope = DataSyncScope.ALL),
            targetDeviceId = cleanTarget
        )
        replayActiveNotificationsToPeer(cleanTarget.orEmpty())
    }

    @SuppressLint("HardwareIds")
    private fun resolveLocalDeviceId(): String {
        val androidId = runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull()?.take(8)
        return "node-${androidId ?: "local01"}"
    }

    @SuppressLint("MissingPermission")
    private fun resolveLocalDeviceName(): String {
        val canReadBtName = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH_CONNECT
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val btAdapterName = if (canReadBtName) {
            runCatching {
                val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
                mgr?.adapter?.name?.trim()
            }.getOrNull()
        } else null
        val globalDeviceName = runCatching {
            Settings.Global.getString(context.contentResolver, "device_name")?.trim()
        }.getOrNull()
        val btSecureName = runCatching {
            Settings.Secure.getString(context.contentResolver, "bluetooth_name")?.trim()
        }.getOrNull()
        val macRegex = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
        val preferred = listOfNotNull(btAdapterName, globalDeviceName, btSecureName)
            .firstOrNull { it.isNotBlank() && !macRegex.matches(it) }
        if (!preferred.isNullOrBlank()) {
            if (!btAdapterName.isNullOrBlank() && !macRegex.matches(btAdapterName)) {
                cachedPreferredLocalDeviceName = btAdapterName
            }
            return preferred
        }
        return listOfNotNull(Build.MANUFACTURER, Build.MODEL)
            .joinToString(" ")
            .replaceFirstChar { it.uppercase() }
            .ifBlank { "Android Node" }
    }

    private fun flushLifecycleSignalAndCloseStreams(
        signal: PeerLifecycleSignal,
        targetPeerId: String?,
        reason: String
    ) {
        val packet = ControlPacket.PeerLifecycleSignalPacket(
            senderDeviceId = localDeviceId,
            signal = signal,
            reason = reason
        )
        runCatching {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(LIFECYCLE_FLUSH_TIMEOUT_MS) {
                    if (lanTransport.isRunning && lanTransport.connectedPeerIds().isNotEmpty()) {
                        lanTransport.sendPacket(targetPeerId, packet)
                    }
                    if (bluetoothTransport.connectedControlPeers().isNotEmpty()) {
                        bluetoothTransport.sendPacket(targetPeerId, packet)
                    }
                }
            }
        }
        if (targetPeerId == null) {
            activeBtAudioStreams.values.forEach { (input, output) ->
                runCatching { input.close() }
                runCatching { output.close() }
            }
            activeBtAudioStreams.clear()
        } else {
            val mac = settingsStore.getSavedPeer(targetPeerId)?.btMac?.uppercase()
            val keysToRemove = activeBtAudioStreams.keys.filter { key ->
                key.equals(targetPeerId, ignoreCase = true) ||
                    (!mac.isNullOrBlank() && key.equals(mac, ignoreCase = true))
            }
            keysToRemove.forEach { key ->
                activeBtAudioStreams.remove(key)?.let { (input, output) ->
                    runCatching { input.close() }
                    runCatching { output.close() }
                }
            }
        }
        val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        bleRoleBeaconManager.emitLifecycleTombstone(
            localDeviceId = localDeviceId,
            localDeviceName = localDeviceName,
            role = effectiveRole,
            isTablet = settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET,
            isStopped = signal == PeerLifecycleSignal.PEER_SERVICE_STOPPED || signal == PeerLifecycleSignal.PEER_MANUAL_DISCONNECT,
            isSleep = signal == PeerLifecycleSignal.PEER_SLEEP,
            durationMs = 2_500L
        )
    }

    private fun markPeerDormantStopped(peerId: String, btAddress: String? = null) {
        if (peerId.isNotBlank()) dormantStoppedPeers.add(peerId)
        if (!btAddress.isNullOrBlank()) dormantStoppedPeers.add(btAddress.trim().uppercase())
        settingsStore.findSavedPeerByIdOrMac(peerId, btAddress)?.let { saved ->
            if (saved.deviceId.isNotBlank()) dormantStoppedPeers.add(saved.deviceId)
            if (saved.btMac.isNotBlank()) dormantStoppedPeers.add(saved.btMac.trim().uppercase())
        }
    }

    private fun clearDormantStoppedPeer(peerId: String, btAddress: String? = null) {
        if (peerId.isNotBlank()) dormantStoppedPeers.remove(peerId)
        if (!btAddress.isNullOrBlank()) dormantStoppedPeers.remove(btAddress.trim().uppercase())
        settingsStore.findSavedPeerByIdOrMac(peerId, btAddress)?.let { saved ->
            if (saved.deviceId.isNotBlank()) dormantStoppedPeers.remove(saved.deviceId)
            if (saved.btMac.isNotBlank()) dormantStoppedPeers.remove(saved.btMac.trim().uppercase())
        }
    }

    private fun buildLocalCapabilityMatrixPacket(): ControlPacket.CapabilityMatrixPacket {
        val fw = backpackManager.state.value
        val power = idlePowerController.powerState.value
        val caps = getOrRefreshLocalCapabilities(hasSim = false, forceRefresh = false)
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val isBgRestricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { am?.isBackgroundRestricted == true }.getOrDefault(false)
        } else {
            false
        }
        return ControlPacket.CapabilityMatrixPacket(
            senderDeviceId = localDeviceId,
            osFlags = OsCompromiseFlags(
                isBatteryOptimizationExempt = fw.isIgnoringBatteryOptimizations,
                isDozeModeActive = fw.isDozeModeActive,
                isBatterySaverActive = fw.isBatterySaverActive,
                isBackgroundRestricted = isBgRestricted,
                isThermalThrottled = power.isThermalThrottled || fw.isThermalStatusThrottled,
                batteryPct = fw.batteryThermal.batteryPct,
                androidSdkVersion = Build.VERSION.SDK_INT
            ),
            transportFlags = TransportCapabilityFlags(
                supportsLanTcp = true,
                supportsWifiDirect = true,
                supports5Ghz = caps.supports5Ghz,
                supportsBleL2cap = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                supportsClassicRfcomm = true,
                supportsMtls = true,
                supportsLinkSeal = true
            ),
            mediaCommsFlags = MediaCommsCapabilityFlags(
                supportsSystemAudioCapture = caps.canCaptureSystemAudio,
                supportsLiveMic = true,
                supportsBtAudioStream = true,
                supportsCallRelay = caps.hasCallPermissions,
                supportsSmsRelay = caps.hasSmsPermissions,
                supportsNotificationMirror = caps.hasNotificationAccess,
                supportsRemoteScreen = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP,
                supportsFileTransfer = caps.hasStoragePermission
            )
        )
    }

    private fun sendCapabilityMatrixIfAuthenticated(peerId: String) {
        if (!authenticatedPeers.contains(peerId)) return
        sendPacket(buildLocalCapabilityMatrixPacket(), targetDeviceId = peerId, preferLowPowerBt = true)
    }

    fun reemitCapabilityMatrixToAuthenticatedPeers() {
        val snapshot = authenticatedPeers.toList()
        if (snapshot.isEmpty()) return
        val packet = buildLocalCapabilityMatrixPacket()
        snapshot.forEach { peerId ->
            sendPacket(packet, targetDeviceId = peerId, preferLowPowerBt = true)
        }
    }

    private fun evaluatePowerAndReemitCapabilities() {
        val fw = backpackManager.state.value
        val isBusy = audioEngine.state.value.isPlayingLocalMedia ||
            audioEngine.state.value.isStreamingRemoteFile ||
            fileAndStreamServer.state.value.activeTransfers.isNotEmpty()
        val isScreenOn = runCatching {
            context.applicationContext.getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true
        }.getOrDefault(true)
        val snap = idlePowerController.evaluatePowerState(
            batteryPct = fw.batteryThermal.batteryPct,
            tempCelsius = fw.batteryThermal.tempCelsius,
            isBackpackMode = _health.value.isBackpackMode,
            hasActiveTransfersOrStreams = isBusy,
            isScreenInteractive = isScreenOn,
            isBatterySaverActive = fw.isBatterySaverActive,
            isDozeModeActive = fw.isDozeModeActive,
            isPlatformThermalThrottled = fw.isThermalStatusThrottled
        )
        val prevTier = lastPowerTier
        lastPowerTier = snap.tier
        if (snap.tier == PowerTierState.ULTRA_LOW_BATTERY && prevTier != PowerTierState.ULTRA_LOW_BATTERY) {
            val sleepPacket = ControlPacket.PeerLifecycleSignalPacket(
                senderDeviceId = localDeviceId,
                signal = PeerLifecycleSignal.PEER_SLEEP,
                reason = "Ultra Low Battery (${fw.batteryThermal.batteryPct}%)"
            )
            sendPacket(sleepPacket, targetDeviceId = null, preferLowPowerBt = true)
            val effectiveRole = if (_health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
            bleRoleBeaconManager.emitLifecycleTombstone(
                localDeviceId = localDeviceId,
                localDeviceName = localDeviceName,
                role = effectiveRole,
                isTablet = settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET,
                isStopped = false,
                isSleep = true,
                durationMs = 2_500L
            )
            wifiDirectTransport.teardownGroup()
            if (lanTransport.isRunning) lanTransport.stop()
        } else if (prevTier == PowerTierState.ULTRA_LOW_BATTERY && snap.tier != PowerTierState.ULTRA_LOW_BATTERY) {
            sendPacket(
                ControlPacket.PeerLifecycleSignalPacket(
                    senderDeviceId = localDeviceId,
                    signal = PeerLifecycleSignal.PEER_RESUMED,
                    reason = "Battery recovered (${fw.batteryThermal.batteryPct}%)"
                ),
                targetDeviceId = null,
                preferLowPowerBt = true
            )
        }
        reemitCapabilityMatrixToAuthenticatedPeers()
        refreshHealthInternal()
    }

    private fun scheduleWifiQuiesceAfterTransfer() {
        wifiQuiesceJob?.cancel()
        wifiQuiesceJob = scope.launch {
            delay(WIFI_QUIESCE_DELAY_MS)
            val stillNoTransfers = fileAndStreamServer.state.value.activeTransfers.isEmpty() &&
                !audioEngine.state.value.isPlayingLocalMedia &&
                !audioEngine.state.value.isStreamingRemoteFile
            if (stillNoTransfers && !isBackpackMode && !hotspotWakeController.state.value.isActive) {
                if (_health.value.wifiDirectStatus.isGroupFormed) {
                    wifiDirectTransport.teardownGroup()
                }
                if (lanTransport.connectedPeerIds().isEmpty() && lanTransport.isRunning) {
                    lanTransport.stop()
                }
                refreshHealthInternal("Wi-Fi Direct / LAN auto-quiesced 30s after transfer")
            }
        }
    }

    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 5_000L
        private const val PEER_STALE_TIMEOUT_MS = 20_000L
        private const val WAKE_COMMAND_TTL_MS = 60_000L
        private const val MAX_WAKE_QUEUE_SIZE = 32
        private const val LIFECYCLE_FLUSH_TIMEOUT_MS = 150L
        private const val WIFI_QUIESCE_DELAY_MS = 30_000L
        val BACKOFF_STEPS_MS = longArrayOf(3_000L, 6_000L, 15_000L, 30_000L)
    }
}
