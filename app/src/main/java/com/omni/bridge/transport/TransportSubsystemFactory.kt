package com.omni.bridge

import android.content.Context
import android.os.Build
import com.omni.bridge.data.ActivityLogCategory
import com.omni.bridge.transport.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Factory module extracted from [TransportRouter] to construct and wire all lazy and eager
 * transport, media, security, and companion subsystems with zero behavioral change.
 */
internal class TransportSubsystemFactory(
    private val context: Context,
    private val router: TransportRouter
) {
    fun createRadioLeaseManager(): CollaborativeRadioLeaseManager =
        CollaborativeRadioLeaseManager(
            onStopIdleWifiDirectSearch = {
                router.wifiDirectTransport.stopPeerDiscovery()
            },
            onQuiesceIdleLanDiscovery = {
                router.lanTransport.pauseIdleDiscovery()
            },
            onResumeDiscovery = {
                router.lanTransport.resumeDiscovery()
            },
            onRevertPeerToInitialTransport = { peerId, initialTransport ->
                if (initialTransport == TransportType.BLUETOOTH_RFCOMM || initialTransport == TransportType.BLE_GATT) {
                    router.switchPeerToBluetooth(peerId = peerId, reason = "chat_transfer_complete_return_initial")
                }
            }
        )

    fun createRemoteActionCoordinator(): RemoteActionCoordinator =
        RemoteActionCoordinator(
            appContext = context.applicationContext,
            localDeviceId = router.localDeviceId,
            localDeviceNameProvider = { router.localDeviceName },
            onSendPacketToPeer = { peerId, pkt ->
                router.sendPacket(pkt, targetDeviceId = peerId, preferLowPowerBt = true)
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
                        val peerHost = router.peerMap[resp.responderDeviceId]?.ipAddress
                        if (!peerHost.isNullOrBlank()) {
                            router.scope.launch(Dispatchers.IO) {
                                delay(900L)
                                router.fileAndStreamServer.fetchRemoteDirectory(peerHost, remotePath = resp.targetPath)
                            }
                        }
                    }
                    RemoteActionType.ACCESSIBILITY_SERVICE -> {
                        router.refreshHealthInternal("Other device opened Accessibility settings for Touchpad control")
                    }
                    RemoteActionType.REMOTE_HOTSPOT -> {
                        router.refreshHealthInternal("Other device activated High-Speed Hotspot")
                    }
                    else -> Unit
                }
            },
            onRequestLocalHotspotActivation = {
                router.requestHighBandwidthLink()
                true
            }
        )

    fun createClipboardAndQuickShareManager(): com.omni.bridge.clipboard.InstantDropManager =
        com.omni.bridge.clipboard.InstantDropManager(
            context = context.applicationContext,
            scope = router.scope,
            localDeviceIdProvider = { router.localDeviceId },
            localDeviceNameProvider = { router.localDeviceName },
            localIpv4Provider = { router.lanTransport.getPrimaryLocalIpv4() },
            httpPortProvider = { router.fileAndStreamServer.getListeningPort() },
            isHttpsActiveProvider = { router.fileAndStreamServer.isTlsActive() },
            lanHttpPortalEnabledProvider = { router.settingsStore.lanHttpPortalEnabled.value },
            httpCompatPortProvider = { router.fileAndStreamServer.getHttpCompatibilityPort() },
            isLowBatteryGatedProvider = { router.powerTaskGateMonitor.shouldPauseNonCriticalSync() },
            onSendPacket = { pkt -> router.sendPacket(pkt) },
            onEnsureHttpServerStarted = { router.ensureFileServerStarted() },
            onLocalClipboardPushed = { clipText ->
                if (router.remoteScreenHost.state.value.isHosting) {
                    router.remoteScreenHost.pushClipboardToConnectedClients(clipText)
                }
            }
        )

    fun createUniversalCastEngine(): com.omni.bridge.cast.UniversalCastEngine =
        com.omni.bridge.cast.UniversalCastEngine(
            context = context.applicationContext,
            scope = router.scope,
            isLowBatteryGatedProvider = { router.powerTaskGateMonitor.shouldPauseNonCriticalSync() },
            tlsContextProvider = { router.deviceTlsKeystore.buildMutualTlsContext() },
            preferredNetworkProvider = { targetIp ->
                if (targetIp.startsWith("192.168.49.")) router.qrPairingManager.activeWifiDirectNetwork else null
            }
        )

    fun createDeviceTlsKeystore(): com.omni.bridge.security.DeviceTlsKeystore =
        com.omni.bridge.security.DeviceTlsKeystore(
            context = context.applicationContext,
            localDeviceIdProvider = { router.localDeviceId }
        )

    fun createOfflineMeshCoordinator(): com.omni.bridge.mesh.OfflineMeshCoordinator =
        com.omni.bridge.mesh.OfflineMeshCoordinator(
            context = context.applicationContext,
            scope = router.scope,
            localDeviceIdProvider = { router.localDeviceId },
            localDeviceNameProvider = { router.localDeviceName },
            sharedMeshSecretProvider = { router.resolveActiveGroupMeshKeyInternal() },
            onSendViaBridgeTransports = { pkt -> router.sendPacket(pkt) },
            onL2capPsmChanged = { router.bleRoleBeaconManager.refreshAdvertisingIfActive() },
            onIncomingVoiceClipReady = { adpcm -> router.walkieTalkieController.playOfflineMeshVoiceClip(adpcm) }
        )

    fun createRemoteScreenHost(): com.omni.bridge.remote.RemoteScreenWebSocketServer =
        com.omni.bridge.remote.RemoteScreenWebSocketServer(
            context = context.applicationContext,
            localIpProvider = { router.lanTransport.getPrimaryLocalIpv4() },
            clipboardManager = router.clipboardAndQuickShareManager,
            tlsContextProvider = { router.deviceTlsKeystore.buildMutualTlsContext() },
            localCertFingerprintProvider = { router.deviceTlsKeystore.getLocalCertFingerprintHex() },
            onTrafficRecorded = { tx, rx ->
                router.networkTelemetrySampler.recordWebSocketFrameBytes(txDeltaBytes = tx, rxDeltaBytes = rx)
            }
        )

    fun createNativeRemoteViewer(): com.omni.bridge.remote.NativeRemoteViewerClient =
        com.omni.bridge.remote.NativeRemoteViewerClient(
            tlsContextProvider = { router.deviceTlsKeystore.buildMutualTlsContext() },
            localCertFingerprintProvider = { router.deviceTlsKeystore.getLocalCertFingerprintHex() },
            onRemoteClipboardReceived = { clipText ->
                router.clipboardAndQuickShareManager.onExternalTextClipboardReceived(clipText, "Remote Host")
            },
            onTrafficRecorded = { tx, rx, rttMs ->
                router.networkTelemetrySampler.recordWebSocketFrameBytes(txDeltaBytes = tx, rxDeltaBytes = rx)
                if (rttMs > 0f) router.networkTelemetrySampler.recordLatencySampleMs(rttMs)
            }
        )

    fun createWalkieTalkieController(): com.omni.bridge.audio.WalkieTalkieController =
        com.omni.bridge.audio.WalkieTalkieController(
            scope = router.scope,
            localDeviceIdProvider = { router.localDeviceId },
            onSendPacket = { pkt, targetId, preferBt ->
                router.sendPacket(pkt, targetDeviceId = targetId, preferLowPowerBt = preferBt)
            },
            onActivityLog = { title, detail, isErr ->
                router.activityLogStore.log(ActivityLogCategory.CALLS, title, detail, isError = isErr)
            },
            linkKeyProvider = { router.resolveActiveGroupMeshKeyInternal() }
        )

    fun createBleRoleBeaconManager(): BleRoleBeaconAndHandoverManager =
        BleRoleBeaconAndHandoverManager(
            context = context.applicationContext,
            onBeaconPeerDiscovered = { beacon ->
                if (beacon.isPeerStopped) {
                    router.markPeerDormantStoppedInternal(beacon.peerDeviceId, beacon.macAddress)
                    return@BleRoleBeaconAndHandoverManager
                }
                if ((beacon.peerDeviceId.isNotBlank() && router.dormantStoppedPeers.contains(beacon.peerDeviceId)) ||
                    router.dormantStoppedPeers.contains(beacon.macAddress.uppercase())
                ) {
                    router.clearDormantStoppedPeer(beacon.peerDeviceId, beacon.macAddress)
                    if (!router.watchdogHealer.isWatchdogActive && router._health.value.isStarted) {
                        router.watchdogHealer.scheduleBackoffHeal("Peer ${beacon.deviceName} woke via BLE beacon")
                    }
                }
                router.bluetoothTransport.upsertBleBeaconPeer(
                    macAddress = beacon.macAddress,
                    deviceName = beacon.deviceName,
                    rssi = beacon.rssi,
                    peerDeviceId = beacon.peerDeviceId,
                    advertisedRole = beacon.role,
                    isTablet = beacon.isTablet,
                    l2capPsm = beacon.l2capPsm,
                    bluetoothDevice = beacon.bluetoothDevice
                )
                val qrTargetId = router.pendingQrBtTargetDeviceId
                val qrTargetName = router.pendingQrBtTargetName
                val matchesQrTarget = BluetoothRfcommTransport.deviceIdsMatch(qrTargetId.orEmpty(), beacon.peerDeviceId) ||
                    BluetoothRfcommTransport.namesLikelySameDevice(qrTargetName.orEmpty(), beacon.deviceName)
                if (matchesQrTarget) {
                    val effectivePsm = if (beacon.l2capPsm > 0) beacon.l2capPsm else router.pendingQrBtTargetPsm
                    val canDialL2cap = effectivePsm > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    val knownClassicMac = router.bluetoothTransport.findMacByDeviceIdOrName(
                        targetDeviceId = qrTargetId.orEmpty(),
                        targetName = qrTargetName.orEmpty(),
                        preferClassicOnly = true
                    )
                    if (!knownClassicMac.isNullOrBlank()) {
                        router.clearPendingQrBtTargetInternal()
                        qrTargetId?.let { tid ->
                            router.pendingOutboundPairIntents[tid]?.let { intent ->
                                router.pendingOutboundPairIntents[knownClassicMac.uppercase()] = intent.copy(btMac = knownClassicMac)
                            }
                        }
                        router.connectBtDevice(knownClassicMac, l2capPsmOverride = effectivePsm)
                    } else if (canDialL2cap) {
                        router.clearPendingQrBtTargetInternal()
                        qrTargetId?.let { tid ->
                            router.pendingOutboundPairIntents[tid]?.let { intent ->
                                router.pendingOutboundPairIntents[beacon.macAddress.uppercase()] = intent.copy(btMac = beacon.macAddress)
                            }
                        }
                        router.connectBtDevice(beacon.macAddress, l2capPsmOverride = effectivePsm)
                    } else {
                        router.bluetoothTransport.startDiscoveryScan()
                        router.refreshHealthInternal("Found ${beacon.deviceName} — resolving Classic Bluetooth address...")
                    }
                }
            },
            l2capPsmProvider = { router.bluetoothTransport.listeningControlL2capPsm },
            blindTagSecretProvider = { router.resolveActiveGroupMeshKeyInternal() },
            discoveryArbiter = router.discoveryArbiter
        )

    fun createHotspotWakeController(): HotspotWakeController =
        HotspotWakeController(context) { ssid, passphrase ->
            val includePassphrase = router.settingsStore.allowHotspotPasswordSharing.value
            val candidateIp = router.lanTransport.getPrimaryLocalIpv4()
                ?.takeIf { it.startsWith("192.168.43.") || it.startsWith("192.168.49.") }
            val response = ControlPacket.HotspotWakeCommand(
                enableHotspot = true,
                preferredBand = router.hotspotWakeController.state.value.activeBand,
                preferredSsid = ssid,
                preferredPassphrase = if (includePassphrase) passphrase else null,
                targetIp = candidateIp
            )
            router.bluetoothTransport.sendPacket(null, response)
            router.refreshHealthInternal("Hotspot active: $ssid (${router.hotspotWakeController.state.value.activeBand.label})")
        }

    fun createLanTransport(): LanDiscoveryAndTcpTransport =
        LanDiscoveryAndTcpTransport(
            context = context,
            scope = router.scope,
            localDeviceId = router.localDeviceId,
            localDeviceName = router.localDeviceName,
            localHandshakeProvider = { router.buildLocalHandshakePacketInternal() },
            peerAuthVerifier = { peerId, token -> router.packetCoordinator.verifyPeerAuth(peerId, token) },
            isLowBatteryGatedProvider = { router.powerTaskGateMonitor.shouldPauseNonCriticalSync() },
            tlsContextProvider = { router.deviceTlsKeystore.buildMutualTlsContext() },
            blindTagSecretProvider = { router.resolveActiveGroupMeshKeyInternal() },
            localCertFingerprintProvider = { router.deviceTlsKeystore.getLocalCertFingerprintHex() },
            pairingSecretProvider = { router.qrPairingManager.getOrCreateSessionAuthToken() },
            onPeerEndpointDiscovered = { peerId, host, tcpPort, transport ->
                router.packetCoordinator.upsertDiscoveredPeer(peerId, host, tcpPort, transport)
            },
            onPacketReceived = { peerId, packet, transport ->
                router.handleIncomingPacketInternal(peerId, null, null, packet, transport)
            },
            onPeerDisconnected = { peerId, transport ->
                router.handleTransportDropInternal(peerId, transport)
            },
            onSocketConnected = { peerId, remoteIp ->
                val cleanId = peerId.takeUnless { it.startsWith("lan-") }.orEmpty()
                if (cleanId.isNotBlank() && router.settingsStore.getSavedPeer(cleanId) != null) {
                    router.clearConnectingPeerIfMatches(cleanId, remoteIp)
                }
            },
            onSocketConnectFailed = { peerIdOrHost, reason ->
                router.clearConnectingPeerIfMatches(peerIdOrHost)
                router.removePendingOutboundPairIntentInternal(peerIdOrHost, null, peerIdOrHost)
                val msg = "Wi-Fi connection failed ($reason)"
                router.setConnectAttemptStage(
                    targetKey = peerIdOrHost,
                    stage = ConnectAttemptStage.FAILED,
                    detail = msg,
                    errorReason = reason.ifBlank { msg },
                    transportLabel = "Wi-Fi"
                )
                router.refreshHealthInternal(msg)
            },
            localDeviceNameProvider = { router.localDeviceName },
            preferredNetworkProvider = { host ->
                when {
                    host.startsWith("192.168.49.") -> router.qrPairingManager.activeWifiDirectNetwork
                    else -> router.hotspotWakeController.activeHotspotNetwork.value
                }
            },
            isPeerPinnedProvider = { peerId ->
                router.deviceTlsKeystore.state.value.pinnedPeers.keys.any { it.equals(peerId, ignoreCase = true) }
            },
            isPeerForgottenProvider = { peerId ->
                router.isPeerForgotten(peerId, null)
            },
            inboundTlsContextProvider = {
                router.deviceTlsKeystore.buildMutualTlsContext(
                    strictPinningProvider = { !router.deviceTlsKeystore.isPairingWindowActive() },
                    allowUnpinnedPreAuthInbound = true
                )
            },
            discoveryArbiter = router.discoveryArbiter,
            showAllDiscoveryRolesProvider = { router.settingsStore.showAllDiscoveryRoles.value }
        )

    fun createWifiDirectTransport(): WifiDirectTransport =
        WifiDirectTransport(
            context = context,
            onGroupReady = { isGroupOwner, groupOwnerIp ->
                val effectiveRole = if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
                if (!router.lanTransport.isRunning) router.lanTransport.start(router._health.value.isHubRole, effectiveRole)
                router.ensureFileServerStarted()
                router.internetProxyServer.start()
                if (!isGroupOwner && groupOwnerIp.isNotBlank()) {
                    router.lanTransport.connectToHost(groupOwnerIp, LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT)
                    com.omni.bridge.network.CompanionInternetVpnService.startOrPrepare(
                        context.applicationContext,
                        groupOwnerIp,
                        router.internetProxyServer.listenPort
                    )
                }
                router.refreshHealthInternal(
                    if (isGroupOwner) "Wi-Fi Direct Group Owner ($groupOwnerIp)"
                    else "Wi-Fi Direct Client -> $groupOwnerIp"
                )
                if (router.fileAndStreamServer.state.value.isTransportElevating) {
                    router.fileAndStreamServer.onFileExplorerOpened(router.peers.value, router._health.value)
                }
            },
            onPeersUpdated = { devices ->
                router.refreshHealthInternal("Wi-Fi Direct peers: ${devices.size}")
            },
            discoveryArbiter = router.discoveryArbiter
        )

    fun createBluetoothTransport(): BluetoothRfcommTransport =
        BluetoothRfcommTransport(
            context = context,
            scope = router.scope,
            localHandshakeProvider = { router.buildLocalHandshakePacketInternal() },
            signalMonitor = router.signalMonitor,
            linkKeyProvider = { router.qrPairingManager.getOrCreateSessionAuthToken().toByteArray(Charsets.UTF_8) },
            savedAppPeerMacsProvider = {
                router.settingsStore.savedPeers.value.mapNotNull {
                    it.btMac.trim().uppercase().takeIf { mac -> mac.isNotEmpty() }
                }.toSet()
            },
            onControlL2capPsmChanged = {
                router.updateLocalL2capPsmInternal(router.bluetoothTransport.listeningControlL2capPsm)
                router.bleRoleBeaconManager.refreshAdvertisingIfActive()
            },
            onMultiplexedChannelPayload = { _, channelUuid, payload ->
                if (channelUuid == RfcommFrameMux.MESH_CHANNEL_UUID) {
                    val raw = runCatching { payload.toString(Charsets.UTF_8) }.getOrNull()
                    if (!raw.isNullOrBlank()) {
                        when (val meshPkt = PacketCodec.decodePacket(raw)) {
                            is ControlPacket.MeshEnvelopePacket -> router.offlineMeshCoordinator.onIncomingMeshEnvelope(meshPkt)
                            is ControlPacket.MeshStoreDigestPacket -> router.offlineMeshCoordinator.onIncomingStoreDigest(meshPkt)
                            is ControlPacket.TypingIndicatorPacket -> router.offlineMeshCoordinator.onIncomingTypingIndicator(meshPkt)
                            else -> Unit
                        }
                    }
                }
            },
            onPacketReceived = { peerKey, btAddress, btName, packet ->
                router.handleIncomingPacketInternal(peerKey, btAddress, btName, packet, TransportType.BLUETOOTH_RFCOMM)
            },
            onAudioStreamConnected = { peerKey, input, output ->
                router.onBtAudioStreamConnectedInternal(peerKey, input, output)
            },
            onPeerDisconnected = { peerKey ->
                router.activeBtAudioStreams.remove(peerKey)
                router.handleTransportDropInternal(peerKey, TransportType.BLUETOOTH_RFCOMM)
            },
            onBluetoothStateChanged = { enabled ->
                router.refreshHealthInternal(if (enabled) "Bluetooth adapter ON" else "Bluetooth adapter OFF")
                if (enabled && router._health.value.isStarted && !router._health.value.isBluetoothPausedOnHotspot) {
                    router.watchdogHealer.triggerSelfHealNow("Bluetooth restored")
                } else if (!enabled && router._health.value.isStarted && !router._health.value.isBluetoothPausedOnHotspot) {
                    router.watchdogHealer.scheduleBackoffHeal("Bluetooth dropped")
                }
            },
            onSocketConnected = { peerKey, macAddress ->
                val cleanId = peerKey.takeUnless { it.startsWith("bt-") }.orEmpty()
                val isSaved = (cleanId.isNotBlank() && router.settingsStore.getSavedPeer(cleanId) != null) ||
                    router.settingsStore.savedPeers.value.any { it.btMac.equals(macAddress, ignoreCase = true) }
                if (isSaved) {
                    router.clearConnectingPeerIfMatches(cleanId, macAddress)
                }
            },
            onSocketConnectFailed = { macAddress, reason ->
                router.clearConnectingPeerIfMatches(macAddress)
                router.removePendingOutboundPairIntentInternal(null, macAddress, null)
                if (router.isScanningActive) {
                    router.bleRoleBeaconManager.startRoleFilteredScan()
                }
                val msg = "Bluetooth connection failed ($reason)"
                router.setConnectAttemptStage(
                    targetKey = macAddress,
                    stage = ConnectAttemptStage.FAILED,
                    detail = reason.ifBlank { msg },
                    errorReason = reason.ifBlank { msg },
                    transportLabel = "Bluetooth"
                )
                router.refreshHealthInternal(msg)
            },
            onClassicPeerDiscovered = { classicDev ->
                val qrTargetId = router.pendingQrBtTargetDeviceId
                val qrTargetName = router.pendingQrBtTargetName
                if (!qrTargetId.isNullOrBlank() || !qrTargetName.isNullOrBlank()) {
                    val matched = BluetoothRfcommTransport.deviceIdsMatch(qrTargetId.orEmpty(), classicDev.peerDeviceId) ||
                        BluetoothRfcommTransport.namesLikelySameDevice(qrTargetName.orEmpty(), classicDev.name) ||
                        classicDev.supportsBridgeUuid
                    if (matched) {
                        val dialMac = classicDev.classicMacAddress.ifBlank { classicDev.macAddress }
                        val psmOverride = if (classicDev.l2capPsm > 0) classicDev.l2capPsm else router.pendingQrBtTargetPsm
                        router.clearPendingQrBtTargetInternal()
                        qrTargetId?.let { tid ->
                            router.pendingOutboundPairIntents[tid]?.let { intent ->
                                router.pendingOutboundPairIntents[dialMac.uppercase()] = intent.copy(btMac = dialMac)
                            }
                        }
                        router.connectBtDevice(dialMac, l2capPsmOverride = psmOverride)
                    }
                }
            },
            onConnectStageChanged = { macAddress, detail ->
                router.setConnectAttemptStage(
                    targetKey = macAddress,
                    stage = ConnectAttemptStage.CONNECTING,
                    detail = detail,
                    transportLabel = "Bluetooth"
                )
            }
        ).apply {
            isPeerForgottenProvider = { peerIdOrMac -> router.isPeerForgotten(peerIdOrMac, peerIdOrMac) }
        }

    fun createIdlePowerController(): IdlePowerStateController =
        IdlePowerStateController(
            onAlertTriggered = { alert ->
                router.sendPacket(alert.copy(deviceId = router.localDeviceId), targetDeviceId = null, preferLowPowerBt = true)
            }
        )

    fun createWatchdogHealer(): TransportWatchdogHealer =
        TransportWatchdogHealer(
            scope = router.scope,
            settingsStore = router.settingsStore,
            backpackManager = router.backpackManager,
            bluetoothTransport = router.bluetoothTransport,
            lanTransport = router.lanTransport,
            wifiDirectTransport = router.wifiDirectTransport,
            signalMonitor = router.signalMonitor,
            healthStateReader = { router._health.value },
            healthStateUpdater = { updater -> router._health.value = router._health.value.updater() },
            snapshotProvider = {
                val base = router.getLocalPeerSnapshot()
                val isBusy = router.audioEngine.state.value.isPlayingLocalMedia ||
                    router.audioEngine.state.value.isStreamingRemoteFile ||
                    router.fileAndStreamServer.state.value.activeTransfers.isNotEmpty()
                val isScreenOn = runCatching {
                    context.applicationContext.getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true
                }.getOrDefault(true)
                val fw = router.backpackManager.state.value
                router.idlePowerController.evaluatePowerState(
                    batteryPct = base.batteryPct,
                    tempCelsius = base.tempCelsius,
                    isBackpackMode = router._health.value.isBackpackMode,
                    hasActiveTransfersOrStreams = isBusy,
                    isScreenInteractive = isScreenOn,
                    isBatterySaverActive = fw.isBatterySaverActive,
                    isDozeModeActive = fw.isDozeModeActive,
                    isPlatformThermalThrottled = fw.isThermalStatusThrottled
                )
                base
            },
            reconnectSavedBtPeers = { router.reconnectSavedBluetoothPeers() },
            pruneStalePeersAction = { router.pruneStalePeersInternal() },
            refreshHealthAction = { note -> router.refreshHealthInternal(note) },
            txCounterIncrement = { router.txPacketCounter.incrementAndGet() },
            meshPeersProvider = { router.peers.value },
            heartbeatIntervalProvider = { router.idlePowerController.powerState.value.heartbeatIntervalMs },
            wifiThrottledProvider = { router.idlePowerController.powerState.value.isWifiRadioThrottled },
            isIdleEcoProvider = { router.idlePowerController.powerState.value.isIdleEcoMode },
            dormantStoppedPeersProvider = { router.dormantStoppedPeers.toSet() },
            onTransitionToPassiveBleScan = { targetMacs ->
                val power = router.idlePowerController.powerState.value
                router.bleRoleBeaconManager.startPassiveWakeScan(
                    savedPeerMacs = targetMacs,
                    useOpportunistic = power.isDozeModeActive || power.tier == PowerTierState.DEEP_DORMANT
                )
            },
            onHealEvent = { title, detail, isErr ->
                router.activityLogStore.log(ActivityLogCategory.HEALS, title, detail, isError = isErr)
            }
        )

    fun createHotspotCoordinator(): HotspotConnectionCoordinator =
        HotspotConnectionCoordinator(
            context = context.applicationContext,
            scope = router.scope,
            hotspotWakeController = router.hotspotWakeController,
            lanTransport = router.lanTransport,
            internetProxyServer = router.internetProxyServer,
            ensureFileServerStartedAction = { router.ensureFileServerStarted() },
            requestRemoteHotspotOverBtAction = { peerKey, enable, band ->
                router.requestRemoteHotspotOverBt(targetPeerKey = peerKey, enableHotspot = enable, preferredBand = band)
            },
            healthStateReader = { router._health.value },
            healthStateUpdater = { updater -> router._health.value = router._health.value.updater() },
            packetCoordinatorProvider = { router.packetCoordinator },
            sendPacketAction = { pkt, target, preferBt -> router.sendPacket(pkt, target, preferBt) },
            refreshHealthAction = { note -> router.refreshHealthInternal(note) },
            hasActivePeersProvider = { router.peerMap.isNotEmpty() || router.lanTransport.connectedPeerIds().isNotEmpty() }
        )

    fun createTempNearbyEngine(): TempNearbyBroadcastEngine =
        TempNearbyBroadcastEngine(
            context = context.applicationContext,
            scope = router.scope,
            localDeviceId = router.localDeviceId,
            localDeviceNameProvider = { router.localDeviceName },
            localIpv4Provider = {
                router._health.value.localIpv4?.takeIf { it.isNotBlank() }
                    ?: router._health.value.wifiDirectStatus.groupOwnerIp?.takeIf { it.isNotBlank() }
                    ?: router.lanTransport.getPrimaryLocalIpv4().orEmpty()
            },
            quickShareUrlProvider = {
                router.clipboardAndQuickShareManager.uiState.value.activeShareUrl
                    .ifBlank { router.clipboardAndQuickShareManager.uiState.value.authenticatedWebDropUrl }
            },
            activeMemberCountProvider = {
                (router.audioEngine.state.value.joinedGroupMemberIds.size + 1).coerceAtLeast(1)
            },
            isLowBatteryGatedProvider = { router.powerTaskGateMonitor.shouldPauseNonCriticalSync() },
            localCertFingerprintProvider = { router.deviceTlsKeystore.getLocalCertFingerprintHex() },
            onPinTempHostCert = { hostId, hostName, certFp ->
                router.deviceTlsKeystore.verifyOrPinPeerFingerprint(hostId, hostName, certFp)
            },
            onAllowedControlPacketReceived = { _, packet ->
                when (packet) {
                    is ControlPacket.MediaSyncCommand -> router.audioEngine.handleIncomingMediaSyncCommand(packet)
                    is ControlPacket.QuickShareOfferPacket -> {
                        val hostIp = router.tempNearbyEngine.state.value.activeGuestSession?.hostIp
                        router.clipboardAndQuickShareManager.onQuickShareOfferReceived(packet = packet, fallbackIp = hostIp)
                    }
                    is ControlPacket.StudioGroupUpdatePacket -> router.audioEngine.handleIncomingStudioGroupUpdate(packet)
                    is ControlPacket.StudioSpeakerConfigCommand -> router.audioEngine.handleIncomingSpeakerConfigCommand(packet)
                    is ControlPacket.StudioMemberMuteCommand -> router.audioEngine.handleIncomingMemberMuteCommand(packet)
                    else -> Unit
                }
            },
            wifiDirectTransport = router.wifiDirectTransport,
            qrPairingManager = router.qrPairingManager,
            discoveryArbiter = router.discoveryArbiter,
            canonicalPeerResolver = router.canonicalPeerResolver
        )

    fun createHeadphoneController(): HeadphoneMultipointController =
        HeadphoneMultipointController(
            context = context,
            onSendPacket = { router.sendPacket(it) }
        ).apply {
            onHardwareMultipointAction = { mac, isClaimingForCall ->
                router.audioAccessoryCoordinator.coordinateHardwareMultipointSwitch(mac, isClaimingForCall)
            }
        }

    fun createPersonalDataSyncManager(): PersonalDataSyncManager =
        PersonalDataSyncManager(
            context = context,
            localDeviceIdProvider = { router.localDeviceId },
            autoCopyOtpProvider = { router.settingsStore.autoCopyIncomingOtp.value },
            isBluetoothOnlyProvider = {
                val list = router.peers.value
                list.isNotEmpty() && list.all {
                    it.ipAddress.isNullOrBlank() && it.activeTransport == TransportType.BLUETOOTH_RFCOMM
                }
            },
            onIncomingSmsForVoiceAnnouncement = { senderName, body, ts ->
                router.voiceAnnouncementEngine.announceIncomingSmsIfEligible(
                    senderDisplayName = senderName,
                    body = body,
                    timestampMs = ts,
                    autoReadEnabled = router.settingsStore.autoReadIncomingSmsAloud.value
                )
            },
            onSendPacket = { pkt ->
                val candidatePeerId = router.personalDataSyncManager.state.value.activePeerId.takeIf { it.isNotBlank() }
                val requiredPerm = when (pkt) {
                    is ControlPacket.ContactsSyncPacket, is ControlPacket.RemoteContactMutationCommand -> PeerAccessPermission.CONTACTS
                    is ControlPacket.CallHistorySyncPacket, is ControlPacket.RemoteCallLogDeleteCommand -> PeerAccessPermission.CALLS
                    is ControlPacket.SmsSyncPacket, is ControlPacket.SendSmsCommand -> PeerAccessPermission.SMS
                    else -> null
                }
                if (requiredPerm != null) {
                    if (candidatePeerId != null) {
                        if (!router.isPermissionAllowedForPeer(candidatePeerId, requiredPerm)) {
                            false
                        } else {
                            router.sendPacket(pkt, targetDeviceId = candidatePeerId)
                        }
                    } else {
                        val targets = router.peerMap.keys.filter { router.isPermissionAllowedForPeer(it, requiredPerm) }
                        if (targets.isEmpty()) {
                            false
                        } else {
                            targets.any { router.sendPacket(pkt, targetDeviceId = it) }
                        }
                    }
                } else {
                    router.sendPacket(pkt, targetDeviceId = candidatePeerId)
                }
            }
        )

    fun createTelecomBridge(): CallerIdAndTelecomBridge =
        CallerIdAndTelecomBridge(
            context = context,
            headphoneController = router.headphoneController,
            onSendPacket = { pkt ->
                val targets = router.peerMap.keys.filter { router.isPermissionAllowedForPeer(it, PeerAccessPermission.CALLS) }
                if (router.peerMap.isNotEmpty() && targets.isEmpty()) {
                    false
                } else if (targets.size < router.peerMap.size) {
                    targets.any { router.sendPacket(pkt, targetDeviceId = it) }
                } else {
                    router.sendPacket(pkt)
                }
            },
            onCallEnded = { router.personalDataSyncManager.onCallEnded() },
            onHostIncomingCallHook = { packet ->
                val hasActiveAccessory = router.voiceAnnouncementEngine.isHostAudioAccessoryConnected(
                    extraBondedConnectedCheck = router.audioAccessoryCoordinator.uiState.value.liveStatesByMac.values.any {
                        it.connectionState == com.omni.bridge.audioaccessory.AudioAccessoryConnectionState.CONNECTED
                    } || router.headphoneController.state.value.bondedHeadphones.any { it.isConnected }
                )
                router.voiceAnnouncementEngine.announceIncomingCallIfEligible(
                    callId = packet.callId,
                    callerDisplayName = CallerIdAndTelecomBridge.resolveBestDisplayName(packet),
                    phoneNumber = packet.phoneNumber,
                    isSpam = packet.isSpam,
                    isReceiverDevice = false,
                    enabledOnReceiver = router.settingsStore.announceCallerIdOnReceiver.value,
                    enabledOnHostAccessories = router.settingsStore.announceCallerIdOnHostAccessories.value,
                    isHostAccessoryConnected = hasActiveAccessory
                )
            },
            onRemoteIncomingCallHook = { packet ->
                router.voiceAnnouncementEngine.announceIncomingCallIfEligible(
                    callId = packet.callId,
                    callerDisplayName = CallerIdAndTelecomBridge.resolveBestDisplayName(packet),
                    phoneNumber = packet.phoneNumber,
                    isSpam = packet.isSpam,
                    isReceiverDevice = true,
                    enabledOnReceiver = router.settingsStore.announceCallerIdOnReceiver.value,
                    enabledOnHostAccessories = router.settingsStore.announceCallerIdOnHostAccessories.value
                )
            },
            onCallTerminatedHook = { callId ->
                router.voiceAnnouncementEngine.stopSpeaking()
                router.voiceAnnouncementEngine.clearCallAnnouncementHistory(callId)
            }
        )

    fun createFileAndStreamServer(): RemoteFileAndStreamServer =
        RemoteFileAndStreamServer(
            context = context,
            port = RemoteFileAndStreamServer.HTTP_PORT,
            onRequestHighBandwidthElevation = { router.requestHighBandwidthLink() },
            sessionTokenProvider = { router.qrPairingManager.getOrCreateSessionAuthToken() },
            authorizedPeerIpsProvider = {
                val liveIps = router.peerMap.values
                    .filter { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
                    .mapNotNull { it.ipAddress }
                val activeTcpIps = router.lanTransport.connectedRemoteIps()
                (liveIps + activeTcpIps).toSet()
            },
            requireUserApprovalProvider = { router.settingsStore.requireFileAcceptConfirmation.value },
            tlsContextProvider = { router.deviceTlsKeystore.buildMutualTlsContext() },
            tlsSocketFactoryProvider = { router.deviceTlsKeystore.buildMutualTlsContext()?.socketFactory },
            tempStreamGrantValidator = { token -> router.tempNearbyEngine.isValidTempStreamGrant(token) },
            peerIdByIpProvider = { normalizedIp ->
                router.lanTransport.getPeerIdByClientIp(normalizedIp)
                    ?: router.peerMap.values.firstOrNull {
                        it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED &&
                            it.ipAddress?.let { ip -> CanonicalPeerResolver.normalizeClientIp(ip) } == normalizedIp
                    }?.deviceId
                    ?: router.canonicalPeerResolver.resolveCanonicalId(ipAddress = normalizedIp)
            },
            isFilesAllowedForPeer = { peerId ->
                router.isPermissionAllowedForPeer(peerId, PeerAccessPermission.FILES)
            },
            onRemoteStoragePermissionNeeded = { peerHost, remotePath ->
                val normHost = CanonicalPeerResolver.normalizeClientIp(peerHost)
                val targetPeerId = router.peerMap.values.firstOrNull {
                    it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED &&
                        it.ipAddress?.let { ip -> CanonicalPeerResolver.normalizeClientIp(ip) } == normHost
                }?.deviceId
                if (!targetPeerId.isNullOrBlank()) {
                    router.remoteActionCoordinator.sendSilentActionRequest(
                        peerId = targetPeerId,
                        actionType = RemoteActionType.STORAGE_PERMISSION,
                        reason = "Requested access to browse files on this device",
                        targetPath = remotePath
                    )
                }
            }
        ).apply {
            setLanHttpPortalEnabled(router.settingsStore.lanHttpPortalEnabled.value)
            quickShareResolver = { token -> router.clipboardAndQuickShareManager.resolveQuickShareToken(token) }
            quickDropAuthValidator = { candidate -> router.clipboardAndQuickShareManager.validateQuickDropKeyOrPin(candidate) }
            stagedQuickShareItemsProvider = { router.clipboardAndQuickShareManager.getHostedQuickShareItems() }
            onRequestBtFileList = { path ->
                router.sendPacket(ControlPacket.BtFileListPacket(requestPath = path), preferLowPowerBt = true)
            }
            activityLogger = { title, detail, isErr ->
                router.activityLogStore.log(ActivityLogCategory.FILES, title, detail, isError = isErr)
            }
            peerTokenResolver = { targetIp ->
                val normTargetIp = CanonicalPeerResolver.normalizeClientIp(targetIp)
                router.settingsStore.savedPeers.value.firstOrNull {
                    it.lastIp?.let { ip -> CanonicalPeerResolver.normalizeClientIp(ip) } == normTargetIp
                }?.sessionAuthToken?.takeIf { it.isNotBlank() }
                    ?: router.peerMap.values.firstOrNull {
                        it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED &&
                            it.ipAddress?.let { ip -> CanonicalPeerResolver.normalizeClientIp(ip) } == normTargetIp
                    }?.capabilities?.sessionAuthToken?.takeIf { it.isNotBlank() }
            }
        }

    fun createDeviceChatHubStore(): com.omni.bridge.data.DeviceChatAndMediaHubStore =
        com.omni.bridge.data.DeviceChatAndMediaHubStore(
            context = context.applicationContext,
            scope = router.scope,
            localDeviceIdProvider = { router.localDeviceId },
            localDeviceNameProvider = { router.localDeviceName },
            connectedPeerResolver = { peerId -> router.peerMap[peerId] },
            fileServerProvider = { router.fileAndStreamServer },
            onSendPacket = { pkt, targetId ->
                router.sendPacket(pkt, targetDeviceId = targetId, preferLowPowerBt = true)
            },
            onTriggerContinuousDiscoveryForOfflineTarget = { targetPeerId ->
                router.wakeAndReconnectDefaultPeer(targetPeerId)
            },
            autoSwitchWifiForFilesProvider = { router.settingsStore.chatAutoSwitchWifiForFiles.value },
            autoDownloadIncomingFilesProvider = { router.settingsStore.chatAutoDownloadIncomingFiles.value },
            onRequestInstantWifiForPeer = { targetPeerId ->
                router.switchPeerToWifi(
                    peerId = targetPeerId,
                    preferWifiDirect = false,
                    reason = "chat_file_transfer"
                )
            },
            onAcquireChatWifiLease = { targetPeerId, initialTransport ->
                router.radioLeaseManager.acquireLease(
                    reason = RadioLeaseReason.CHAT_FILE_TRANSFER,
                    peerId = targetPeerId,
                    initialTransport = initialTransport
                )
            },
            onReleaseChatWifiLease = { targetPeerId ->
                router.radioLeaseManager.releaseLease(
                    reason = RadioLeaseReason.CHAT_FILE_TRANSFER,
                    peerId = targetPeerId
                )
            }
        )

    fun createBackpackManager(): BackpackAndPowerManager =
        BackpackAndPowerManager(
            context = context,
            localDeviceId = router.localDeviceId,
            onSendPacket = { packet -> router.sendPacket(packet, preferLowPowerBt = true) },
            onBackpackChanged = { enabled ->
                router.isBackpackMode = enabled
                router._health.value = router._health.value.copy(isBackpackMode = enabled)
            },
            moduleController = object : ModuleLifecycleController {
                override fun onTruecallerScraperToggled(enabled: Boolean) =
                    router.telecomBridge.setTruecallerHarvesterEnabled(enabled)
                override fun onSingleHeadphoneBypassToggled(enabled: Boolean) {
                    router.headphoneController.setRoutingMode(
                        if (enabled) HeadphoneRoutingMode.SINGLE_POINT_BYPASS else HeadphoneRoutingMode.MULTIPOINT
                    )
                }
            },
            onPowerConstraintsChanged = {
                router.scope.launch { router.evaluatePowerAndReemitCapabilitiesInternal() }
            }
        )
}
