package com.omni.bridge.ui.viewmodel

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telephony.TelephonyManager
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.ControlPacket
import com.omni.bridge.DataSyncScope
import com.omni.bridge.DiscoveredBtDevice
import com.omni.bridge.DiscoveredLanPeer
import com.omni.bridge.MirroredNotificationPoster
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportType
import com.omni.bridge.WifiDirectPeerInfo
import com.omni.bridge.files.MediaBucketFilter
import com.omni.bridge.transport.RealHardwareTelemetryProvider
import com.omni.bridge.ui.BackpackScopeMode
import com.omni.bridge.ui.BridgeUiState
import com.omni.bridge.ui.onboarding.PermissionRequirementChecker
import com.omni.bridge.ui.onboarding.PreConnectScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * Handles remote File Explorer actions, peer connection/pairing/forget lifecycle,
 * mirrored notification replies/dismissal, pre-connect permission gating, and local device status reads.
 */
class BridgeFilesAndPeerLifecycleFacade(
    private val app: Application,
    private val scope: CoroutineScope,
    private val settingsStore: BridgeSettingsStore,
    private val hardwareTelemetryProvider: RealHardwareTelemetryProvider,
    private val uiState: MutableStateFlow<BridgeUiState>,
    private val connectedPeers: MutableStateFlow<List<PeerDeviceState>>,
    private val registry: BridgeSubsystemRegistry,
    private val workspaceController: PerPeerWorkspaceController,
    private val dualPersonaController: DualPersonaDialerController,
    private val localSimAndCommsHelper: BridgeLocalSimAndCommsHelper,
    private val isLocalDefaultDialerOrSms: StateFlow<Boolean>,
    private val activeCommsSource: StateFlow<CommsSourceTarget>
) {
    private var pendingPreConnectAction: (() -> Unit)? = null

    // File Explorer & Remote Streaming
    fun openFileExplorer() {
        val router = registry.activeRouter()
        router?.ensureFileServerStarted()
        if (connectedPeers.value.isEmpty() && uiState.value.savedPeers.isNotEmpty() && settingsStore.wakeOnDemandCommandsEnabled.value) {
            router?.wakeAndReconnectDefaultPeer()
        }
        registry.activeFileServer().onFileExplorerOpened(connectedPeers.value, uiState.value.transportHealth)
    }

    fun navigateRemotePath(path: String) {
        val peerId = uiState.value.selectedWorkspacePeerId
        val peer = connectedPeers.value.firstOrNull { peerId != null && it.deviceId == peerId }
            ?: connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
            ?: connectedPeers.value.firstOrNull()
        if (peer != null) {
            localSimAndCommsHelper.openDirectoryForPeer(peer.deviceId, path)
            return
        }
        val host = uiState.value.fileExplorer.selectedPeerHost
        val port = registry.activeFileServer().getListeningPort()
        if (host.isNullOrBlank() && connectedPeers.value.isEmpty()) {
            if (uiState.value.savedPeers.isNotEmpty() && settingsStore.wakeOnDemandCommandsEnabled.value) {
                registry.activeRouter()?.wakeAndReconnectDefaultPeer()
            }
        }
        scope.launch { registry.activeFileServer().fetchRemoteDirectory(host, port, path) }
    }

    fun selectRemoteBucketFilter(filter: MediaBucketFilter) {
        val peerId = uiState.value.selectedWorkspacePeerId
        val peer = connectedPeers.value.firstOrNull { peerId != null && it.deviceId == peerId }
            ?: connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
            ?: connectedPeers.value.firstOrNull()
        if (peer != null) {
            localSimAndCommsHelper.selectBucketFilterForPeer(peer.deviceId, filter)
            return
        }
        val host = uiState.value.fileExplorer.selectedPeerHost
        val port = registry.activeFileServer().getListeningPort()
        scope.launch {
            registry.activeFileServer().fetchRemoteDirectory(
                peerHost = host,
                peerPort = port,
                remotePath = "",
                bucketFilter = filter
            )
        }
    }

    fun downloadRemoteFile(entry: RemoteFileEntry, dest: File? = null) {
        val selectedPeerId = uiState.value.selectedWorkspacePeerId
        val peer = connectedPeers.value.firstOrNull { !selectedPeerId.isNullOrBlank() && it.deviceId == selectedPeerId }
            ?: connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
            ?: connectedPeers.value.firstOrNull()
        val isBtOnlyPeer = peer != null && peer.activeTransport == TransportType.BLUETOOTH_RFCOMM && peer.ipAddress.isNullOrBlank()
        val host = peer?.ipAddress?.takeIf { it.isNotBlank() }
            ?: if (isBtOnlyPeer) null else uiState.value.fileExplorer.selectedPeerHost
        val port = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else registry.activeFileServer().getListeningPort()
        val out = dest ?: File(RemoteFileAndStreamServer.defaultDownloadsDirectory(app), entry.name)
        val targetPeerId = (peer?.deviceId ?: selectedPeerId)?.takeIf { it.isNotBlank() }
        if (!host.isNullOrBlank()) {
            scope.launch {
                val res = registry.activeFileServer().downloadFile(host, port, entry.path, out)
                if (res.isFailure) {
                    registry.activeFileServer().requestBtFileDownload(entry) { pkt ->
                        registry.activeRouter()?.sendPacket(pkt, targetDeviceId = targetPeerId, preferLowPowerBt = true) ?: false
                    }
                }
            }
        } else {
            registry.activeFileServer().requestBtFileDownload(entry) { pkt ->
                registry.activeRouter()?.sendPacket(pkt, targetDeviceId = targetPeerId, preferLowPowerBt = true) ?: false
            }
        }
    }

    fun uploadLocalUriToPeer(sourceUri: Uri, destinationDir: String = "") {
        val selectedPeerId = uiState.value.selectedWorkspacePeerId
            ?: connectedPeers.value.firstOrNull()?.deviceId
            ?: uiState.value.savedPeers.firstOrNull()?.deviceId
            ?: ""
        val connectedPeer = connectedPeers.value.firstOrNull { it.deviceId == selectedPeerId }
            ?: connectedPeers.value.firstOrNull()
        val savedPeer = uiState.value.savedPeers.firstOrNull { it.deviceId == selectedPeerId }
            ?: uiState.value.savedPeers.firstOrNull()
        val peerName = connectedPeer?.customAliasName?.takeIf { it.isNotBlank() }
            ?: savedPeer?.customName?.takeIf { it.isNotBlank() }
            ?: connectedPeer?.deviceName
            ?: "Saved Device"
        val isBtOnlyPeer = connectedPeer != null &&
            connectedPeer.activeTransport == TransportType.BLUETOOTH_RFCOMM &&
            connectedPeer.ipAddress.isNullOrBlank()
        val peerIp = connectedPeer?.ipAddress?.takeIf { it.isNotBlank() }
            ?: if (isBtOnlyPeer) null else uiState.value.fileExplorer.selectedPeerHost
        val peerPort = if (connectedPeer != null && connectedPeer.httpStreamPort > 0) {
            connectedPeer.httpStreamPort
        } else {
            RemoteFileAndStreamServer.HTTP_PORT
        }
        val isBtConnected = connectedPeer != null && connectedPeer.activeTransport != TransportType.NONE
        val rawDest = destinationDir.ifBlank { uiState.value.fileExplorer.currentPath }
        val cleanDest = if (rawDest.startsWith("__BUCKET__:")) "" else rawDest

        registry.activeFileServer().enqueueOrSendUriToPeer(
            peerId = selectedPeerId,
            peerName = peerName,
            peerIp = peerIp,
            peerPort = peerPort,
            isBluetoothConnected = isBtConnected,
            sourceUri = sourceUri,
            destinationDir = cleanDest,
            onSendBtPacket = { pkt ->
                registry.activeRouter()?.sendPacket(pkt, targetDeviceId = selectedPeerId.ifBlank { null }, preferLowPowerBt = true) ?: false
            }
        )
    }

    fun streamRemoteMedia(entry: RemoteFileEntry) {
        val wsPeerId = uiState.value.selectedWorkspacePeerId
        val wsPeer = connectedPeers.value.firstOrNull { it.deviceId == wsPeerId }
            ?: connectedPeers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }
        val peerHost = wsPeer?.ipAddress ?: uiState.value.fileExplorer.selectedPeerHost.orEmpty()
        val peerPort = if (wsPeer != null && wsPeer.httpStreamPort > 0) wsPeer.httpStreamPort else registry.activeFileServer().getListeningPort()
        registry.activeFileServer().setActiveStreamTarget(entry, peerHost, peerPort)
    }

    fun requestHostStoragePermission(peerId: String? = null) {
        val targetId = peerId ?: uiState.value.selectedWorkspacePeerId
        registry.activeRouter()?.sendPacket(
            ControlPacket.RemotePermissionRequestPacket(
                requesterDeviceId = uiState.value.localNode.deviceId,
                requesterName = uiState.value.localNode.deviceName,
                permissionScope = "MANAGE_EXTERNAL_STORAGE"
            ),
            targetDeviceId = targetId?.takeIf { it.isNotBlank() }
        )
        navigateRemotePath(uiState.value.fileExplorer.currentPath)
    }

    // Peer Connection, Pairing & Forget Lifecycle
    fun connectSavedOrScannedPeer(device: DiscoveredBtDevice) {
        uiState.update { it.copy(isConnectingPeerId = device.peerDeviceId.ifBlank { device.macAddress }) }
        registry.activeRouter()?.connectBtDevice(device.macAddress)
    }

    fun connectSavedOrScannedPeer(peerId: String) {
        uiState.update { it.copy(isConnectingPeerId = peerId) }
        val saved = settingsStore.findSavedPeerByIdOrMac(peerId, peerId)
            ?: uiState.value.savedPeers.firstOrNull { it.deviceId == peerId || it.btMac.equals(peerId, ignoreCase = true) }
        val mac = saved?.btMac.orEmpty()
        val router = registry.activeRouter()
        if (mac.isNotBlank()) router?.connectBtDevice(mac)
        if (!saved?.lastIp.isNullOrBlank()) router?.connectSavedPeerByIp(saved!!.deviceId, saved.lastIp!!)
    }

    fun connectBluetoothDevice(macAddress: String) {
        uiState.update { it.copy(isConnectingPeerId = macAddress) }
        registry.activeRouter()?.connectBtDevice(macAddress)
    }

    fun connectLanPeer(peer: DiscoveredLanPeer) {
        uiState.update { it.copy(isConnectingPeerId = peer.deviceId.ifBlank { peer.host }) }
        registry.activeRouter()?.connectLanPeer(peer)
    }

    fun initiatePairingWithBtPeer(device: DiscoveredBtDevice) {
        val targetId = device.peerDeviceId.ifBlank { device.macAddress }
        uiState.update { it.copy(isConnectingPeerId = targetId) }
        val peerRole = device.advertisedRole ?: if (uiState.value.isHubRole) TopologyMode.RECEIVER else TopologyMode.HOST
        registry.activeRouter()?.initiatePairingWithPeer(
            peerDeviceId = targetId,
            peerDeviceName = device.name,
            peerRole = peerRole,
            transport = TransportType.BLUETOOTH_RFCOMM,
            btMac = device.macAddress
        )
    }

    fun initiatePairingWithLanPeer(peer: DiscoveredLanPeer) {
        uiState.update { it.copy(isConnectingPeerId = peer.deviceId.ifBlank { peer.host }) }
        registry.activeRouter()?.initiatePairingWithPeer(
            peerDeviceId = peer.deviceId,
            peerDeviceName = peer.deviceName,
            peerRole = peer.topologyMode,
            transport = TransportType.LAN_MDNS,
            ipAddress = peer.host
        )
    }

    fun connectWifiDirectPeer(peer: WifiDirectPeerInfo) {
        val targetId = peer.peerDeviceId.ifBlank { peer.deviceAddress }
        uiState.update { it.copy(isConnectingPeerId = targetId) }
        registry.activeRouter()?.initiateWifiDirectPairing(peer)
    }

    fun acceptIncomingPairing() {
        registry.activeRouter()?.acceptIncomingPairing()
        uiState.update { it.copy(isConnectingPeerId = null) }
    }

    fun declineIncomingPairing() {
        registry.activeRouter()?.declineIncomingPairing()
        uiState.update { it.copy(isConnectingPeerId = null) }
    }

    fun removeSavedPeer(deviceId: String) {
        val router = registry.activeRouter()
        if (router != null) {
            router.forgetPeerPermanently(
                peerId = deviceId,
                notifyRemotePeer = true,
                onPeerWiped = {
                    workspaceController.removePeerWorkspace(deviceId)
                    uiState.update { cur ->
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
            registry.activeDeviceTlsKeystore().removePinnedPeer(deviceId)
            registry.activeDeviceChatHubStore().deleteAllChatsForPeer(deviceId, setOfNotNull(saved?.btMac, saved?.lastIp))
            registry.activePersonalDataManager().clearPeerCache(deviceId)
            registry.fallbackNotificationFilterManager.clearNotificationsForPeer(deviceId)
            workspaceController.removePeerWorkspace(deviceId)
        }
        uiState.update { cur ->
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
        uiState.update { it.copy(isConnectingPeerId = cleanIp) }
        registry.activeRouter()?.connectSavedPeerByIp("manual-$cleanIp", cleanIp)
    }

    fun clearAllSavedDevices() {
        settingsStore.savedPeers.value.toList().forEach { removeSavedPeer(it.deviceId) }
        val coordinator = registry.activeAudioAccessoryCoordinator()
        settingsStore.savedAudioAccessories.value.toList().forEach { coordinator.removeAudioAccessory(it.macAddress) }
        settingsStore.clearAllSavedDevicesAndAccessories()
        registry.activePersonalDataManager().clearAllPeerCaches()
        uiState.update { cur ->
            cur.copy(savedPeers = emptyList(), selectedWorkspacePeerId = null, isConnectingPeerId = null)
        }
    }

    // Mirrored Notifications
    private fun resolveNotificationSourcePeer(key: String, explicitPeerId: String?): String? {
        explicitPeerId?.takeIf { it.isNotBlank() }?.let { return it }
        uiState.value.mirroredNotifications.firstOrNull { it.notifKey == key }?.sourceDeviceId
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return uiState.value.selectedWorkspacePeerId ?: connectedPeers.value.firstOrNull()?.deviceId
    }

    fun dismissMirroredNotification(key: String, peerId: String? = null) {
        val target = resolveNotificationSourcePeer(key, peerId)
        registry.activeRouter()?.sendNotificationAction(notifKey = key, dismiss = true, targetDeviceId = target)
        MirroredNotificationPoster.cancelMirroredNotification(app, key)
        workspaceController.removeNotificationLocally(target, key)
    }

    fun replyMirroredNotification(key: String, text: String, peerId: String? = null) {
        val target = resolveNotificationSourcePeer(key, peerId)
        if (text.startsWith("__ACTION__:")) {
            val label = text.removePrefix("__ACTION__:").trim()
            triggerMirroredNotificationQuickAction(key, label, target)
            return
        }
        registry.activeRouter()?.sendNotificationAction(notifKey = key, dismiss = false, replyText = text, targetDeviceId = target)
    }

    fun triggerMirroredNotificationQuickAction(key: String, actionLabel: String, peerId: String? = null) {
        val target = resolveNotificationSourcePeer(key, peerId)
        registry.activeRouter()?.sendNotificationAction(notifKey = key, dismiss = false, actionLabel = actionLabel, targetDeviceId = target)
    }

    fun requestInstantNotificationSync(peerId: String? = null) {
        val target = peerId ?: uiState.value.selectedWorkspacePeerId ?: connectedPeers.value.firstOrNull()?.deviceId
        val router = registry.activeRouter()
        if (router != null) {
            router.requestInstantNotificationSync(target)
        } else {
            registry.activePersonalDataManager().requestAllDataFromHost(DataSyncScope.ALL)
        }
    }

    // Pre-Connect Permissions & System Status
    fun setActiveCommsSource(source: CommsSourceTarget) {
        if (source is CommsSourceTarget.ThisDeviceLocalSim) {
            val missing = PermissionRequirementChecker.evaluateMissingRequirements(app, PreConnectScope.CALLS)
            if (missing.isNotEmpty()) {
                pendingPreConnectAction = { dualPersonaController.setCommsSource(source) }
                uiState.update { it.copy(missingPreConnectItems = missing, preConnectScope = PreConnectScope.CALLS) }
                return
            }
        }
        dualPersonaController.setCommsSource(source)
    }

    fun checkPermissionsOrRun(scope: PreConnectScope, action: () -> Unit) {
        val hasConnectedRemotePeer = connectedPeers.value.isNotEmpty() ||
            !uiState.value.selectedWorkspacePeerId.isNullOrBlank() ||
            uiState.value.savedPeers.isNotEmpty()
        val isRemoteCommsMode = activeCommsSource.value is CommsSourceTarget.RemotePeer ||
            (hasConnectedRemotePeer && !isLocalDefaultDialerOrSms.value)

        if ((scope == PreConnectScope.CALLS || scope == PreConnectScope.SMS) && isRemoteCommsMode) {
            action()
            return
        }
        if (scope == PreConnectScope.FILES && hasConnectedRemotePeer) {
            action()
            return
        }
        val missing = PermissionRequirementChecker.evaluateMissingRequirements(app, scope)
        if (missing.isEmpty()) {
            action()
        } else {
            pendingPreConnectAction = action
            uiState.update { it.copy(missingPreConnectItems = missing, preConnectScope = scope) }
        }
    }

    fun recheckPreConnectRequirements() {
        val scope = uiState.value.preConnectScope ?: return
        val missing = PermissionRequirementChecker.evaluateMissingRequirements(app, scope)
        if (missing.isEmpty()) proceedAfterPreConnectGrant() else uiState.update { it.copy(missingPreConnectItems = missing) }
    }

    fun dismissPreConnectSheet(proceedAnyway: Boolean) {
        if (proceedAnyway) proceedAfterPreConnectGrant() else dismissPreConnectSheet()
    }

    fun dismissPreConnectSheet() {
        pendingPreConnectAction = null
        uiState.update { it.copy(missingPreConnectItems = emptyList(), preConnectScope = null) }
    }

    fun proceedAfterPreConnectGrant() {
        val action = pendingPreConnectAction
        pendingPreConnectAction = null
        uiState.update { it.copy(missingPreConnectItems = emptyList(), preConnectScope = null) }
        refreshSystemStatus()
        action?.invoke()
    }

    fun refreshSystemStatus() {
        scope.launch(Dispatchers.Default) {
            val caps = PermissionRequirementChecker.buildCapabilityStatusList(app)
            val notifEnabled = PermissionRequirementChecker.isNotificationListenerEnabled(app)
            val localState = readLocalDeviceState(uiState.value.backpackScopeMode == BackpackScopeMode.LOCAL)
            uiState.update {
                it.copy(localNode = localState, capabilities = caps, isNotificationListenerConnected = notifEnabled)
            }
        }
    }

    fun readLocalDeviceState(isBackpack: Boolean): PeerDeviceState {
        val isTab = app.resources.configuration.smallestScreenWidthDp >= 600
        val hasSim = detectLocalSimPresence(app)
        val hw = hardwareTelemetryProvider.readLiveTelemetry()
        val allowReceiver = settingsStore.allowReceiverStudioBroadcast.value ||
            settingsStore.topologyMode.value == TopologyMode.SIMULTANEOUS
        val caps = PermissionRequirementChecker.readLocalCapabilities(app, hasSim, allowReceiverBroadcast = allowReceiver)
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

    private fun detectLocalSimPresence(context: Context): Boolean {
        val hasTelephony = context.packageManager?.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) == true
        if (!hasTelephony) return false
        return runCatching {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            when (tm?.simState ?: TelephonyManager.SIM_STATE_UNKNOWN) {
                TelephonyManager.SIM_STATE_ABSENT,
                TelephonyManager.SIM_STATE_NOT_READY,
                TelephonyManager.SIM_STATE_PERM_DISABLED -> false
                else -> true
            }
        }.getOrDefault(false)
    }
}
