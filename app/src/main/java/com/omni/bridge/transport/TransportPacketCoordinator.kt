package com.omni.bridge

import android.content.Context
import android.util.Log
import com.omni.bridge.data.ActivityLogCategory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates incoming [ControlPacket] processing, peer state deduplication,
 * saved-peer metadata enrichment, 512-byte Bluetooth [ControlPacket.HeartbeatBurstPing]
 * echo/RTT handling, Offline File Transfer Queue auto-draining on reconnect, and
 * Host/Receiver Hotspot password privacy flows for [TransportRouter].
 */
class TransportPacketCoordinator(
    private val context: Context,
    private val router: TransportRouter,
    private val peerMap: ConcurrentHashMap<String, PeerDeviceState>
) {

    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastCallStatesByKey = ConcurrentHashMap<String, CallSyncState>()

    private val deduplicationCache = object : LinkedHashMap<String, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > 256
        }
    }

    private fun isDuplicatePacket(packet: ControlPacket): Boolean {
        val dedupKey = when (packet) {
            is ControlPacket.CallActionCommand -> "call_action:${packet.commandId}"
            is ControlPacket.MediaSyncCommand -> "media_sync:${packet.commandId}"
            is ControlPacket.NotificationActionCommand -> "notif_action:${packet.commandId}"
            is ControlPacket.NotificationDismissCommand -> "notif_dismiss:${packet.commandId}"
            is ControlPacket.ModeToggleCommand -> "mode_toggle:${packet.commandId}"
            is ControlPacket.SendSmsCommand -> "send_sms:${packet.requestId.ifBlank { packet.recipient + ":" + packet.body.hashCode() }}"
            else -> return false
        }
        val now = System.currentTimeMillis()
        synchronized(deduplicationCache) {
            val lastSeen = deduplicationCache[dedupKey]
            if (lastSeen != null && (now - lastSeen) < DEDUPLICATION_WINDOW_MS) {
                return true
            }
            deduplicationCache[dedupKey] = now
            return false
        }
    }

    fun canAcceptPeer(canonicalId: String): Boolean {
        if (canonicalId.isBlank()) return false
        if (router.settingsStore.getSavedPeer(canonicalId) != null) return true
        return router.hasActivePairingForPeer(canonicalId)
    }

    fun verifyPeerAuth(canonicalId: String, incomingToken: String): Boolean {
        if (!canAcceptPeer(canonicalId)) return false
        val saved = router.settingsStore.getSavedPeer(canonicalId)
        if (saved != null) {
            val expectedToken = saved.sessionAuthToken
            if (expectedToken.isNotBlank()) {
                val expectedBytes = expectedToken.toByteArray(Charsets.UTF_8)
                val incomingBytes = incomingToken.toByteArray(Charsets.UTF_8)
                return expectedBytes.size == incomingBytes.size &&
                    MessageDigest.isEqual(expectedBytes, incomingBytes)
            }
            return router.hasActivePairingForPeer(canonicalId)
        }
        return router.hasActivePairingForPeer(canonicalId)
    }

    fun upsertDiscoveredPeer(
        peerId: String,
        host: String,
        tcpPort: Int,
        transport: TransportType
    ) {
        if (peerId.isBlank() || peerId == router.localDeviceId) return
        val staleLanEntry = peerMap.remove("lan-$host")

        val existing = peerMap[peerId] ?: staleLanEntry
        val isSaved = router.settingsStore.getSavedPeer(peerId) != null
        val base = (existing ?: PeerDeviceState(
            deviceId = peerId,
            deviceName = peerId,
            batteryPct = 0,
            tempCelsius = 0f,
            isCharging = false,
            isBackpackMode = false,
            activeTransport = transport,
            hasLiveTelemetry = false,
            connectionLifecycleState = if (isSaved) ConnectionLifecycleState.CONNECTED else ConnectionLifecycleState.VERIFYING
        )).copy(
            deviceId = peerId,
            ipAddress = host,
            httpStreamPort = existing?.httpStreamPort ?: RemoteFileAndStreamServer.HTTP_PORT,
            activeTransport = pickHigherTransport(existing?.activeTransport, transport),
            lastSeenEpochMs = System.currentTimeMillis(),
            hasLiveTelemetry = existing?.hasLiveTelemetry ?: false
        )
        val updated = enrichPeerWithSavedRecord(base, btAddress = null)
        peerMap[peerId] = updated
        if (isSaved) {
            autoPersistConnectedPeer(updated, btAddress = null)
            router.clearConnectingPeerIfMatches(peerId, host)
        }
        router.publishPeersInternal()
        router.flushPendingWakeCommands(peerId)
        router.replayActiveNotificationsToPeer(peerId)
        router.triggerAutoPersonalDataSyncOnConnect(peerId)
        router.activityLogStore.log(
            ActivityLogCategory.HEALS,
            "Wi-Fi peer linked",
            "${updated.customAliasName ?: updated.deviceName} ($host)"
        )
        router.fileAndStreamServer.drainOfflineQueueForPeer(updated) { pkt ->
            router.sendPacket(pkt, targetDeviceId = peerId, preferLowPowerBt = true)
        }
        if (router.fileAndStreamServer.state.value.isTransportElevating) {
            router.ensureFileServerStarted()
            router.fileAndStreamServer.onFileExplorerOpened(router.peers.value, router.health.value)
        }
    }

    fun isPacketAllowedForTier(tier: PeerTrustTier, packet: ControlPacket): Boolean {
        if (tier == PeerTrustTier.OWNER_TRUSTED) return true
        // Zero-Trust Campus Circle (GROUP_PEER): hard-deny calls, SMS, notifications,
        // hotspot wake, remote screen, and private file/personal-data commands; allowlist only
        // session/transport setup, Mesh, Group Walkie-Talkie, GroupDrop, FindMy/Location, and LectureAudio.
        return when (packet) {
            // Hard-denied sensitive owner-only categories
            is ControlPacket.CallEventPacket,
            is ControlPacket.CallActionCommand,
            is ControlPacket.CallAudioRelayControlPacket,
            is ControlPacket.CallAudioRelayFramePacket,
            is ControlPacket.CallHistorySyncPacket,
            is ControlPacket.RemoteCallLogDeleteCommand,
            is ControlPacket.HeadsetHandoffCommand,
            is ControlPacket.SmsSyncPacket,
            is ControlPacket.SendSmsCommand,
            is ControlPacket.SmsDeliveryUpdatePacket,
            is ControlPacket.MirroredNotificationPacket,
            is ControlPacket.NotificationActionCommand,
            is ControlPacket.NotificationDismissCommand,
            is ControlPacket.HotspotWakeCommand,
            is ControlPacket.HotspotStatusPacket,
            is ControlPacket.HotspotPasswordRequestPacket,
            is ControlPacket.HotspotPasswordResponsePacket,
            is ControlPacket.P2pGroupCredentialPacket,
            is ControlPacket.TransportSwitchCommand,
            is ControlPacket.RemoteInputCommandPacket,
            is ControlPacket.RemoteAppCatalogRequestPacket,
            is ControlPacket.RemoteAppCatalogResponsePacket,
            is ControlPacket.LaunchRemoteAppCommand,
            is ControlPacket.RemoteCameraCommand,
            is ControlPacket.BtFileListPacket,
            is ControlPacket.BtSmallFileTransferPacket,
            is ControlPacket.ContactsSyncPacket,
            is ControlPacket.RemoteContactMutationCommand,
            is ControlPacket.DataSyncRequest,
            is ControlPacket.DeltaSyncRequestPacket,
            is ControlPacket.ClipboardSyncPacket,
            is ControlPacket.RemotePermissionRequestPacket,
            is ControlPacket.RemoteActionRequestPacket,
            is ControlPacket.RemoteActionResponsePacket,
            is ControlPacket.ChatTransferCompleteAckPacket,
            is ControlPacket.DirectChatMessagePacket,
            is ControlPacket.DirectChatDeletePacket,
            is ControlPacket.ModeToggleCommand,
            is ControlPacket.SystemAlertPacket -> false

            // Allowlisted transport/session/auth frames
            is ControlPacket.HandshakeHelloPacket,
            is ControlPacket.PairRequestPacket,
            is ControlPacket.PairChallengeResponsePacket,
            is ControlPacket.PairConfirmPacket,
            is ControlPacket.QrPairingPayload,
            is ControlPacket.HeartbeatPacket,
            is ControlPacket.HeartbeatBurstPing,
            is ControlPacket.ClockPingPong,
            is ControlPacket.SecurityChallengePacket,
            is ControlPacket.SecurityProofPacket,
            is ControlPacket.SafetyNumberSyncPacket,
            is ControlPacket.PeerLifecycleSignalPacket,
            is ControlPacket.CapabilityMatrixPacket -> true

            // Allowlisted Mesh
            is ControlPacket.MeshEnvelopePacket,
            is ControlPacket.MeshStoreDigestPacket,
            is ControlPacket.TypingIndicatorPacket -> true

            // Allowlisted Group Walkie-Talkie
            is ControlPacket.WalkieTalkieCommand,
            is ControlPacket.WalkieTalkieAudioFramePacket,
            is ControlPacket.PttFloorControlPacket -> true

            // Allowlisted GroupDrop
            is ControlPacket.QuickShareOfferPacket -> true

            // Allowlisted FindMy / Location
            is ControlPacket.LocationRequestPacket,
            is ControlPacket.LocationSharePacket -> true

            // Allowlisted LectureAudio / Studio Group
            is ControlPacket.LectureBackfillRequest,
            is ControlPacket.StudioGroupInvitePacket,
            is ControlPacket.StudioGroupJoinResponsePacket,
            is ControlPacket.StudioGroupUpdatePacket,
            is ControlPacket.StudioSpeakerConfigCommand,
            is ControlPacket.StudioMemberMuteCommand,
            is ControlPacket.MediaSyncCommand -> true

            // Fail-closed for any unknown or uncategorized packet
            is ControlPacket.UnknownControlPacket -> false
        }
    }

    private fun extractSenderDeviceId(packet: ControlPacket): String? = when (packet) {
        is ControlPacket.HandshakeHelloPacket -> packet.deviceId
        is ControlPacket.HeartbeatPacket -> packet.state.deviceId
        is ControlPacket.MeshEnvelopePacket -> packet.originDeviceId
        is ControlPacket.MeshStoreDigestPacket -> packet.senderDeviceId
        is ControlPacket.WalkieTalkieCommand -> packet.senderDeviceId
        is ControlPacket.WalkieTalkieAudioFramePacket -> packet.senderDeviceId
        is ControlPacket.PttFloorControlPacket -> packet.senderDeviceId
        is ControlPacket.LocationRequestPacket -> packet.requesterDeviceId
        is ControlPacket.LocationSharePacket -> packet.senderDeviceId
        is ControlPacket.LectureBackfillRequest -> packet.requesterDeviceId
        is ControlPacket.RemoteCameraCommand -> packet.senderDeviceId
        is ControlPacket.QuickShareOfferPacket -> packet.sourceDeviceId
        is ControlPacket.DirectChatMessagePacket -> packet.senderDeviceId
        is ControlPacket.DirectChatDeletePacket -> packet.senderDeviceId
        is ControlPacket.MirroredNotificationPacket -> packet.sourceDeviceId
        is ControlPacket.SmsSyncPacket -> packet.sourceDeviceId
        is ControlPacket.ClipboardSyncPacket -> packet.sourceDeviceId
        is ControlPacket.CapabilityMatrixPacket -> packet.senderDeviceId
        is ControlPacket.PeerLifecycleSignalPacket -> packet.senderDeviceId
        is ControlPacket.RemotePermissionRequestPacket -> packet.requesterDeviceId
        is ControlPacket.RemoteActionRequestPacket -> packet.requesterDeviceId
        is ControlPacket.RemoteActionResponsePacket -> packet.responderDeviceId
        is ControlPacket.ChatTransferCompleteAckPacket -> packet.receiverDeviceId
        is ControlPacket.RemoteInputCommandPacket -> packet.senderDeviceId
        else -> null
    }?.takeIf { it.isNotBlank() }

    private fun resolvePeerTrustTier(
        peerKey: String,
        btAddress: String?,
        packet: ControlPacket
    ): PeerTrustTier {
        val senderId = extractSenderDeviceId(packet)
        val saved = (senderId?.let { router.settingsStore.findSavedPeerByIdOrMac(it, btAddress) }
            ?: router.settingsStore.findSavedPeerByIdOrMac(peerKey, btAddress))
        if (saved != null) return saved.trustTier
        val live = (senderId?.let { peerMap[it] } ?: peerMap[peerKey])
        return live?.trustTier ?: PeerTrustTier.OWNER_TRUSTED
    }

    fun handleIncomingPacket(
        peerKey: String,
        btAddress: String?,
        fallbackName: String?,
        rawPacket: ControlPacket,
        transport: TransportType
    ): ControlPacket {
        val trustTier = resolvePeerTrustTier(peerKey, btAddress, rawPacket)
        if (!isPacketAllowedForTier(trustTier, rawPacket)) {
            Log.w(TAG, "Zero-trust policy dropped ${rawPacket::class.simpleName} from $peerKey (tier=$trustTier)")
            router.activityLogStore.log(
                ActivityLogCategory.HEALS,
                "Zero-trust blocked packet",
                "${rawPacket::class.simpleName} from $peerKey ($trustTier)",
                isError = true
            )
            return rawPacket
        }
        if (isDuplicatePacket(rawPacket)) {
            return rawPacket
        }
        val now = System.currentTimeMillis()
        var effectivePacket = rawPacket

        // Keep passive receiver devices awake on incoming media, file, comms, or action packets
        if (rawPacket !is ControlPacket.HeartbeatPacket &&
            rawPacket !is ControlPacket.HeartbeatBurstPing &&
            rawPacket !is ControlPacket.ClockPingPong
        ) {
            router.idlePowerController.notifyUserActivity()
        }

        when (rawPacket) {
            is ControlPacket.HandshakeHelloPacket -> {
                val canonicalId = rawPacket.deviceId.takeIf { it.isNotBlank() } ?: peerKey
                val mergedExisting = mergeAndRemoveStaleEntries(canonicalId, peerKey, btAddress)
                val initialSnap = rawPacket.initialTelemetry
                val savedRecord = router.settingsStore.findSavedPeerByIdOrMac(canonicalId, btAddress)
                val isAlreadySaved = savedRecord != null

                router.signalMonitor.bindPeerAlias(canonicalId, btAddress ?: peerKey)
                val lifecycle = if (isAlreadySaved) ConnectionLifecycleState.CONNECTED else ConnectionLifecycleState.VERIFYING
                val base = (mergedExisting ?: PeerDeviceState(
                    deviceId = canonicalId,
                    deviceName = rawPacket.deviceName.ifBlank { fallbackName ?: canonicalId },
                    batteryPct = initialSnap?.batteryPct ?: 0,
                    tempCelsius = initialSnap?.tempCelsius ?: 0f,
                    isCharging = initialSnap?.isCharging ?: false,
                    isBackpackMode = initialSnap?.isBackpackMode ?: false,
                    activeTransport = transport,
                    isTablet = rawPacket.isTablet,
                    hasSimCard = rawPacket.capabilities.hasSimCard || (initialSnap?.hasSimCard == true),
                    cellularSignalBars = initialSnap?.cellularSignalBars ?: 0,
                    cellularNetworkType = initialSnap?.cellularNetworkType.orEmpty(),
                    wifiSignalPercent = initialSnap?.wifiSignalPercent ?: 0,
                    topologyMode = rawPacket.topologyMode,
                    capabilities = rawPacket.capabilities,
                    hasLiveTelemetry = initialSnap != null,
                    connectionLifecycleState = lifecycle
                )).copy(
                    deviceId = canonicalId,
                    deviceName = rawPacket.deviceName.ifBlank {
                        mergedExisting?.deviceName ?: fallbackName ?: canonicalId
                    },
                    isTablet = rawPacket.isTablet,
                    hasSimCard = rawPacket.capabilities.hasSimCard || (mergedExisting?.hasSimCard == true) || (initialSnap?.hasSimCard == true),
                    cellularSignalBars = initialSnap?.cellularSignalBars ?: (mergedExisting?.cellularSignalBars ?: 0),
                    cellularNetworkType = initialSnap?.cellularNetworkType?.ifBlank { mergedExisting?.cellularNetworkType.orEmpty() }
                        ?: (mergedExisting?.cellularNetworkType.orEmpty()),
                    wifiSignalPercent = initialSnap?.wifiSignalPercent ?: (mergedExisting?.wifiSignalPercent ?: 0),
                    topologyMode = rawPacket.topologyMode,
                    capabilities = rawPacket.capabilities,
                    activeTransport = pickHigherTransport(mergedExisting?.activeTransport, transport),
                    lastSeenEpochMs = now,
                    hasLiveTelemetry = (initialSnap != null) || (mergedExisting?.hasLiveTelemetry == true),
                    connectionLifecycleState = if (isAlreadySaved) ConnectionLifecycleState.CONNECTED else (mergedExisting?.connectionLifecycleState ?: ConnectionLifecycleState.VERIFYING)
                )
                val updated = enrichPeerWithSavedRecord(base, btAddress)
                peerMap[canonicalId] = updated
                if (rawPacket.deviceName.isNotBlank()) {
                    router.bluetoothTransport.updatePeerFriendlyName(btAddress, canonicalId, rawPacket.deviceName)
                }
                router.dispatchPairRequestOnLiveSocket(canonicalId, btAddress, transport)
                if (isAlreadySaved) {
                    autoPersistConnectedPeer(updated, btAddress, rawPacket.capabilities.sessionAuthToken)
                    router.clearConnectingPeerIfMatches(canonicalId, btAddress, updated.ipAddress)
                }
                router.publishPeersInternal()
                if (isAlreadySaved) {
                    router.flushPendingWakeCommands(canonicalId)
                    router.replayActiveNotificationsToPeer(canonicalId)
                    router.triggerAutoPersonalDataSyncOnConnect(canonicalId)
                    router.activityLogStore.log(
                        ActivityLogCategory.HEALS,
                        "Connected via ${transport.name.replace('_', ' ')}",
                        updated.customAliasName ?: updated.deviceName
                    )
                    router.fileAndStreamServer.drainOfflineQueueForPeer(updated) { pkt ->
                        router.sendPacket(pkt, targetDeviceId = canonicalId, preferLowPowerBt = true)
                    }
                    router.deviceChatHubStore.flushQueuedItemsForPeer(updated)
                }
            }

            is ControlPacket.PairRequestPacket -> {
                router.handleIncomingPairRequestInternal(
                    peerKey = peerKey,
                    btAddress = btAddress,
                    transport = transport,
                    packet = rawPacket
                )
            }

            is ControlPacket.PairChallengeResponsePacket -> {
                router.handleIncomingPairChallengeResponseInternal(
                    peerKey = peerKey,
                    btAddress = btAddress,
                    transport = transport,
                    packet = rawPacket
                )
            }

            is ControlPacket.PairConfirmPacket -> {
                router.handleIncomingPairConfirmInternal(
                    peerKey = peerKey,
                    btAddress = btAddress,
                    transport = transport,
                    packet = rawPacket
                )
            }

            is ControlPacket.HeartbeatPacket -> {
                val canonicalId = rawPacket.state.deviceId.takeIf { it.isNotBlank() } ?: peerKey
                val mergedExisting = mergeAndRemoveStaleEntries(canonicalId, peerKey, btAddress)

                router.signalMonitor.bindPeerAlias(canonicalId, btAddress ?: peerKey)
                val resolvedIp = rawPacket.state.ipAddress?.takeIf { it.isNotBlank() } ?: mergedExisting?.ipAddress
                val measuredBtPct = router.signalMonitor.getPeerBtSignalPercent(btAddress ?: canonicalId)
                val localBtPct = when {
                    measuredBtPct > 0 -> measuredBtPct
                    rawPacket.state.btSignalPercent > 0 -> rawPacket.state.btSignalPercent
                    else -> router.bluetoothTransport.getPeerBtSignalPercent(btAddress ?: canonicalId)
                }
                val isSavedPeer = router.settingsStore.findSavedPeerByIdOrMac(canonicalId, btAddress) != null
                val isForgotten = router.isPeerForgotten(canonicalId, btAddress)
                if (isForgotten) {
                    return rawPacket
                }
                val isStillVerifying = !isSavedPeer ||
                    mergedExisting?.connectionLifecycleState == ConnectionLifecycleState.VERIFYING
                val base = rawPacket.state.copy(
                    deviceId = canonicalId,
                    ipAddress = resolvedIp,
                    btSignalPercent = localBtPct.coerceIn(0, 100),
                    activeTransport = pickHigherTransport(
                        pickHigherTransport(mergedExisting?.activeTransport, rawPacket.state.activeTransport),
                        transport
                    ),
                    lastSeenEpochMs = now,
                    hasLiveTelemetry = true,
                    connectionLifecycleState = if (isStillVerifying) {
                        ConnectionLifecycleState.VERIFYING
                    } else {
                        ConnectionLifecycleState.CONNECTED
                    }
                )
                val state = enrichPeerWithSavedRecord(base, btAddress)
                peerMap[canonicalId] = state
                if (!isStillVerifying && rawPacket.meshTelemetry.isNotEmpty()) {
                    rawPacket.meshTelemetry.forEach { peer ->
                        if (peer.deviceId.isNotBlank() && peer.deviceId != router.localDeviceId && !peerMap.containsKey(peer.deviceId)) {
                            peerMap[peer.deviceId] = peer.copy(
                                lastSeenEpochMs = now,
                                hasLiveTelemetry = true,
                                connectionLifecycleState = ConnectionLifecycleState.CONNECTED
                            )
                        }
                    }
                }
                if (!isStillVerifying) {
                    autoPersistConnectedPeer(state, btAddress, rawPacket.state.capabilities.sessionAuthToken)
                    router.clearConnectingPeerIfMatches(canonicalId, btAddress, state.ipAddress)
                }
                if (state.deviceName.isNotBlank()) {
                    router.bluetoothTransport.updatePeerFriendlyName(btAddress, canonicalId, state.deviceName)
                }
                router.publishPeersInternal()
                if (!isStillVerifying) {
                    router.flushPendingWakeCommands(canonicalId)
                    router.fileAndStreamServer.drainOfflineQueueForPeer(state) { pkt ->
                        router.sendPacket(pkt, targetDeviceId = canonicalId, preferLowPowerBt = true)
                    }
                    if (router.fileAndStreamServer.state.value.isTransportElevating && !state.ipAddress.isNullOrBlank()) {
                        router.ensureFileServerStarted()
                        router.fileAndStreamServer.onFileExplorerOpened(router.peers.value, router.health.value)
                    }
                }
            }

            is ControlPacket.HeartbeatBurstPing -> {
                if (!rawPacket.isEcho) {
                    val echo = router.signalMonitor.createBurstEcho(rawPacket)
                    router.sendPacket(echo, targetDeviceId = peerKey, preferLowPowerBt = true)
                } else {
                    val smoothedPct = router.signalMonitor.onBurstEchoReceived(
                        peerKey = peerKey,
                        btAddress = btAddress,
                        echoPacket = rawPacket
                    )
                    val metrics = router.signalMonitor.getPeerBurstMetrics(peerKey)
                    peerMap[peerKey]?.let { existing ->
                        peerMap[peerKey] = existing.copy(
                            btSignalPercent = smoothedPct,
                            rttMs = metrics?.lastRttMs ?: existing.rttMs,
                            lastSeenEpochMs = now
                        )
                        router.publishPeersInternal()
                    }
                }
            }

            is ControlPacket.ClockPingPong -> {
                if (rawPacket.t2 == 0L) {
                    val pong = rawPacket.copy(t2 = now, t3 = System.currentTimeMillis())
                    router.sendPacket(
                        pong,
                        targetDeviceId = peerKey,
                        preferLowPowerBt = transport == TransportType.BLUETOOTH_RFCOMM
                    )
                } else {
                    val completed = rawPacket.copy(t4 = now)
                    effectivePacket = completed
                    router.emitIncomingPongInternal(peerKey to completed)
                    peerMap[peerKey]?.let { existing ->
                        peerMap[peerKey] = existing.copy(
                            clockOffsetMs = completed.clockOffsetMs,
                            rttMs = completed.roundTripDelayMs,
                            lastSeenEpochMs = now
                        )
                        router.publishPeersInternal()
                    }
                }
            }

            is ControlPacket.HotspotWakeCommand -> handleHotspotWakePacket(peerKey, btAddress, rawPacket)
            is ControlPacket.HotspotPasswordRequestPacket -> handleHotspotPasswordRequest(peerKey, rawPacket)
            is ControlPacket.HotspotPasswordResponsePacket -> handleHotspotPasswordResponse(peerKey, btAddress, rawPacket)
            is ControlPacket.StudioGroupInvitePacket -> router.audioEngine.handleIncomingStudioGroupInvite(rawPacket)
            is ControlPacket.StudioGroupJoinResponsePacket -> router.audioEngine.handleIncomingStudioGroupJoinResponse(rawPacket)
            is ControlPacket.BtFileListPacket -> {
                val listing = rawPacket.listing
                if (listing != null) {
                    router.fileAndStreamServer.onBtDirectoryListingReceived(listing)
                } else {
                    coordinatorScope.launch {
                        val listing = runCatching {
                            router.fileAndStreamServer.buildLocalDirectoryListing(
                                rawPath = rawPacket.requestPath,
                                compactForBluetooth = true
                            )
                        }.getOrElse {
                            RemoteDirectoryListing(
                                currentPath = rawPacket.requestPath.orEmpty(),
                                parentPath = null,
                                freeSpaceBytes = 0L,
                                totalSpaceBytes = 0L,
                                entries = emptyList()
                            )
                        }
                        router.sendPacket(
                            ControlPacket.BtFileListPacket(listing = listing),
                            targetDeviceId = peerKey.takeIf { peerMap.containsKey(it) },
                            preferLowPowerBt = true
                        )
                    }
                }
            }
            is ControlPacket.BtSmallFileTransferPacket -> {
                router.fileAndStreamServer.handleIncomingBtSmallFilePacket(rawPacket) { reply ->
                    router.sendPacket(
                        reply,
                        targetDeviceId = peerKey.takeIf { peerMap.containsKey(it) },
                        preferLowPowerBt = true
                    )
                }
            }
            is ControlPacket.ModeToggleCommand -> router.backpackManager.applyRemoteModeCommand(rawPacket)
            is ControlPacket.MediaSyncCommand -> router.audioEngine.handleIncomingMediaSyncCommand(rawPacket)
            is ControlPacket.CallActionCommand -> router.telecomBridge.handleIncomingCallAction(rawPacket)
            is ControlPacket.CallAudioRelayControlPacket -> {
                val peerIp = peerMap[peerKey]?.ipAddress?.takeIf { it.isNotBlank() }
                router.telecomBridge.handleCallAudioRelayControl(rawPacket, peerIp)
            }
            is ControlPacket.CallAudioRelayFramePacket -> {
                router.telecomBridge.handleCallAudioRelayFrame(rawPacket)
            }
            is ControlPacket.CallEventPacket -> {
                val callKey = rawPacket.callId.ifBlank { rawPacket.phoneNumber.ifBlank { "call" } }
                val prevState = lastCallStatesByKey[callKey]
                lastCallStatesByKey[callKey] = rawPacket.state
                val caller = rawPacket.contactName?.takeIf { it.isNotBlank() }
                    ?: rawPacket.truecallerName?.takeIf { it.isNotBlank() }
                    ?: rawPacket.cnapName?.takeIf { it.isNotBlank() }
                    ?: rawPacket.phoneNumber.ifBlank { "Unknown" }
                when {
                    rawPacket.state == CallSyncState.RINGING && prevState != CallSyncState.RINGING -> {
                        router.activityLogStore.log(
                            ActivityLogCategory.CALLS,
                            "Incoming call",
                            "$caller (${rawPacket.phoneNumber})"
                        )
                    }
                    rawPacket.state == CallSyncState.DISCONNECTED &&
                        prevState == CallSyncState.RINGING &&
                        rawPacket.callDurationSec <= 0 -> {
                        router.activityLogStore.log(
                            ActivityLogCategory.CALLS,
                            "Missed call",
                            "$caller (${rawPacket.phoneNumber})"
                        )
                    }
                    rawPacket.state == CallSyncState.DISCONNECTED -> {
                        lastCallStatesByKey.remove(callKey)
                    }
                }
                router.telecomBridge.onRemoteCallEventReceived(rawPacket)
            }
            is ControlPacket.HeadsetHandoffCommand -> router.headphoneController.handleRemoteHandoffCommand(rawPacket)
            is ControlPacket.ContactsSyncPacket -> {
                val cleanPeer = peerKey.takeUnless { it.startsWith("bt-") || it.startsWith("lan-") }
                    .orEmpty()
                    .ifBlank { rawPacket.sourceDeviceId }
                val enriched = if (rawPacket.sourceDeviceId.isBlank()) rawPacket.copy(sourceDeviceId = cleanPeer) else rawPacket
                effectivePacket = enriched
                router.personalDataSyncManager.onRemoteContactsReceived(enriched, cleanPeer)
            }
            is ControlPacket.CallHistorySyncPacket -> {
                val cleanPeer = peerKey.takeUnless { it.startsWith("bt-") || it.startsWith("lan-") }
                    .orEmpty()
                    .ifBlank { rawPacket.sourceDeviceId }
                val enriched = if (rawPacket.sourceDeviceId.isBlank()) rawPacket.copy(sourceDeviceId = cleanPeer) else rawPacket
                effectivePacket = enriched
                router.personalDataSyncManager.onRemoteCallHistoryReceived(enriched, cleanPeer)
            }
            is ControlPacket.SmsSyncPacket -> {
                val cleanPeer = peerKey.takeUnless { it.startsWith("bt-") || it.startsWith("lan-") }
                    .orEmpty()
                    .ifBlank { rawPacket.sourceDeviceId }
                val enriched = if (rawPacket.sourceDeviceId.isBlank()) rawPacket.copy(sourceDeviceId = cleanPeer) else rawPacket
                effectivePacket = enriched
                router.personalDataSyncManager.onRemoteSmsSyncReceived(enriched, cleanPeer)
            }
            is ControlPacket.SendSmsCommand -> router.personalDataSyncManager.handleIncomingSendSmsCommand(rawPacket)
            is ControlPacket.DataSyncRequest -> {
                val cleanPeer = peerKey.takeUnless { it.startsWith("bt-") || it.startsWith("lan-") }.orEmpty()
                if (cleanPeer.isNotBlank()) {
                    router.personalDataSyncManager.setActivePeerId(cleanPeer)
                }
                router.personalDataSyncManager.handleDataSyncRequest(rawPacket)
                router.replayActiveNotificationsToPeer(cleanPeer)
            }
            is ControlPacket.DeltaSyncRequestPacket -> {
                val cleanPeer = peerKey.takeUnless { it.startsWith("bt-") || it.startsWith("lan-") }.orEmpty()
                if (cleanPeer.isNotBlank()) {
                    router.personalDataSyncManager.setActivePeerId(cleanPeer)
                }
                router.personalDataSyncManager.handleDeltaSyncRequest(rawPacket)
                router.replayActiveNotificationsToPeer(cleanPeer)
            }
            is ControlPacket.RemoteContactMutationCommand -> router.personalDataSyncManager.handleRemoteContactMutationCommand(rawPacket)
            is ControlPacket.RemoteCallLogDeleteCommand -> router.personalDataSyncManager.handleRemoteCallLogDeleteCommand(rawPacket)
            is ControlPacket.MirroredNotificationPacket -> {
                val peerRecord = peerMap[peerKey]
                val fallbackSource = peerRecord?.deviceId?.takeIf { it.isNotBlank() }
                    ?: peerKey.takeUnless {
                        it.startsWith("bt-", ignoreCase = true) || it.startsWith("lan-", ignoreCase = true)
                    }.orEmpty()
                val withSource = if (rawPacket.sourceDeviceId.isBlank()) rawPacket.copy(sourceDeviceId = fallbackSource) else rawPacket
                effectivePacket = withSource
                router.notificationFilterManager.onRemoteNotificationReceived(withSource, fallbackSource)
                val senderName = peerMap[withSource.sourceDeviceId]?.deviceName ?: peerRecord?.deviceName
                MirroredNotificationPoster.postOrCancel(
                    context = context.applicationContext,
                    packet = withSource,
                    senderDeviceName = senderName
                )
            }
            is ControlPacket.NotificationActionCommand -> {
                CallNotificationListener.executeNotificationAction(context.applicationContext, rawPacket)
                if (rawPacket.dismiss) {
                    router.notificationFilterManager.removeLocalNotification(rawPacket.notifKey)
                    MirroredNotificationPoster.cancelMirroredNotification(context.applicationContext, rawPacket.notifKey)
                }
            }
            is ControlPacket.NotificationDismissCommand -> {
                val action = ControlPacket.NotificationActionCommand(notifKey = rawPacket.notificationKey, dismiss = true)
                CallNotificationListener.executeNotificationAction(context.applicationContext, action)
                router.notificationFilterManager.removeLocalNotification(rawPacket.notificationKey)
                MirroredNotificationPoster.cancelMirroredNotification(context.applicationContext, rawPacket.notificationKey)
            }
            is ControlPacket.StudioMemberMuteCommand -> router.audioEngine.handleIncomingMemberMuteCommand(rawPacket)
            is ControlPacket.StudioGroupUpdatePacket -> router.audioEngine.handleIncomingStudioGroupUpdate(rawPacket)
            is ControlPacket.StudioSpeakerConfigCommand -> router.audioEngine.handleIncomingSpeakerConfigCommand(rawPacket)
            is ControlPacket.HotspotStatusPacket -> {
                peerMap[peerKey]?.let { existing ->
                    peerMap[peerKey] = existing.copy(isHotspotOrProxySharingActive = rawPacket.isActive || rawPacket.isProxyRunning)
                    router.publishPeersInternal()
                }
                val hostIp = rawPacket.hostIp
                if (rawPacket.isProxyRunning && !hostIp.isNullOrBlank()) {
                    com.omni.bridge.network.CompanionInternetVpnService.startOrPrepare(
                        context.applicationContext,
                        hostIp,
                        rawPacket.proxyPort
                    )
                }
                router.refreshHealthInternal(rawPacket.statusMessage.ifBlank { "Remote Hotspot & Internet Proxy updated" })
            }
            is ControlPacket.SystemAlertPacket -> router.handleIncomingSystemAlert(peerKey, rawPacket)
            is ControlPacket.ClipboardSyncPacket -> {
                router.clipboardAndQuickShareManager.onRemoteClipboardPacketReceived(rawPacket)
            }
            is ControlPacket.QuickShareOfferPacket -> {
                val peerIp = peerMap[peerKey]?.ipAddress
                router.clipboardAndQuickShareManager.onQuickShareOfferReceived(
                    packet = rawPacket,
                    fallbackIp = peerIp
                )
            }
            is ControlPacket.WalkieTalkieCommand -> {
                val cleanPeer = peerKey.takeUnless {
                    it.startsWith("bt-", ignoreCase = true) || it.startsWith("lan-", ignoreCase = true)
                }.orEmpty()
                router.walkieTalkieController.handleRemoteCommand(cleanPeer, rawPacket)
            }
            is ControlPacket.WalkieTalkieAudioFramePacket -> {
                router.walkieTalkieController.handleIncomingBtAudioFrame(rawPacket)
            }
            is ControlPacket.P2pGroupCredentialPacket -> {
                router.handleIncomingP2pGroupCredential(peerKey, btAddress, rawPacket)
            }
            is ControlPacket.TransportSwitchCommand -> {
                router.handleIncomingTransportSwitchCommand(peerKey, btAddress, rawPacket)
            }
            is ControlPacket.SmsDeliveryUpdatePacket -> {
                val cleanPeer = peerKey.takeUnless { it.startsWith("bt-") || it.startsWith("lan-") }.orEmpty()
                router.personalDataSyncManager.onRemoteSmsDeliveryUpdateReceived(rawPacket, cleanPeer)
            }
            is ControlPacket.RemotePermissionRequestPacket -> {
                router.handleRemotePermissionRequest(peerKey, rawPacket)
            }
            is ControlPacket.RemoteAppCatalogRequestPacket -> {
                router.handleRemoteAppCatalogRequest(peerKey)
            }
            is ControlPacket.RemoteAppCatalogResponsePacket -> {
                router.onRemoteAppCatalogReceived(rawPacket.apps)
            }
            is ControlPacket.LaunchRemoteAppCommand -> {
                router.handleLaunchRemoteAppCommand(rawPacket)
            }
            is ControlPacket.DirectChatMessagePacket -> {
                val cleanPeer = peerKey.takeUnless {
                    it.startsWith("bt-", ignoreCase = true) || it.startsWith("lan-", ignoreCase = true)
                }.orEmpty().ifBlank { rawPacket.senderDeviceId }
                val enriched = if (rawPacket.senderDeviceId.isBlank()) rawPacket.copy(senderDeviceId = cleanPeer) else rawPacket
                val peer = peerMap[cleanPeer] ?: peerMap.values.firstOrNull { it.deviceId == cleanPeer }
                router.deviceChatHubStore.onIncomingDirectChatPacket(
                    packet = enriched,
                    fallbackPeerId = cleanPeer,
                    peerIp = peer?.ipAddress,
                    peerHttpPort = peer?.httpStreamPort ?: com.omni.bridge.RemoteFileAndStreamServer.HTTP_PORT
                )
                effectivePacket = enriched
            }
            is ControlPacket.DirectChatDeletePacket -> {
                val cleanPeer = peerKey.takeUnless {
                    it.startsWith("bt-", ignoreCase = true) || it.startsWith("lan-", ignoreCase = true)
                }.orEmpty().ifBlank { rawPacket.senderDeviceId }
                val enriched = if (rawPacket.senderDeviceId.isBlank()) rawPacket.copy(senderDeviceId = cleanPeer) else rawPacket
                router.deviceChatHubStore.onIncomingDirectChatDelete(enriched, cleanPeer)
                effectivePacket = enriched
            }
            is ControlPacket.RemoteActionRequestPacket -> {
                val cleanPeer = peerKey.takeUnless {
                    it.startsWith("bt-", ignoreCase = true) || it.startsWith("lan-", ignoreCase = true)
                }.orEmpty().ifBlank { rawPacket.requesterDeviceId }
                val enriched = if (rawPacket.requesterDeviceId.isBlank()) rawPacket.copy(requesterDeviceId = cleanPeer) else rawPacket
                router.remoteActionCoordinator.onIncomingRemoteActionRequest(enriched)
                effectivePacket = enriched
            }
            is ControlPacket.RemoteActionResponsePacket -> {
                router.remoteActionCoordinator.onIncomingRemoteActionResponse(rawPacket)
            }
            is ControlPacket.ChatTransferCompleteAckPacket -> {
                router.deviceChatHubStore.onIncomingTransferCompleteAck(rawPacket)
            }
            else -> Unit
        }

        val isSyntheticKey = peerKey.startsWith("bt-", ignoreCase = true) || peerKey.startsWith("lan-", ignoreCase = true)
        if (!isSyntheticKey &&
            peerMap[peerKey] == null &&
            canAcceptPeer(peerKey) &&
            rawPacket !is ControlPacket.HeartbeatPacket &&
            rawPacket !is ControlPacket.HandshakeHelloPacket &&
            rawPacket !is ControlPacket.HeartbeatBurstPing &&
            rawPacket !is ControlPacket.PairRequestPacket &&
            rawPacket !is ControlPacket.PairChallengeResponsePacket &&
            rawPacket !is ControlPacket.PairConfirmPacket
        ) {
            val base = PeerDeviceState(
                deviceId = peerKey,
                deviceName = fallbackName ?: peerKey,
                batteryPct = 0,
                tempCelsius = 0f,
                isCharging = false,
                isBackpackMode = false,
                activeTransport = transport,
                lastSeenEpochMs = now,
                hasLiveTelemetry = false
            )
            peerMap[peerKey] = enrichPeerWithSavedRecord(base, btAddress)
            router.publishPeersInternal()
        }

        return effectivePacket
    }

    private fun handleHotspotWakePacket(
        peerKey: String,
        btAddress: String?,
        rawPacket: ControlPacket.HotspotWakeCommand
    ) {
        if (rawPacket.enableHotspot && !rawPacket.preferredSsid.isNullOrBlank()) {
            val expectedPeerId = peerKey.takeUnless {
                it.startsWith("bt-", ignoreCase = true) || it.startsWith("lan-", ignoreCase = true)
            }
            val savedRecord = expectedPeerId?.let { router.settingsStore.getSavedPeer(it) }
                ?: btAddress?.let { mac ->
                    router.settingsStore.savedPeers.value.firstOrNull { it.btMac.equals(mac, ignoreCase = true) }
                }
            val effectivePassphrase = rawPacket.preferredPassphrase?.takeIf { it.isNotBlank() }
                ?: savedRecord?.savedHotspotPassword?.takeIf { it.isNotBlank() }

            val preferredSsid = rawPacket.preferredSsid.orEmpty()
            if (effectivePassphrase != null) {
                if (savedRecord != null) {
                    router.settingsStore.upsertSavedPeer(
                        savedRecord.copy(
                            savedHotspotSsid = preferredSsid,
                            savedHotspotPassword = effectivePassphrase
                        )
                    )
                }
                router.joinHostHotspotAndConnectTcpInternal(
                    ssid = preferredSsid,
                    passphrase = effectivePassphrase,
                    targetIp = rawPacket.targetIp,
                    preferredBand = rawPacket.preferredBand,
                    expectedPeerId = expectedPeerId
                )
            } else {
                router.hotspotWakeController.markPasswordRequiredFromHost(
                    ssid = preferredSsid,
                    targetIp = rawPacket.targetIp,
                    preferredBand = rawPacket.preferredBand
                )
                router.refreshHealthInternal("Host Hotspot '$preferredSsid' active — password required")
            }
        } else {
            if (!rawPacket.enableHotspot || router.settingsStore.hotspotAutoWakeEnabled.value) {
                val connectedPeers = router.peers.value
                val allPeersSupport5Ghz = connectedPeers.isEmpty() || connectedPeers.all { it.capabilities.supports5Ghz }
                router.hotspotWakeController.handleWakeCommand(rawPacket, allPeersSupport5Ghz = allPeersSupport5Ghz)
            } else {
                router.refreshHealthInternal("Blocked remote Hotspot Wake (disabled in Settings)")
            }
        }
    }

    private fun handleHotspotPasswordRequest(
        peerKey: String,
        rawPacket: ControlPacket.HotspotPasswordRequestPacket
    ) {
        val allowed = router.settingsStore.allowHotspotPasswordSharing.value
        val wakeState = router.hotspotWakeController.state.value
        val response = if (allowed) {
            ControlPacket.HotspotPasswordResponsePacket(
                allowed = true,
                ssid = wakeState.ssid ?: "Bridge-AP",
                passphrase = wakeState.passphrase.orEmpty(),
                preferredBand = wakeState.activeBand,
                targetIp = router.getPrimaryLocalIpv4Internal() ?: "192.168.43.1",
                reason = "Hotspot credentials shared by Host"
            )
        } else {
            ControlPacket.HotspotPasswordResponsePacket(
                allowed = false,
                ssid = null,
                passphrase = null,
                preferredBand = wakeState.activeBand,
                targetIp = null,
                reason = "Password sharing is OFF in Host Settings. Connect before Backpack Mode or enable sharing on Host."
            )
        }
        router.sendPacket(response, targetDeviceId = peerKey, preferLowPowerBt = true)
        router.refreshHealthInternal(
            if (allowed) "Shared Hotspot password with ${rawPacket.requesterName}"
            else "Denied Hotspot password request from ${rawPacket.requesterName} (sharing OFF)"
        )
    }

    private fun handleHotspotPasswordResponse(
        peerKey: String,
        btAddress: String?,
        rawPacket: ControlPacket.HotspotPasswordResponsePacket
    ) {
        val expectedPeerId = peerKey.takeUnless {
            it.startsWith("bt-", ignoreCase = true) || it.startsWith("lan-", ignoreCase = true)
        }
        if (rawPacket.allowed && !rawPacket.ssid.isNullOrBlank() && !rawPacket.passphrase.isNullOrBlank()) {
            val savedRecord = expectedPeerId?.let { router.settingsStore.getSavedPeer(it) }
                ?: btAddress?.let { mac ->
                    router.settingsStore.savedPeers.value.firstOrNull { it.btMac.equals(mac, ignoreCase = true) }
                }
            if (savedRecord != null) {
                router.settingsStore.upsertSavedPeer(
                    savedRecord.copy(
                        savedHotspotSsid = rawPacket.ssid,
                        savedHotspotPassword = rawPacket.passphrase
                    )
                )
            }
            router.hotspotWakeController.handlePasswordResponse(rawPacket) { boundTargetIp ->
                router.connectTcpOverJoinedHotspotInternal(
                    boundTargetIp = boundTargetIp,
                    fallbackTargetIp = rawPacket.targetIp,
                    ssid = rawPacket.ssid.orEmpty(),
                    preferredBand = rawPacket.preferredBand,
                    expectedPeerId = expectedPeerId
                )
            }
        } else {
            router.hotspotWakeController.handlePasswordResponse(rawPacket)
            router.refreshHealthInternal(rawPacket.reason)
        }
    }

    fun enrichPeerWithSavedRecord(state: PeerDeviceState, btAddress: String?): PeerDeviceState {
        val saved = router.settingsStore.getSavedPeer(state.deviceId)
            ?: btAddress?.let { mac ->
                router.settingsStore.savedPeers.value.firstOrNull { it.btMac.equals(mac, ignoreCase = true) }
            }
        val measuredBt = router.signalMonitor.getPeerBtSignalPercent(btAddress ?: state.deviceId)
        val btPct = when {
            measuredBt > 0 -> measuredBt
            state.btSignalPercent > 0 -> state.btSignalPercent
            else -> router.bluetoothTransport.getPeerBtSignalPercent(btAddress ?: state.deviceId)
        }
        return state.copy(
            isSavedPeer = saved != null,
            isDefaultPeer = false,
            customAliasName = saved?.customName?.takeIf { it.isNotBlank() },
            hasSimCard = state.hasSimCard || (saved?.hasSimCard == true),
            topologyMode = if (state.topologyMode != TopologyMode.SIMULTANEOUS) state.topologyMode else (saved?.topologyMode ?: TopologyMode.HOST),
            btSignalPercent = btPct.coerceIn(0, 100),
            trustTier = saved?.trustTier ?: state.trustTier,
            groupId = saved?.groupId ?: state.groupId
        )
    }

    fun autoPersistConnectedPeer(
        peerState: PeerDeviceState,
        btAddress: String?,
        sessionAuthToken: String = ""
    ) {
        val resolvedBtMac = btAddress?.trim()?.uppercase()
            ?: router.bluetoothTransport.getPeerMacAddress(peerState.deviceId)
            ?: router.settingsStore.getSavedPeer(peerState.deviceId)?.btMac
            ?: ""
        val existing = router.settingsStore.getSavedPeer(peerState.deviceId)
        if (resolvedBtMac.isBlank() && existing == null && peerState.ipAddress.isNullOrBlank()) return

        router.settingsStore.upsertSavedPeer(
            SavedPeerRecord(
                deviceId = peerState.deviceId,
                customName = existing?.customName?.ifBlank { peerState.deviceName } ?: peerState.deviceName,
                btMac = resolvedBtMac.ifBlank { existing?.btMac.orEmpty() },
                wifiDirectMac = existing?.wifiDirectMac.orEmpty(),
                lastIp = peerState.ipAddress ?: existing?.lastIp,
                isDefault = false,
                savedHotspotSsid = existing?.savedHotspotSsid,
                savedHotspotPassword = existing?.savedHotspotPassword,
                hasSimCard = peerState.hasSimCard || (existing?.hasSimCard == true),
                topologyMode = peerState.topologyMode,
                androidSdkVersion = peerState.capabilities.androidSdkVersion.takeIf { it > 0 } ?: (existing?.androidSdkVersion ?: 26),
                simSlotLabels = peerState.capabilities.simSlotLabels.ifEmpty { existing?.simSlotLabels.orEmpty() },
                sessionAuthToken = sessionAuthToken.ifBlank { existing?.sessionAuthToken.orEmpty() },
                trustTier = existing?.trustTier ?: peerState.trustTier,
                groupId = existing?.groupId ?: peerState.groupId
            )
        )
    }

    private fun mergeAndRemoveStaleEntries(
        canonicalId: String,
        peerKey: String,
        btAddress: String?
    ): PeerDeviceState? {
        var existing = peerMap[canonicalId]
        if (peerKey != canonicalId) {
            val fromPeerKey = peerMap.remove(peerKey)
            if (existing == null) existing = fromPeerKey
        }
        if (!btAddress.isNullOrBlank()) {
            val btSynthetic = peerMap.remove("bt-${btAddress.uppercase()}")
            if (existing == null) existing = btSynthetic
        }
        return existing
    }

    fun pickHigherTransport(a: TransportType?, b: TransportType): TransportType {
        fun rank(t: TransportType?): Int = when (t) {
            TransportType.LAN_MDNS -> 5
            TransportType.HOTSPOT_AP -> 4
            TransportType.WIFI_DIRECT -> 3
            TransportType.BLUETOOTH_RFCOMM -> 2
            TransportType.BLE_GATT -> 1
            TransportType.NONE, null -> 0
        }
        return if (rank(a) >= rank(b) && a != null) a else b
    }

    fun destroy() {
        coordinatorScope.cancel()
    }

    companion object {
        private const val TAG = "TransportPacketCoord"
        private const val DEDUPLICATION_WINDOW_MS = 10_000L
    }
}
