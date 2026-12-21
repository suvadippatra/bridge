package com.omni.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings
import com.omni.bridge.data.DeviceFormFactor
import com.omni.bridge.transport.*
import com.omni.bridge.ui.onboarding.PermissionRequirementChecker
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Local device identity, capability matrix negotiation, sub-state observation, eco step-down,
 * Wi-Fi auto-quiesce, and health snapshot builder extracted from [TransportRouter].
 */
internal class TransportHealthAndPowerHelper(
    private val context: Context,
    private val router: TransportRouter
) {
    @Volatile
    private var cachedPreferredLocalDeviceName: String? = null

    @Volatile
    private var cachedCapabilities: PeerCapabilityMatrix? = null

    @Volatile
    private var lastCapabilitiesRefreshEpochMs: Long = 0L

    @Volatile
    private var lastPowerTier: PowerTierState = PowerTierState.ACTIVE

    private var stateCollectorsJob: Job? = null
    private var wifiQuiesceJob: Job? = null
    private val lastSameWifiAutoUpgradeAttemptMs = ConcurrentHashMap<String, Long>()

    @SuppressLint("HardwareIds")
    fun resolveLocalDeviceId(): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.take(8)
        return "node-${androidId ?: "local01"}"
    }

    @SuppressLint("MissingPermission")
    fun resolveLocalDeviceName(): String {
        cachedPreferredLocalDeviceName?.let { return it }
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

    fun invalidateCapabilitiesCache() {
        cachedCapabilities = null
    }

    fun getOrRefreshLocalCapabilities(hasSim: Boolean, forceRefresh: Boolean = false): PeerCapabilityMatrix {
        val now = System.currentTimeMillis()
        val existing = cachedCapabilities
        val localFp = router.deviceTlsKeystore.getLocalCertFingerprintHex()
        if (!forceRefresh && existing != null && (now - lastCapabilitiesRefreshEpochMs) < 60_000L) {
            return existing.copy(
                hasSimCard = hasSim,
                allowReceiverStudioBroadcast = router.settingsStore.allowReceiverStudioBroadcast.value,
                certFingerprintSha256 = localFp
            )
        }
        val fresh = PermissionRequirementChecker.readLocalCapabilities(
            context = context,
            hasSimCard = hasSim,
            sessionAuthToken = router.qrPairingManager.getOrCreateSessionAuthToken()
        ).copy(certFingerprintSha256 = localFp)
        cachedCapabilities = fresh
        lastCapabilitiesRefreshEpochMs = now
        return fresh
    }

    fun buildLocalHandshakePacket(): ControlPacket.HandshakeHelloPacket {
        val (hasSim, _) = router.signalMonitor.readLocalCellularTelemetry()
        val caps = getOrRefreshLocalCapabilities(hasSim = hasSim, forceRefresh = true)
        val effectiveRole = when (val mode = router.settingsStore.topologyMode.value) {
            TopologyMode.SIMULTANEOUS -> if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
            else -> mode
        }
        return ControlPacket.HandshakeHelloPacket(
            deviceId = router.localDeviceId,
            deviceName = router.localDeviceName,
            isTablet = router.settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET,
            topologyMode = effectiveRole,
            capabilities = caps,
            initialTelemetry = runCatching { getLocalPeerSnapshot() }.getOrNull()
        )
    }

    fun getLocalPeerSnapshot(): PeerDeviceState {
        val fwState = router.backpackManager.state.value
        val audioState = router.audioEngine.state.value
        val activeTransport = when {
            router._health.value.wifiDirectStatus.isGroupFormed -> TransportType.WIFI_DIRECT
            router._health.value.hotspotWakeState.isActive ||
                router._health.value.hotspotWakeState.isClientBoundToRemoteHotspot -> TransportType.HOTSPOT_AP
            router.lanTransport.connectedPeerIds().isNotEmpty() -> TransportType.LAN_MDNS
            router.bluetoothTransport.connectedControlPeers().isNotEmpty() -> TransportType.BLUETOOTH_RFCOMM
            else -> TransportType.NONE
        }
        val firstBtPeer = router.bluetoothTransport.connectedControlPeers().firstOrNull()
        val sig = router.signalMonitor.readLocalSignalSnapshot(firstBtPeer)
        val hw = router.hardwareTelemetryProvider.readLiveTelemetry()
        val caps = getOrRefreshLocalCapabilities(hasSim = sig.hasSimCard)
        val effectiveRole = when (val mode = router.settingsStore.topologyMode.value) {
            TopologyMode.SIMULTANEOUS -> if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
            else -> mode
        }
        val realBatteryPct = hw.batteryPercent.takeIf { it >= 0 } ?: fwState.batteryThermal.batteryPct
        val realTempC = hw.batteryTempCelsius.takeIf { it > 0f } ?: fwState.batteryThermal.tempCelsius
        val realCellType = sig.cellularNetworkType.ifBlank {
            if (hw.isMobileDataActive) {
                hw.networkLabel.substringAfter("Wi-Fi + ").takeUnless { it == "Wi-Fi" || it == "Offline" }.orEmpty()
            } else {
                ""
            }
        }
        return PeerDeviceState(
            deviceId = router.localDeviceId,
            deviceName = router.localDeviceName,
            batteryPct = realBatteryPct,
            tempCelsius = realTempC,
            isCharging = hw.isCharging,
            isBackpackMode = fwState.isBackpackMode,
            activeTransport = activeTransport,
            connectedHeadsetName = fwState.connectedHeadsetName ?: router.headphoneController.state.value.targetHeadphoneName,
            isMultipointEnabled = router.headphoneController.state.value.routingMode == HeadphoneRoutingMode.MULTIPOINT,
            ipAddress = router.lanTransport.getPrimaryLocalIpv4(),
            httpStreamPort = router.fileAndStreamServer.getListeningPort(),
            lastSeenEpochMs = System.currentTimeMillis(),
            isTablet = router.settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET,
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

    fun observeSubStates() {
        stateCollectorsJob?.cancel()
        stateCollectorsJob = router.scope.launch {
            launch { router.wifiDirectTransport.status.collect { router._health.value = router._health.value.copy(wifiDirectStatus = it) } }
            launch { router.hotspotWakeController.state.collect { router._health.value = router._health.value.copy(hotspotWakeState = it) } }
            launch { router.settingsStore.savedPeers.collect { refreshPeersSavedMetadata() } }
            launch {
                router.lanTransport.discoveredLanPeers.collect { discoveredList ->
                    if (!router.settingsStore.autoSwitchSameWifiEnabled.value) return@collect
                    val now = System.currentTimeMillis()
                    discoveredList.forEach { lanPeer ->
                        val livePeer = router.peerMap[lanPeer.deviceId] ?: return@forEach
                        val isBluetoothOnly = (livePeer.activeTransport == TransportType.BLUETOOTH_RFCOMM ||
                            livePeer.activeTransport == TransportType.BLE_GATT) &&
                            livePeer.ipAddress.isNullOrBlank() &&
                            !router.lanTransport.hasPeer(lanPeer.deviceId)
                        if (!isBluetoothOnly) return@forEach
                        if (router.manualBluetoothPinnedPeers.containsKey(lanPeer.deviceId)) return@forEach
                        val lastAttempt = lastSameWifiAutoUpgradeAttemptMs[lanPeer.deviceId] ?: 0L
                        if (now - lastAttempt < 8_000L) return@forEach
                        lastSameWifiAutoUpgradeAttemptMs[lanPeer.deviceId] = now
                        router.ensureFileServerStarted()
                        router.internetProxyServer.start()
                        router.lanTransport.connectToHost(
                            host = lanPeer.host,
                            port = lanPeer.tcpPort,
                            expectedPeerId = lanPeer.deviceId
                        )
                        router.refreshHealthInternal("Same Wi-Fi detected — upgrading ${lanPeer.deviceName} to LAN...")
                    }
                }
            }
            launch {
                router.bluetoothTransport.discoveredDevices.collect {
                    val qrId = router.pendingQrBtTargetDeviceId
                    val qrName = router.pendingQrBtTargetName
                    if (!qrId.isNullOrBlank() || !qrName.isNullOrBlank()) {
                        val matchedMac = router.bluetoothTransport.findMacByDeviceIdOrName(qrId.orEmpty(), qrName.orEmpty())
                        if (!matchedMac.isNullOrBlank()) {
                            val psmOverride = router.pendingQrBtTargetPsm
                            router.clearPendingQrBtTargetInternal()
                            router.connectBtDevice(matchedMac, l2capPsmOverride = psmOverride)
                        }
                    }
                }
            }
            launch {
                var prevWifiThrottled = false
                router.idlePowerController.powerState.collect { power ->
                    if (power.isWifiRadioThrottled && !prevWifiThrottled) {
                        prevWifiThrottled = true
                        stepDownWifiRadiosForEco(power.statusNote)
                    } else if (!power.isWifiRadioThrottled && prevWifiThrottled) {
                        prevWifiThrottled = false
                        router.refreshHealthInternal("Active performance tier restored")
                    }
                }
            }
            launch {
                var lastSavedPath: String? = null
                var hadActiveTransfers = false
                router.fileAndStreamServer.state.collect { f ->
                    val savedPath = f.lastDownloadedFilePath
                    if (!savedPath.isNullOrBlank() && savedPath != lastSavedPath) {
                        lastSavedPath = savedPath
                        val savedFile = java.io.File(savedPath)
                        if (savedFile.exists()) {
                            router.deviceChatHubStore.onFileSavedLocally(savedFile.name, savedFile)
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

    fun cancelBackgroundJobs() {
        wifiQuiesceJob?.cancel()
        wifiQuiesceJob = null
        stateCollectorsJob?.cancel()
        stateCollectorsJob = null
    }

    fun stepDownWifiRadiosForEco(reason: String) {
        val isThermalEmergency = router.idlePowerController.powerState.value.isThermalThrottled
        if (!isThermalEmergency && (router.isBackpackMode ||
                router.hotspotWakeController.state.value.isActive ||
                router.lanTransport.connectedPeerIds().isNotEmpty())
        ) {
            return
        }
        runCatching {
            if (router._health.value.wifiDirectStatus.isGroupFormed) {
                router.wifiDirectTransport.teardownGroup()
            }
            router.hotspotWakeController.disconnectRemoteHotspot()
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (router.discoveryArbiter.canClearGlobalNetworkBinding()) {
                cm?.bindProcessToNetwork(null)
            }
            router.refreshHealthInternal("Eco step-down: $reason")
        }
    }

    private fun refreshPeersSavedMetadata() {
        var changed = false
        router.peerMap.keys.toList().forEach { peerId ->
            router.peerMap.computeIfPresent(peerId) { _, existing ->
                val enriched = router.packetCoordinator.enrichPeerWithSavedRecord(existing, btAddress = null)
                if (enriched != existing) changed = true
                enriched
            }
        }
        if (changed) router.publishPeersInternal()
    }

    fun refreshHealthInternal(note: String? = null) {
        val current = router._health.value
        val power = router.idlePowerController.powerState.value
        val btConnected = router.bluetoothTransport.connectedControlPeers().size
        val tcpConnected = router.lanTransport.connectedPeerIds().size
        val hasVerifiedPeer = router.peerMap.values.any {
            it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED || it.isSavedPeer
        }
        val lifecycleState = when {
            router.activePendingPairing != null -> ConnectionLifecycleState.VERIFYING
            hasVerifiedPeer -> ConnectionLifecycleState.CONNECTED
            router.isScanningActive -> ConnectionLifecycleState.SEARCHING
            else -> ConnectionLifecycleState.IDLE
        }
        router._health.value = current.copy(
            localIpv4 = router.lanTransport.getPrimaryLocalIpv4(),
            isBluetoothEnabled = router.bluetoothTransport.isBluetoothEnabled(),
            bluetoothConnectedCount = btConnected,
            tcpConnectedCount = tcpConnected,
            txPacketCount = router.txPacketCounter.get(),
            rxPacketCount = router.rxPacketCounter.get(),
            lastWatchdogNote = note ?: current.lastWatchdogNote,
            powerTier = power.tier,
            heartbeatIntervalMs = power.heartbeatIntervalMs,
            powerStatusNote = power.statusNote,
            connectionLifecycleState = lifecycleState,
            pendingPairingSession = router.activePendingPairing,
            pendingWakeCommandCount = router.pendingWakeCommandCountForTest()
        )
    }

    fun buildLocalCapabilityMatrixPacket(): ControlPacket.CapabilityMatrixPacket {
        val fw = router.backpackManager.state.value
        val power = router.idlePowerController.powerState.value
        val caps = getOrRefreshLocalCapabilities(hasSim = false, forceRefresh = false)
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val isBgRestricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { am?.isBackgroundRestricted == true }.getOrDefault(false)
        } else {
            false
        }
        return ControlPacket.CapabilityMatrixPacket(
            senderDeviceId = router.localDeviceId,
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

    fun sendCapabilityMatrixIfAuthenticated(peerId: String) {
        if (!router.authenticatedPeers.contains(peerId)) return
        router.sendPacket(buildLocalCapabilityMatrixPacket(), targetDeviceId = peerId, preferLowPowerBt = true)
    }

    fun reemitCapabilityMatrixToAuthenticatedPeers() {
        val snapshot = router.authenticatedPeers.toList()
        if (snapshot.isEmpty()) return
        val packet = buildLocalCapabilityMatrixPacket()
        snapshot.forEach { peerId ->
            router.sendPacket(packet, targetDeviceId = peerId, preferLowPowerBt = true)
        }
    }

    fun evaluatePowerAndReemitCapabilities() {
        val fw = router.backpackManager.state.value
        val isBusy = router.audioEngine.state.value.isPlayingLocalMedia ||
            router.audioEngine.state.value.isStreamingRemoteFile ||
            router.fileAndStreamServer.state.value.activeTransfers.isNotEmpty()
        val isScreenOn = runCatching {
            context.applicationContext.getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true
        }.getOrDefault(true)
        val snap = router.idlePowerController.evaluatePowerState(
            batteryPct = fw.batteryThermal.batteryPct,
            tempCelsius = fw.batteryThermal.tempCelsius,
            isBackpackMode = router._health.value.isBackpackMode,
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
                senderDeviceId = router.localDeviceId,
                signal = PeerLifecycleSignal.PEER_SLEEP,
                reason = "Ultra Low Battery (${fw.batteryThermal.batteryPct}%)"
            )
            router.sendPacket(sleepPacket, targetDeviceId = null, preferLowPowerBt = true)
            val effectiveRole = if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
            router.bleRoleBeaconManager.emitLifecycleTombstone(
                localDeviceId = router.localDeviceId,
                localDeviceName = router.localDeviceName,
                role = effectiveRole,
                isTablet = router.settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET,
                isStopped = false,
                isSleep = true,
                durationMs = 2_500L
            )
            router.wifiDirectTransport.teardownGroup()
            if (router.lanTransport.isRunning) router.lanTransport.stop()
        } else if (prevTier == PowerTierState.ULTRA_LOW_BATTERY && snap.tier != PowerTierState.ULTRA_LOW_BATTERY) {
            router.sendPacket(
                ControlPacket.PeerLifecycleSignalPacket(
                    senderDeviceId = router.localDeviceId,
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
        wifiQuiesceJob = router.scope.launch {
            delay(WIFI_QUIESCE_DELAY_MS)
            val stillNoTransfers = router.fileAndStreamServer.state.value.activeTransfers.isEmpty() &&
                !router.audioEngine.state.value.isPlayingLocalMedia &&
                !router.audioEngine.state.value.isStreamingRemoteFile
            if (stillNoTransfers && !router.isBackpackMode && !router.hotspotWakeController.state.value.isActive) {
                if (router._health.value.wifiDirectStatus.isGroupFormed) {
                    router.wifiDirectTransport.teardownGroup()
                }
                if (router.lanTransport.connectedPeerIds().isEmpty() && router.lanTransport.isRunning) {
                    router.lanTransport.stop()
                }
                refreshHealthInternal("Wi-Fi Direct / LAN auto-quiesced 30s after transfer")
            }
        }
    }

    companion object {
        private const val WIFI_QUIESCE_DELAY_MS = 30_000L
    }
}
