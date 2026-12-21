package com.omni.bridge

import com.omni.bridge.data.ConnectionPriority
import com.omni.bridge.data.DeviceFormFactor
import com.omni.bridge.transport.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lifecycle, discovery, connection, disconnect, forget, and drop-recovery helper extracted from [TransportRouter].
 */
internal class TransportLifecycleAndDiscoveryHelper(
    private val router: TransportRouter
) {
    fun start(hubMode: Boolean, backpackMode: Boolean) {
        router.isDestroyed = false
        router.isBackpackMode = backpackMode
        val sensitiveTerms = buildList {
            add(router.localDeviceId)
            add(router.localDeviceName)
            router.settingsStore.savedPeers.value.forEach { rec ->
                add(rec.deviceId)
                rec.customName?.let { add(it) }
                rec.savedHotspotSsid?.let { add(it) }
            }
        }
        com.omni.bridge.diagnostics.BugReportRedactor.registerSensitiveTerms(sensitiveTerms)
        val priority = router.settingsStore.connectionPriority.value
        val btLowPowerOnlyOnStartup = priority == ConnectionPriority.BLUETOOTH_LOW_POWER

        router._health.value = router._health.value.copy(
            isStarted = true,
            isHubRole = hubMode,
            isBackpackMode = backpackMode,
            isBluetoothPausedOnHotspot = false,
            localIpv4 = router.lanTransport.getPrimaryLocalIpv4(),
            isBluetoothEnabled = router.bluetoothTransport.isBluetoothEnabled()
        )

        val savedModules = router.settingsStore.powerModules.value
        val savedCalibration = router.settingsStore.audioCalibration.value
        val savedRoutingMode = router.settingsStore.headphoneRoutingMode.value
        val savedMac = router.settingsStore.savedHeadphoneMac.value

        router.powerTaskGateMonitor.start()
        router.clipboardAndQuickShareManager.start()
        val effectiveRole = if (hubMode) TopologyMode.HOST else TopologyMode.RECEIVER

        if (btLowPowerOnlyOnStartup) {
            router.bluetoothTransport.start()
            router.bleRoleBeaconManager.startAdvertisingRole(
                localDeviceId = router.localDeviceId,
                localDeviceName = router.localDeviceName,
                role = effectiveRole,
                isTablet = router.settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
            )
            router.wifiDirectTransport.stop()
        } else {
            router.lanTransport.start(hubMode, router.settingsStore.topologyMode.value)
            router.wifiDirectTransport.start()
            router.wifiDirectTransport.registerDnsSdRoleService(router.localDeviceId, router.localDeviceName, effectiveRole)
            router.internetProxyServer.start()
            if (router.bluetoothTransport.isBluetoothEnabled() && router.bluetoothTransport.hasConnectPermission()) {
                router.bluetoothTransport.start()
                router.bleRoleBeaconManager.startAdvertisingRole(
                    localDeviceId = router.localDeviceId,
                    localDeviceName = router.localDeviceName,
                    role = effectiveRole,
                    isTablet = router.settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
                )
            }
        }

        router.backpackManager.startWatchdogs()
        router.backpackManager.initializeModules(savedModules)
        router.backpackManager.setSpeakerFirewallEnabled(router.settingsStore.backpackSpeakerFirewallEnabled.value)
        router.backpackManager.setBackpackMode(backpackMode, broadcastToPeers = false)
        router.audioEngine.attachToRouter()
        router.audioEngine.applyCalibrationSettings(
            actionDelayMs = savedCalibration.actionDelayMs,
            masterSpeakerDelayMs = savedCalibration.masterSpeakerDelayMs,
            perDeviceOffsetMap = savedCalibration.perDeviceOffsetMap
        )
        router.audioEngine.setLocalSpeakerMonitorEnabled(router.settingsStore.localSpeakerMonitorEnabled.value)
        router.audioEngine.setAudioQualityPreset(router.settingsStore.audioQualityPreset.value)
        router.audioEngine.setAudioEqPreset(router.settingsStore.audioEqPreset.value)
        router.audioEngine.setEngineEnabled(true)
        router.headphoneController.start()
        router.headphoneController.setRoutingMode(savedRoutingMode)
        if (savedMac.isNotBlank()) router.headphoneController.selectTargetHeadphone(savedMac)
        router.telecomBridge.start()
        router.telecomBridge.setTruecallerHarvesterEnabled(savedModules.isTruecallerScraperEnabled)
        router.telecomBridge.setSelectedSimSlotIndex(router.settingsStore.preferredOutgoingSimSlot.value)
        router.personalDataSyncManager.start()
        router.personalDataSyncManager.setSmsSyncEnabled(true)
        router.personalDataSyncManager.setSelectedSimSlotIndex(router.settingsStore.preferredOutgoingSimSlot.value)
        CallNotificationListener.onNotificationCallback = { pkt ->
            if (pkt.isRemoved || router.notificationFilterManager.shouldForwardNotification(pkt.packageName)) {
                router.sendPacket(pkt.copy(sourceDeviceId = router.localDeviceId))
            }
        }
        router.fileAndStreamServer.setModuleEnabled(true)
        router.fileAndStreamServer.setRequireFileAcceptConfirmation(router.settingsStore.requireFileAcceptConfirmation.value)
        router.fileAndStreamServer.setLanHttpPortalEnabled(router.settingsStore.lanHttpPortalEnabled.value)
        router.scope.launch(Dispatchers.IO) {
            router.audioAccessoryCoordinator.start()
            router.desktopPresentationManager.startMonitoring()
            router.offlineMeshCoordinator.start()
            router.featureModuleRegistry.startAll()
        }

        router.healthAndPowerHelper.observeSubStates()
        router.watchdogHealer.startHeartbeatLoop()
        router.watchdogHealer.startWatchdogLoop()
        router.networkTelemetrySampler.start(
            peersProvider = { router.peers.value },
            wsHostActiveProvider = { router.remoteScreenHost.state.value.isHosting },
            wsHostClientsProvider = { router.remoteScreenHost.state.value.connectedClients },
            wsViewerConnectedProvider = { router.nativeRemoteViewer.state.value.isConnected },
            txPacketsProvider = { router.txPacketCounter.get() },
            rxPacketsProvider = { router.rxPacketCounter.get() },
            activeFileTransferBytesProvider = {
                router.fileAndStreamServer.state.value.transferRecords.sumOf { it.bytesTransferred.coerceAtLeast(0L) }
            }
        )
        router.refreshHealthInternal(
            if (btLowPowerOnlyOnStartup) "Bluetooth Low-Power Mode active (Wi-Fi & HTTP port 45457 dormant)"
            else "Hybrid transports active"
        )
    }

    fun stop() {
        flushLifecycleSignalAndCloseStreams(
            signal = PeerLifecycleSignal.PEER_SERVICE_STOPPED,
            targetPeerId = null,
            reason = "Service stopped"
        )
        router.healthAndPowerHelper.cancelBackgroundJobs()
        router.signalMonitor.unregister()
        router.networkTelemetrySampler.stop()
        router.watchdogHealer.cancelAll()
        CallNotificationListener.onNotificationCallback = null
        router.qrPairingManager.stopCameraQrScanner()
        router.universalCastEngine.stopAll()
        router.clipboardAndQuickShareManager.stop()
        router.powerTaskGateMonitor.stop()
        router.internetProxyServer.stop()
        router.fileAndStreamServer.stopServer()
        router.personalDataSyncManager.stop()
        router.telecomBridge.stop()
        router.headphoneController.stop()
        router.audioAccessoryCoordinator.stop()
        router.remoteScreenHost.stopHosting()
        router.nativeRemoteViewer.disconnect(keepViewerOpen = false)
        router.desktopPresentationManager.stopMonitoring()
        router.offlineMeshCoordinator.stop()
        try {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(1_500L) {
                    router.featureModuleRegistry.stopAll()
                }
            }
        } catch (_: Throwable) {
        }
        router.backpackManager.stopWatchdogs()
        router.hotspotCoordinator.stopAllTethering("Service stopped")
        router.lanTransport.stop()
        router.wifiDirectTransport.stop()
        router.bleRoleBeaconManager.stopScanning()
        router.bluetoothTransport.stop()
        router.isScanningActive = false
        router.activePendingPairing = null
        router.clearPendingQrBtTargetInternal()
        router.pendingOutboundPairIntents.clear()
        router.authenticatedPeers.clear()
        router.clearNegotiatedProfilesInternal()
        router._connectingPeerId.value = null
        router.peerMap.clear()
        router.publishPeersInternal()
        router._health.value = TransportHealthState(
            isStarted = false,
            localDeviceId = router.localDeviceId,
            lastWatchdogNote = "Stopped"
        )
    }

    fun destroy() {
        router.isDestroyed = true
        CallNotificationListener.onNotificationCallback = null
        router.qrPairingManager.stopCameraQrScanner()
        router.notificationFilterManager.destroy()
        router.fileAndStreamServer.destroy()
        router.personalDataSyncManager.destroy()
        router.telecomBridge.destroy()
        router.voiceAnnouncementEngine.destroy()
        router.headphoneController.destroy()
        router.walkieTalkieController.destroy()
        router.tempNearbyEngine.stopAll()
        router.audioEngine.release()
        router.packetCoordinator.destroy()
        stop()
        router.featureModuleRegistry.clear()
        router.scope.cancel()
    }

    fun setRole(hubMode: Boolean) {
        val discoveryRole = router.settingsStore.resolveDiscoveryRoleFilter()
        val preferBtOnly = router.settingsStore.connectionPriority.value == ConnectionPriority.BLUETOOTH_LOW_POWER
        router.scope.launch(Dispatchers.IO) {
            if (!preferBtOnly) {
                if (router.lanTransport.isRunning) {
                    router.lanTransport.updateRoleFilter(hubMode, discoveryRole)
                } else {
                    router.lanTransport.start(hubMode, discoveryRole)
                }
                router.wifiDirectTransport.start()
                router.wifiDirectTransport.registerDnsSdRoleService(router.localDeviceId, router.localDeviceName, discoveryRole)
            } else {
                router.wifiDirectTransport.stop()
                if (router.lanTransport.isRunning) {
                    router.lanTransport.updateRoleFilter(hubMode, discoveryRole)
                }
            }
            if (router.bluetoothTransport.isBluetoothEnabled()) {
                router.bleRoleBeaconManager.startAdvertisingRole(
                    localDeviceId = router.localDeviceId,
                    localDeviceName = router.localDeviceName,
                    role = discoveryRole,
                    isTablet = router.settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
                )
            }
        }
        router.healthAndPowerHelper.invalidateCapabilitiesCache()
        router._health.value = router._health.value.copy(isHubRole = hubMode)
        router.refreshHealthInternal("Discovery role: ${discoveryRole.label}")
    }

    fun connectLanPeer(peer: DiscoveredLanPeer) {
        router.clearPeerForgotten(peer.deviceId)
        router.clearDormantStoppedPeer(peer.deviceId)
        val targetKey = peer.deviceId.ifBlank { peer.host }
        router._connectingPeerId.value = targetKey
        router.setConnectAttemptStage(
            targetKey = targetKey,
            stage = ConnectAttemptStage.CONNECTING,
            detail = "Connecting over Wi-Fi (${peer.host})",
            targetName = peer.deviceName,
            transportLabel = "Wi-Fi"
        )
        router.scheduleConnectingPeerWatchdogInternal(targetKey, timeoutMs = 25_000L)
        router.scope.launch(Dispatchers.IO) {
            if (!router.lanTransport.isRunning) {
                router.lanTransport.start(router._health.value.isHubRole, router.settingsStore.resolveDiscoveryRoleFilter())
            }
            router.ensureFileServerStarted()
            router.lanTransport.connectToHost(peer.host, peer.tcpPort, expectedPeerId = peer.deviceId)
            router.refreshHealthInternal("Connecting to ${peer.deviceName} (${peer.host})...")
        }
    }

    fun connectSavedPeerByIp(peerId: String, ipAddress: String) {
        router.clearPeerForgotten(peerId)
        router.clearDormantStoppedPeer(peerId)
        if (router._connectingPeerId.value == null) {
            router._connectingPeerId.value = peerId.ifBlank { ipAddress }
            router.scheduleConnectingPeerWatchdogInternal(peerId.ifBlank { ipAddress })
        }
        router.scope.launch(Dispatchers.IO) {
            if (!router.lanTransport.isRunning) router.lanTransport.start(router._health.value.isHubRole)
            router.ensureFileServerStarted()
            router.lanTransport.broadcastDiscoveryBeaconOnce()
            router.lanTransport.connectToHost(
                host = ipAddress,
                port = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                expectedPeerId = peerId
            )
            router.refreshHealthInternal("Connecting over Wi-Fi TCP -> $ipAddress")
        }
    }

    fun reconnectSavedBluetoothPeers() {
        router.settingsStore.savedPeers.value
            .sortedByDescending { it.isDefault }
            .forEach { record ->
                if (record.btMac.isNotBlank() && !router.isPeerForgotten(record.deviceId, record.btMac)) {
                    router.bluetoothTransport.connectToDevice(record.btMac)
                }
            }
    }

    fun requestHighBandwidthLink(targetPeerId: String? = null) {
        router.scope.launch(Dispatchers.IO) {
            router.ensureFileServerStarted()
            val resolvedPeerId = targetPeerId?.takeIf { it.isNotBlank() } ?: router.peerMap.keys.firstOrNull()
            if (resolvedPeerId != null && router.lanTransport.hasPeer(resolvedPeerId)) {
                router.refreshHealthInternal("High-bandwidth Wi-Fi link already active")
                return@launch
            }
            if (resolvedPeerId == null && router.lanTransport.connectedPeerIds().isNotEmpty()) {
                router.refreshHealthInternal("High-bandwidth TCP link already active")
                return@launch
            }
            if (!router.lanTransport.isRunning) router.lanTransport.start(router._health.value.isHubRole)
            router.lanTransport.broadcastDiscoveryBeaconOnce()
            router.wifiDirectTransport.start()

            if (resolvedPeerId != null) {
                val localLanIp = router.lanTransport.getPrimaryLocalIpv4().orEmpty()
                val discoveredLan = router.lanTransport.discoveredLanPeers.value.firstOrNull { it.deviceId == resolvedPeerId }
                val savedSameSubnetIp = router.settingsStore.getSavedPeer(resolvedPeerId)?.lastIp?.takeIf {
                    router.isSameIpv4Subnet(localLanIp, it)
                }
                if (discoveredLan != null || !savedSameSubnetIp.isNullOrBlank()) {
                    router.switchPeerToWifi(resolvedPeerId, preferWifiDirect = false, reason = "high_bandwidth_request")
                    return@launch
                }
            }

            when (router.settingsStore.connectionPriority.value) {
                ConnectionPriority.WIFI_HOTSPOT_FIRST -> {
                    if (router.settingsStore.hotspotAutoWakeEnabled.value) {
                        router.escalateToSystemHotspot(HotspotBand.BAND_5GHZ, targetPeerKey = resolvedPeerId)
                    } else if (resolvedPeerId != null) {
                        router.switchPeerToWifi(resolvedPeerId, preferWifiDirect = true, reason = "high_bandwidth_request")
                    } else {
                        router.escalateToWifiDirect()
                    }
                }
                ConnectionPriority.WIFI_DIRECT_FIRST, ConnectionPriority.BLUETOOTH_LOW_POWER -> {
                    if (resolvedPeerId != null) {
                        router.switchPeerToWifi(resolvedPeerId, preferWifiDirect = true, reason = "high_bandwidth_request")
                    } else {
                        router.escalateToWifiDirect()
                    }
                }
            }
        }
    }

    fun triggerBluetoothReconnect() {
        router.scope.launch(Dispatchers.IO) {
            reconnectSavedBluetoothPeers()
            router.bluetoothTransport.connectToPairedDevices()
            router.refreshHealthInternal("Bluetooth RFCOMM scan/connect triggered")
        }
    }

    fun startBtDiscoveryScan(forceActiveClassicInquiry: Boolean = false): Boolean {
        router.isScanningActive = true
        val discoveryRole = router.settingsStore.resolveDiscoveryRoleFilter()
        router.scope.launch(Dispatchers.IO) {
            router.bluetoothTransport.start()
            router.bleRoleBeaconManager.startAdvertisingRole(
                localDeviceId = router.localDeviceId,
                localDeviceName = router.localDeviceName,
                role = discoveryRole,
                isTablet = router.settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
            )
            router.bleRoleBeaconManager.startRoleFilteredScan()
            val started = if (forceActiveClassicInquiry) {
                router.bluetoothTransport.clearAndRescanDiscovery(forceClassicInquiry = true)
            } else {
                router.bluetoothTransport.startDiscoveryScan()
            }
            router.discoveryArbiter.markRefreshed()
            router.refreshHealthInternal(
                if (started) "Searching nearby Bluetooth devices (${discoveryRole.label})..."
                else "BLE discovery scan active (${discoveryRole.label})"
            )
        }
        return true
    }

    fun startWifiDiscoveryScan(): Boolean {
        router.isScanningActive = true
        if (router.pendingOutboundPairIntents.isEmpty()) {
            router._connectingPeerId.value = null
        }
        val discoveryRole = router.settingsStore.resolveDiscoveryRoleFilter()
        router.scope.launch(Dispatchers.IO) {
            if (!router.lanTransport.isRunning) {
                router.lanTransport.start(router._health.value.isHubRole, discoveryRole)
            } else {
                router.lanTransport.updateRoleFilter(router._health.value.isHubRole, discoveryRole)
            }
            router.ensureFileServerStarted()
            router.lanTransport.clearAndRescanNow()
            router.wifiDirectTransport.start()
            router.wifiDirectTransport.registerDnsSdRoleService(router.localDeviceId, router.localDeviceName, discoveryRole)
            router.wifiDirectTransport.clearAndDiscoverPeers()
            router.discoveryArbiter.markRefreshed()
            router.refreshHealthInternal("Refreshing Wi-Fi & Wi-Fi Direct devices...")
        }
        return true
    }

    fun refreshNearbyDevices(mode: QrTransportMode? = null): Boolean {
        return when (mode) {
            QrTransportMode.BLUETOOTH -> startBtDiscoveryScan(forceActiveClassicInquiry = true)
            QrTransportMode.WIFI -> startWifiDiscoveryScan()
            null -> {
                startBtDiscoveryScan(forceActiveClassicInquiry = true)
                startWifiDiscoveryScan()
                router.tempNearbyEngine.clearAndRefreshDiscovery()
                true
            }
        }
    }

    fun cancelActiveConnectAttempt() {
        val current = router._connectAttempt.value
        val target = router._connectingPeerId.value ?: current?.peerKey
        router.bluetoothTransport.cancelConnectAttempt(target)
        router.qrPairingManager.releaseClientWifiDirectCallback()
        if (current == null || current.sessionKind == ConnectSessionKind.QUICK_SHARE) {
            router.tempNearbyEngine.leaveGuestSession()
        }
        router.removePendingOutboundPairIntentInternal(target, target, target)
        router._connectingPeerId.value = null
        router.activePendingPairing = null
        if (current != null) {
            router._connectAttempt.value = current.copy(
                stage = ConnectAttemptStage.CANCELLED,
                detail = "Cancelled",
                errorReason = null
            )
        }
        router.refreshHealthInternal("Connection attempt cancelled")
    }

    fun stopBtDiscoveryScan() {
        router.isScanningActive = false
        router.bleRoleBeaconManager.stopScanning()
        router.bluetoothTransport.stopDiscoveryScan()
        router.refreshHealthInternal("Discovery scan stopped")
    }

    fun connectBtDevice(macAddress: String, l2capPsmOverride: Int = 0) {
        val normalized = macAddress.trim().uppercase()
        router.clearPeerForgotten(normalized, normalized)
        router.settingsStore.findSavedPeerByIdOrMac(null, normalized)?.let {
            router.clearPeerForgotten(it.deviceId, it.btMac)
        }
        router.clearDormantStoppedPeer(normalized, normalized)
        router.bleRoleBeaconManager.stopScanning()
        if (normalized.isNotBlank()) {
            if (router._connectingPeerId.value == null) {
                router._connectingPeerId.value = normalized
                router.setConnectAttemptStage(
                    targetKey = normalized,
                    stage = ConnectAttemptStage.CONNECTING,
                    detail = "Dialing Bluetooth...",
                    targetName = router.settingsStore.findSavedPeerByIdOrMac(null, normalized)?.customName ?: normalized,
                    transportLabel = "Bluetooth"
                )
                router.scheduleConnectingPeerWatchdogInternal(normalized, timeoutMs = 30_000L)
            }
            if (!router.pendingOutboundPairIntents.containsKey(normalized)) {
                val saved = router.settingsStore.findSavedPeerByIdOrMac(null, normalized)
                val peerRole = if (router._health.value.isHubRole) TopologyMode.RECEIVER else TopologyMode.HOST
                val sessionId = "bt-pair-${System.currentTimeMillis()}"
                val initiatorNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
                val savedHmac = router.computeSavedTokenHmacHexInternal(
                    token = saved?.sessionAuthToken.orEmpty(),
                    sessionId = sessionId,
                    initiatorNonce = initiatorNonce,
                    initiatorDeviceId = router.localDeviceId
                )
                router.pendingOutboundPairIntents[normalized] = TransportRouter.OutboundPairIntent(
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
        router.scope.launch(Dispatchers.IO) {
            if (!router.bluetoothTransport.isRunning) router.bluetoothTransport.start()
            router.bluetoothTransport.connectToDevice(macAddress, l2capPsmOverride = l2capPsmOverride)
            router.refreshHealthInternal("Connecting Bluetooth -> $macAddress")
        }
    }

    fun disconnectBtDevice(macAddress: String) {
        router.scope.launch(Dispatchers.IO) {
            router.bluetoothTransport.disconnectDevice(macAddress)
            router.refreshHealthInternal("Disconnected Bluetooth RFCOMM -> $macAddress")
        }
    }

    fun setBluetoothEnabledWhileOnHotspot(enabled: Boolean, peerId: String? = null) {
        router.scope.launch(Dispatchers.IO) {
            if (!enabled) {
                router._health.value = router._health.value.copy(isBluetoothPausedOnHotspot = true)
                router.refreshHealthInternal("Bluetooth Control Spine in low-power standby (Wi-Fi active)")
            } else {
                router._health.value = router._health.value.copy(isBluetoothPausedOnHotspot = false)
                if (!router.bluetoothTransport.isRunning) router.bluetoothTransport.start()
                val savedMac = peerId?.let { router.settingsStore.getSavedPeer(it)?.btMac }
                if (!savedMac.isNullOrBlank()) {
                    router.bluetoothTransport.connectToDevice(savedMac)
                } else {
                    reconnectSavedBluetoothPeers()
                    router.bluetoothTransport.connectToPairedDevices()
                }
                router.refreshHealthInternal("Bluetooth RFCOMM active via saved MAC")
            }
        }
    }

    fun disconnectPeerKeepSaved(peerId: String) {
        router.scope.launch(Dispatchers.IO) {
            flushLifecycleSignalAndCloseStreams(
                signal = PeerLifecycleSignal.PEER_MANUAL_DISCONNECT,
                targetPeerId = peerId,
                reason = "Manual disconnect"
            )
            router.authenticatedPeers.remove(peerId)
            router.removeNegotiatedProfileInternal(peerId)
            router.peerMap[peerId]?.let { router.packetCoordinator.autoPersistConnectedPeer(it, btAddress = null) }
            router.settingsStore.disconnectPeerKeepSaved(peerId)
            val btMac = router.settingsStore.getSavedPeer(peerId)?.btMac ?: router.bluetoothTransport.getPeerMacAddress(peerId)
            if (!btMac.isNullOrBlank()) router.bluetoothTransport.disconnectDevice(btMac)
            else router.bluetoothTransport.disconnectDevice(peerId)
            router.lanTransport.disconnectPeer(peerId)
            router.peerMap.remove(peerId)
            if (router.lanTransport.connectedPeerIds().isEmpty()) {
                router.wifiDirectTransport.teardownGroup()
                router.qrPairingManager.releaseClientWifiDirectCallback()
                router.hotspotCoordinator.onPeerServiceStopped(peerId)
            }
            router.publishPeersInternal()
            router.refreshHealthInternal("Disconnected $peerId (kept in saved devices)")
        }
    }

    fun forgetPeerPermanently(
        peerId: String,
        notifyRemotePeer: Boolean = true,
        onPeerWiped: (() -> Unit)? = null
    ) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        router.scope.launch(Dispatchers.IO) {
            val saved = router.settingsStore.getSavedPeer(cleanId)
            val btMac = saved?.btMac?.takeIf { it.isNotBlank() } ?: router.bluetoothTransport.getPeerMacAddress(cleanId)
            val livePeer = router.peerMap[cleanId]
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

            router.markPeerForgottenInternal(cleanId, btMac)
            router.markPeerDormantStoppedInternal(cleanId, btMac)
            router.authenticatedPeers.remove(cleanId)
            router.removeNegotiatedProfileInternal(cleanId)
            router.removePendingOutboundPairIntentInternal(cleanId, btMac, livePeer?.ipAddress ?: saved?.lastIp)
            router.pendingQrPeerRecords.remove(cleanId)
            if (router.activePendingPairing?.peerDeviceId?.equals(cleanId, ignoreCase = true) == true) {
                router.activePendingPairing = null
            }

            if (!btMac.isNullOrBlank()) router.bluetoothTransport.disconnectDevice(btMac)
            router.bluetoothTransport.disconnectDevice(cleanId)
            router.lanTransport.disconnectPeer(cleanId)
            router.peerMap.remove(cleanId)

            router.settingsStore.removeSavedPeer(cleanId)
            router.deviceTlsKeystore.removePinnedPeer(cleanId)
            router.qrPairingManager.rotateSessionAuthToken()
            router.healthAndPowerHelper.invalidateCapabilitiesCache()

            router.deviceChatHubStore.deleteAllChatsForPeer(cleanId, aliasIds)
            router.personalDataSyncManager.clearPeerCache(cleanId)
            router.notificationFilterManager.clearNotificationsForPeer(cleanId)

            if (router.lanTransport.connectedPeerIds().isEmpty()) {
                router.wifiDirectTransport.teardownGroup()
                router.qrPairingManager.releaseClientWifiDirectCallback()
                router.hotspotCoordinator.onPeerServiceStopped(cleanId)
            }

            router.clearConnectingPeerIfMatches(cleanId, btMac)
            router.publishPeersInternal()
            onPeerWiped?.invoke()
            router.refreshHealthInternal("Forgot device and wiped trust keys & cached data")
        }
    }

    fun connectToWifiP2pPeer(deviceAddress: String, groupOwnerIntent: Int) {
        val discoveryRole = router.settingsStore.resolveDiscoveryRoleFilter()
        if (!router.lanTransport.isRunning) router.lanTransport.start(router._health.value.isHubRole, discoveryRole)
        router.wifiDirectTransport.start()
        router.wifiDirectTransport.connectToWifiP2pPeer(deviceAddress, groupOwnerIntent)
    }

    fun initiateWifiDirectPairing(peer: WifiDirectPeerInfo) {
        val targetId = peer.peerDeviceId.ifBlank { peer.deviceAddress }
        router._connectingPeerId.value = targetId
        router.setConnectAttemptStage(
            targetKey = targetId,
            stage = ConnectAttemptStage.JOINING_LINK,
            detail = "Connecting Wi-Fi Direct to ${peer.deviceName}",
            targetName = peer.deviceName,
            transportLabel = "Wi-Fi Direct"
        )
        router.scheduleConnectingPeerWatchdogInternal(targetId, timeoutMs = 35_000L)
        val saved = router.settingsStore.getSavedPeer(targetId)
        val sessionId = "p2p-pair-${System.currentTimeMillis()}"
        val initiatorNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
        val savedHmac = router.computeSavedTokenHmacHexInternal(
            token = saved?.sessionAuthToken.orEmpty(),
            sessionId = sessionId,
            initiatorNonce = initiatorNonce,
            initiatorDeviceId = router.localDeviceId
        )
        val p2pIntent = TransportRouter.OutboundPairIntent(
            sessionId = sessionId,
            peerDeviceId = targetId,
            peerDeviceName = peer.deviceName,
            peerRole = peer.role ?: (if (router._health.value.isHubRole) TopologyMode.RECEIVER else TopologyMode.HOST),
            transport = TransportType.WIFI_DIRECT,
            initiatorNonce = initiatorNonce,
            btMac = "",
            ipAddress = WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP,
            savedTokenHmac = savedHmac
        )
        if (targetId.isNotBlank()) router.pendingOutboundPairIntents[targetId] = p2pIntent
        if (peer.deviceAddress.isNotBlank()) router.pendingOutboundPairIntents[peer.deviceAddress.uppercase()] = p2pIntent
        router.pendingOutboundPairIntents[WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP] = p2pIntent

        val intent = if (router._health.value.isHubRole) {
            WifiDirectTransport.HUB_GROUP_OWNER_INTENT
        } else {
            WifiDirectTransport.COMPANION_GROUP_OWNER_INTENT
        }
        connectToWifiP2pPeer(peer.deviceAddress, intent)
        router.refreshHealthInternal("Connecting Wi-Fi Direct -> ${peer.deviceName}...")
    }

    fun flushLifecycleSignalAndCloseStreams(
        signal: PeerLifecycleSignal,
        targetPeerId: String?,
        reason: String
    ) {
        val packet = ControlPacket.PeerLifecycleSignalPacket(
            senderDeviceId = router.localDeviceId,
            signal = signal,
            reason = reason
        )
        runCatching {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(LIFECYCLE_FLUSH_TIMEOUT_MS) {
                    if (router.lanTransport.isRunning && router.lanTransport.connectedPeerIds().isNotEmpty()) {
                        router.lanTransport.sendPacket(targetPeerId, packet)
                    }
                    if (router.bluetoothTransport.connectedControlPeers().isNotEmpty()) {
                        router.bluetoothTransport.sendPacket(targetPeerId, packet)
                    }
                }
            }
        }
        if (targetPeerId == null) {
            router.activeBtAudioStreams.values.forEach { (input, output) ->
                runCatching { input.close() }
                runCatching { output.close() }
            }
            router.activeBtAudioStreams.clear()
        } else {
            val mac = router.settingsStore.getSavedPeer(targetPeerId)?.btMac?.uppercase()
            val keysToRemove = router.activeBtAudioStreams.keys.filter { key ->
                key.equals(targetPeerId, ignoreCase = true) ||
                    (!mac.isNullOrBlank() && key.equals(mac, ignoreCase = true))
            }
            keysToRemove.forEach { key ->
                router.activeBtAudioStreams.remove(key)?.let { (input, output) ->
                    runCatching { input.close() }
                    runCatching { output.close() }
                }
            }
        }
        val effectiveRole = if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        router.bleRoleBeaconManager.emitLifecycleTombstone(
            localDeviceId = router.localDeviceId,
            localDeviceName = router.localDeviceName,
            role = effectiveRole,
            isTablet = router.settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET,
            isStopped = signal == PeerLifecycleSignal.PEER_SERVICE_STOPPED || signal == PeerLifecycleSignal.PEER_MANUAL_DISCONNECT,
            isSleep = signal == PeerLifecycleSignal.PEER_SLEEP,
            durationMs = 2_500L
        )
    }

    fun handleTransportDrop(peerId: String, droppedTransport: TransportType) {
        val stillOnTcp = router.lanTransport.hasPeer(peerId)
        val stillOnBt = router.bluetoothTransport.hasPeer(peerId)
        if (!stillOnTcp && !stillOnBt) {
            router.authenticatedPeers.remove(peerId)
            router.peerMap.remove(peerId)
            router.publishPeersInternal()
            val shouldHeal = !router.dormantStoppedPeers.contains(peerId) &&
                (router.isBackpackMode ||
                    (router.settingsStore.backgroundAutoReconnectDefault.value && router.settingsStore.savedPeers.value.isNotEmpty()))
            if (shouldHeal) router.watchdogHealer.scheduleBackoffHeal("Peer $peerId dropped ($droppedTransport)")
        } else {
            val fallback = if (stillOnTcp) TransportType.LAN_MDNS else TransportType.BLUETOOTH_RFCOMM
            router.peerMap[peerId]?.let {
                router.peerMap[peerId] = it.copy(activeTransport = fallback)
                router.publishPeersInternal()
            }
        }
        router.refreshHealthInternal()
    }

    fun pruneStalePeers() {
        val cutoff = System.currentTimeMillis() - PEER_STALE_TIMEOUT_MS
        var changed = false
        router.peerMap.entries.removeIf { (id, state) ->
            val stale = state.lastSeenEpochMs < cutoff && !router.lanTransport.hasPeer(id) && !router.bluetoothTransport.hasPeer(id)
            if (stale) changed = true
            stale
        }
        if (changed) router.publishPeersInternal()
    }

    companion object {
        private const val PEER_STALE_TIMEOUT_MS = 20_000L
        private const val LIFECYCLE_FLUSH_TIMEOUT_MS = 150L
    }
}
