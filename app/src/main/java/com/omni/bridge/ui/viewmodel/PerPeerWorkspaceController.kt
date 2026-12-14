package com.omni.bridge.ui.viewmodel

import com.omni.bridge.CallActionType
import com.omni.bridge.CallLogRecord
import com.omni.bridge.ControlPacket
import com.omni.bridge.DataSyncScope
import com.omni.bridge.FileExplorerUiState
import com.omni.bridge.PeerCapabilityMatrix
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.PersonalDataSyncManager
import com.omni.bridge.PersonalDataUiState
import com.omni.bridge.RemoteDirectoryListing
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.SmsMessageEntry
import com.omni.bridge.SmsThreadSummary
import com.omni.bridge.SyncedContactEntry
import com.omni.bridge.transport.TransportRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * Isolated UI State for a single connected or saved companion peer device.
 * Zero cross-talk between devices: notifications, contacts, SMS, files, and capabilities
 * are strictly partitioned by [peerId].
 */
data class PeerWorkspaceUiState(
    val peerId: String,
    val mirroredNotifications: List<ControlPacket.MirroredNotificationPacket> = emptyList(),
    val contacts: List<SyncedContactEntry> = emptyList(),
    val callLogs: List<CallLogRecord> = emptyList(),
    val smsThreads: List<SmsThreadSummary> = emptyList(),
    val activeThreadMessages: List<SmsMessageEntry> = emptyList(),
    val activeThreadId: Long? = null,
    val currentDirectoryPath: String = "",
    val parentDirectoryPath: String? = null,
    val directoryEntries: List<RemoteFileEntry> = emptyList(),
    val storageFreeBytes: Long = 0L,
    val storageTotalBytes: Long = 0L,
    val capabilityMatrix: PeerCapabilityMatrix = PeerCapabilityMatrix(),
    val personalData: PersonalDataUiState = PersonalDataUiState(activePeerId = peerId),
    val fileState: FileExplorerUiState = FileExplorerUiState(),
    val isLoading: Boolean = false,
    val statusNote: String = ""
)

/**
 * Controller managing isolated per-peer workspace states (<400 lines).
 * Eliminates cross-talk between connected devices A and B by explicitly scoping
 * every notification, contact, message, and file action to a [peerId].
 */
class PerPeerWorkspaceController(
    private val scope: CoroutineScope,
    private val routerProvider: () -> TransportRouter?,
    private val personalDataManagerProvider: () -> PersonalDataSyncManager?,
    private val fileServerProvider: () -> RemoteFileAndStreamServer?
) {
    private val _workspacesByPeerId = MutableStateFlow<Map<String, PeerWorkspaceUiState>>(emptyMap())
    val workspacesByPeerId: StateFlow<Map<String, PeerWorkspaceUiState>> = _workspacesByPeerId.asStateFlow()

    private val _selectedWorkspacePeerId = MutableStateFlow<String?>(null)
    val selectedWorkspacePeerId: StateFlow<String?> = _selectedWorkspacePeerId.asStateFlow()

    val activeWorkspace: StateFlow<PeerWorkspaceUiState?> = combine(
        _workspacesByPeerId,
        _selectedWorkspacePeerId
    ) { map, selectedId ->
        selectedId?.let { map[it] }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    fun getWorkspace(peerId: String): PeerWorkspaceUiState {
        val cleanId = peerId.trim()
        return _workspacesByPeerId.value[cleanId] ?: PeerWorkspaceUiState(peerId = cleanId)
    }

    private fun updateWorkspace(peerId: String, transform: (PeerWorkspaceUiState) -> PeerWorkspaceUiState) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        _workspacesByPeerId.update { map ->
            val current = map[cleanId] ?: PeerWorkspaceUiState(peerId = cleanId)
            map + (cleanId to transform(current))
        }
    }

    fun openDeviceWorkspace(peerId: String, peerDevice: PeerDeviceState? = null, savedPeer: SavedPeerRecord? = null) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        _selectedWorkspacePeerId.value = cleanId

        val peerIp = peerDevice?.ipAddress ?: savedPeer?.lastIp
        val peerPort = if (peerDevice != null && peerDevice.httpStreamPort > 0) {
            peerDevice.httpStreamPort
        } else {
            RemoteFileAndStreamServer.HTTP_PORT
        }

        updateWorkspace(cleanId) { current ->
            val initialCap = peerDevice?.capabilities
                ?: current.capabilityMatrix.copy(
                    hasSimCard = savedPeer?.hasSimCard ?: current.capabilityMatrix.hasSimCard,
                    androidSdkVersion = savedPeer?.androidSdkVersion ?: current.capabilityMatrix.androidSdkVersion,
                    simSlotLabels = savedPeer?.simSlotLabels?.ifEmpty { current.capabilityMatrix.simSlotLabels }
                        ?: current.capabilityMatrix.simSlotLabels,
                    supportsDualSim = (savedPeer?.simSlotLabels?.size ?: 0) >= 2 || current.capabilityMatrix.supportsDualSim
                )
            current.copy(
                capabilityMatrix = initialCap,
                fileState = current.fileState.copy(
                    selectedPeerHost = peerIp ?: current.fileState.selectedPeerHost,
                    listeningPort = peerPort,
                    sessionAuthToken = initialCap.sessionAuthToken.ifBlank { current.fileState.sessionAuthToken }
                ),
                statusNote = "Workspace loaded for $cleanId"
            )
        }

        // Initialize personal data sync manager for this peer
        personalDataManagerProvider()?.let { mgr ->
            mgr.setActivePeerId(cleanId)
            onPersonalDataUpdated(cleanId, mgr.state.value)
        }

        // Request initial directory via HTTP if peer host IP is available, or via Bluetooth fallback!
        if (!peerIp.isNullOrBlank()) {
            fileServerProvider()?.let { server ->
                scope.launch {
                    server.fetchRemoteDirectory(peerIp, peerPort, "").onSuccess { listing ->
                        onDirectoryListingUpdated(cleanId, listing, peerIp, peerPort)
                    }
                }
            }
        } else if (peerDevice != null) {
            updateWorkspace(cleanId) { it.copy(isLoading = true, fileState = it.fileState.copy(isLoading = true)) }
            routerProvider()?.sendPacket(
                ControlPacket.BtFileListPacket(requestPath = ""),
                targetDeviceId = cleanId,
                preferLowPowerBt = true
            )
        }
    }

    fun closeDeviceWorkspace() {
        _selectedWorkspacePeerId.value = null
    }

    fun removePeerWorkspace(peerId: String) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        if (_selectedWorkspacePeerId.value?.equals(cleanId, ignoreCase = true) == true) {
            _selectedWorkspacePeerId.value = null
        }
        _workspacesByPeerId.update { map ->
            map.filterKeys { !it.equals(cleanId, ignoreCase = true) }
        }
    }

    /**
     * Fixes Bug N1: When `notif.isRemoved == true` (notification dismissed on the Host phone),
     * removes `notifKey` from `ws.mirroredNotifications` instead of prepending a blank ghost card!
     */
    fun onNotificationReceived(notif: ControlPacket.MirroredNotificationPacket) {
        val peerId = notif.sourceDeviceId.trim().ifBlank { _selectedWorkspacePeerId.value.orEmpty() }
        if (peerId.isBlank()) return
        updateWorkspace(peerId) { ws ->
            if (notif.isRemoved || (notif.title.isBlank() && notif.text.isBlank())) {
                ws.copy(
                    mirroredNotifications = ws.mirroredNotifications.filterNot { it.notifKey == notif.notifKey }
                )
            } else {
                val updated = listOf(notif) + ws.mirroredNotifications.filterNot { it.notifKey == notif.notifKey }
                ws.copy(mirroredNotifications = updated)
            }
        }
    }

    fun syncMirroredNotificationsFromRouter(
        allNotifications: List<ControlPacket.MirroredNotificationPacket>,
        fallbackPeerId: String? = null
    ) {
        val valid = allNotifications.filterNot { it.isRemoved || (it.title.isBlank() && it.text.isBlank()) }
        val grouped = valid.groupBy {
            it.sourceDeviceId.trim().ifBlank {
                fallbackPeerId?.trim().orEmpty().ifBlank { _selectedWorkspacePeerId.value.orEmpty() }
            }
        }
        grouped.forEach { (peerId, list) ->
            if (peerId.isNotBlank()) {
                updateWorkspace(peerId) { ws ->
                    val merged = (list + ws.mirroredNotifications)
                        .distinctBy { it.notifKey }
                        .sortedByDescending { it.timestamp }
                    ws.copy(mirroredNotifications = merged)
                }
            }
        }
    }

    fun removeNotificationLocally(peerId: String?, notificationKey: String) {
        val cleanId = peerId?.trim().orEmpty()
        routerProvider()?.notificationFilterManager?.removeLocalNotification(notificationKey)
        if (cleanId.isNotEmpty()) {
            updateWorkspace(cleanId) { ws ->
                ws.copy(mirroredNotifications = ws.mirroredNotifications.filterNot { it.notifKey == notificationKey })
            }
        } else {
            val updatedMap = _workspacesByPeerId.value.mapValues { (_, ws) ->
                ws.copy(mirroredNotifications = ws.mirroredNotifications.filterNot { it.notifKey == notificationKey })
            }
            _workspacesByPeerId.value = updatedMap
        }
    }

    fun onClearAllNotifications(peerId: String) {
        val cleanId = peerId.trim()
        val router = routerProvider()
        val routerKeys = router?.notificationFilterManager?.notificationsForPeer(cleanId)?.map { it.notifKey }.orEmpty()
        val currentKeys = (_workspacesByPeerId.value[cleanId]?.mirroredNotifications?.map { it.notifKey }.orEmpty() + routerKeys).distinct()
        updateWorkspace(cleanId) { ws ->
            ws.copy(mirroredNotifications = emptyList())
        }
        currentKeys.forEach { key ->
            router?.notificationFilterManager?.removeLocalNotification(key)
        }
        if (router != null && router.settingsStore.twoWayNotificationDismissSync.value) {
            currentKeys.forEach { key ->
                router.sendPacket(
                    ControlPacket.NotificationActionCommand(notifKey = key, dismiss = true),
                    targetDeviceId = cleanId
                )
            }
        }
    }

    fun onPeerTelemetryUpdated(peer: PeerDeviceState, savedPeer: SavedPeerRecord?) {
        val peerId = peer.deviceId.trim()
        if (peerId.isEmpty()) return
        updateWorkspace(peerId) { ws ->
            val resolvedCaps = peer.capabilities.let {
                if (!it.hasSimCard && savedPeer?.hasSimCard == true) it.copy(hasSimCard = true) else it
            }
            val resolvedHost = peer.ipAddress?.takeIf { it.isNotBlank() } ?: ws.fileState.selectedPeerHost
            val resolvedPort = if (peer.httpStreamPort > 0) peer.httpStreamPort else ws.fileState.listeningPort
            ws.copy(
                capabilityMatrix = resolvedCaps,
                fileState = ws.fileState.copy(
                    selectedPeerHost = resolvedHost,
                    listeningPort = resolvedPort,
                    sessionAuthToken = resolvedCaps.sessionAuthToken.ifBlank { ws.fileState.sessionAuthToken }
                )
            )
        }
    }

    /**
     * Synchronizes live streaming URLs, download/upload progress bars, Bluetooth fallback directory
     * listings, and transfer records from [RemoteFileAndStreamServer] into the active workspace's
     * [FileExplorerUiState] so playing media, browsing via BT, or downloading files inside
     * [DeviceWorkspaceScreen] updates the UI immediately!
     */
    fun onFileServerStateUpdated(serverState: FileExplorerUiState) {
        val activeId = _selectedWorkspacePeerId.value ?: return
        updateWorkspace(activeId) { ws ->
            val syncBtEntries = serverState.isBluetoothFallbackActive || ws.fileState.selectedPeerHost.isNullOrBlank()
            val nextCurrentPath = if (syncBtEntries) serverState.currentPath else ws.currentDirectoryPath
            val nextParentPath = if (syncBtEntries) serverState.parentPath else ws.parentDirectoryPath
            val nextEntries = if (syncBtEntries && (serverState.entries.isNotEmpty() || !serverState.isLoading)) {
                serverState.entries
            } else {
                ws.directoryEntries
            }
            val nextFreeBytes = if (syncBtEntries && serverState.totalSpaceBytes > 0L) serverState.freeSpaceBytes else ws.storageFreeBytes
            val nextTotalBytes = if (syncBtEntries && serverState.totalSpaceBytes > 0L) serverState.totalSpaceBytes else ws.storageTotalBytes

            ws.copy(
                isLoading = serverState.isLoading,
                currentDirectoryPath = nextCurrentPath,
                parentDirectoryPath = nextParentPath,
                directoryEntries = nextEntries,
                storageFreeBytes = nextFreeBytes,
                storageTotalBytes = nextTotalBytes,
                fileState = ws.fileState.copy(
                    isServerRunning = serverState.isServerRunning,
                    isLoading = serverState.isLoading,
                    isUploading = serverState.isUploading,
                    isDownloading = serverState.isDownloading,
                    isTransportElevating = serverState.isTransportElevating,
                    isBluetoothFallbackActive = serverState.isBluetoothFallbackActive,
                    currentPath = nextCurrentPath,
                    parentPath = nextParentPath,
                    entries = nextEntries,
                    freeSpaceBytes = nextFreeBytes,
                    totalSpaceBytes = nextTotalBytes,
                    transferProgress = serverState.transferProgress,
                    transferLabel = serverState.transferLabel,
                    activeStreamUrl = serverState.activeStreamUrl,
                    activeStreamTitle = serverState.activeStreamTitle,
                    activeStreamMimeType = serverState.activeStreamMimeType,
                    activeVideoStreamUrl = serverState.activeVideoStreamUrl,
                    activeVideoTitle = serverState.activeVideoTitle,
                    lastDownloadedFilePath = serverState.lastDownloadedFilePath,
                    lastError = serverState.lastError,
                    transferRecords = serverState.transferRecords,
                    requireFileAcceptConfirmation = serverState.requireFileAcceptConfirmation,
                    statusNote = serverState.statusNote
                )
            )
        }
    }

    fun onPersonalDataUpdated(peerId: String, state: PersonalDataUiState) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        updateWorkspace(cleanId) { ws ->
            ws.copy(
                contacts = state.contacts,
                callLogs = state.callHistory,
                smsThreads = state.smsThreads,
                activeThreadMessages = state.activeThreadMessages,
                activeThreadId = state.activeThreadId,
                personalData = state
            )
        }
    }

    fun onDirectoryListingUpdated(
        peerId: String,
        listing: RemoteDirectoryListing,
        peerHost: String? = null,
        peerPort: Int? = null
    ) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        updateWorkspace(cleanId) { ws ->
            ws.copy(
                isLoading = false,
                currentDirectoryPath = listing.currentPath,
                parentDirectoryPath = listing.parentPath,
                directoryEntries = listing.entries,
                storageFreeBytes = listing.freeSpaceBytes,
                storageTotalBytes = listing.totalSpaceBytes,
                fileState = ws.fileState.copy(
                    isLoading = false,
                    selectedPeerHost = peerHost ?: ws.fileState.selectedPeerHost,
                    listeningPort = peerPort ?: ws.fileState.listeningPort,
                    currentPath = listing.currentPath,
                    parentPath = listing.parentPath,
                    entries = listing.entries,
                    freeSpaceBytes = listing.freeSpaceBytes,
                    totalSpaceBytes = listing.totalSpaceBytes,
                    statusNote = "Loaded ${listing.entries.size} items"
                )
            )
        }
    }

    fun dialNumber(peerId: String, number: String, simSlotIndex: Int = -1) {
        val cleanId = peerId.trim()
        routerProvider()?.sendPacket(
            ControlPacket.CallActionCommand(
                cmd = CallActionType.DIAL,
                dialNumber = number.trim(),
                simSlotIndex = simSlotIndex
            ),
            targetDeviceId = cleanId
        )
    }

    fun sendSms(peerId: String, address: String, body: String, threadId: Long? = null, simSlotIndex: Int = -1) {
        val cleanId = peerId.trim()
        val cleanAddr = address.trim()
        val cleanBody = body.trim()
        if (cleanAddr.isEmpty() || cleanBody.isEmpty()) return
        val mgr = personalDataManagerProvider()
        if (mgr != null) {
            mgr.setActivePeerId(cleanId)
            mgr.sendReplyFromSecondary(cleanAddr, cleanBody, threadId, simSlotIndex)
            onPersonalDataUpdated(cleanId, mgr.state.value)
        } else {
            routerProvider()?.sendPacket(
                ControlPacket.SendSmsCommand(
                    recipient = cleanAddr,
                    body = cleanBody,
                    threadId = threadId,
                    simSlotIndex = simSlotIndex
                ),
                targetDeviceId = cleanId
            )
        }
    }

    fun selectSmsThread(peerId: String, threadId: Long, recipientAddress: String? = null) {
        val cleanId = peerId.trim()
        updateWorkspace(cleanId) { ws -> ws.copy(activeThreadId = threadId) }
        personalDataManagerProvider()?.let { mgr ->
            mgr.setActivePeerId(cleanId)
            // When inspecting a remote peer's workspace, always request thread messages from that remote peer!
            mgr.loadOrRequestThreadMessages(threadId, recipientAddress, isHubRole = false)
            onPersonalDataUpdated(cleanId, mgr.state.value)
        }
    }

    fun openDirectory(peerId: String, peerHost: String?, peerPort: Int, path: String) {
        val cleanId = peerId.trim()
        updateWorkspace(cleanId) { it.copy(isLoading = true, fileState = it.fileState.copy(isLoading = true)) }
        if (peerHost.isNullOrBlank()) {
            // Bluetooth fallback directory browse!
            routerProvider()?.sendPacket(
                ControlPacket.BtFileListPacket(requestPath = path),
                targetDeviceId = cleanId,
                preferLowPowerBt = true
            )
            return
        }
        scope.launch {
            fileServerProvider()?.fetchRemoteDirectory(peerHost, peerPort, path)?.onSuccess { listing ->
                onDirectoryListingUpdated(cleanId, listing, peerHost, peerPort)
            }?.onFailure { err ->
                updateWorkspace(cleanId) {
                    it.copy(
                        isLoading = false,
                        statusNote = err.message ?: "Browse failed",
                        fileState = it.fileState.copy(isLoading = false, lastError = err.message)
                    )
                }
            }
        }
    }

    fun downloadEntry(peerHost: String?, peerPort: Int, entry: RemoteFileEntry, destination: File) {
        if (peerHost.isNullOrBlank()) return
        scope.launch {
            fileServerProvider()?.downloadFile(peerHost, peerPort, entry.path, destination)
        }
    }

    fun selectBucketFilter(peerId: String, peerHost: String?, peerPort: Int, filter: com.omni.bridge.files.MediaBucketFilter) {
        val cleanId = peerId.trim()
        updateWorkspace(cleanId) {
            it.copy(
                isLoading = true,
                fileState = it.fileState.copy(isLoading = true, activeBucketFilter = filter)
            )
        }
        if (peerHost.isNullOrBlank()) {
            val reqPath = if (filter == com.omni.bridge.files.MediaBucketFilter.ALL) "" else "__BUCKET__:${filter.name}"
            routerProvider()?.sendPacket(
                ControlPacket.BtFileListPacket(requestPath = reqPath),
                targetDeviceId = cleanId,
                preferLowPowerBt = true
            )
            return
        }
        scope.launch {
            fileServerProvider()?.fetchRemoteDirectory(
                peerHost = peerHost,
                peerPort = peerPort,
                remotePath = if (filter == com.omni.bridge.files.MediaBucketFilter.ALL) "" else "",
                bucketFilter = filter
            )?.onSuccess { listing ->
                onDirectoryListingUpdated(cleanId, listing, peerHost, peerPort)
            }?.onFailure { err ->
                updateWorkspace(cleanId) {
                    it.copy(
                        isLoading = false,
                        statusNote = err.message ?: "Bucket browse failed",
                        fileState = it.fileState.copy(isLoading = false, lastError = err.message)
                    )
                }
            }
        }
    }

    fun mutateContact(peerId: String, command: ControlPacket.RemoteContactMutationCommand) {
        val cleanId = peerId.trim()
        personalDataManagerProvider()?.let { mgr ->
            mgr.setActivePeerId(cleanId)
            mgr.sendOrExecuteContactMutation(command, isHubRole = false)
            onPersonalDataUpdated(cleanId, mgr.state.value)
        } ?: run {
            routerProvider()?.sendPacket(command, targetDeviceId = cleanId)
        }
    }

    fun deleteCallLogs(peerId: String, callIds: List<Long>) {
        val cleanId = peerId.trim()
        personalDataManagerProvider()?.let { mgr ->
            mgr.setActivePeerId(cleanId)
            mgr.sendOrExecuteCallLogDelete(callIds, isHubRole = false)
            onPersonalDataUpdated(cleanId, mgr.state.value)
        } ?: run {
            routerProvider()?.sendPacket(
                ControlPacket.RemoteCallLogDeleteCommand(callIds = callIds),
                targetDeviceId = cleanId
            )
        }
    }

    /**
     * Fixes Mismatch R3: When requesting contacts, call logs, or SMS inside a remote peer's
     * workspace (`peerId`), always request the remote peer's data (`isHubRole = false`) even
     * when the local device is in `SIMULTANEOUS` mode!
     */
    fun requestSync(peerId: String, scope: DataSyncScope) {
        val cleanId = peerId.trim()
        personalDataManagerProvider()?.let { mgr ->
            mgr.setActivePeerId(cleanId)
            when (scope) {
                DataSyncScope.CONTACTS -> mgr.syncOrRequestContacts(isHubRole = false)
                DataSyncScope.CALL_HISTORY -> mgr.syncOrRequestCallHistory(isHubRole = false)
                DataSyncScope.SMS_THREADS, DataSyncScope.GET_THREAD_MESSAGES -> mgr.syncOrRequestSmsThreads(isHubRole = false)
                DataSyncScope.ALL -> mgr.requestAllDataFromHost(DataSyncScope.ALL)
            }
            onPersonalDataUpdated(cleanId, mgr.state.value)
        }
    }
}
