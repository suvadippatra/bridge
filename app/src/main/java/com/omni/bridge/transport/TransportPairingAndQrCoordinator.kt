package com.omni.bridge.transport

import android.os.Build
import com.omni.bridge.ConnectAttemptStage
import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.ControlPacket
import com.omni.bridge.LanDiscoveryAndTcpTransport
import com.omni.bridge.PacketCodec
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.PeerTrustTier
import com.omni.bridge.PendingPairingSession
import com.omni.bridge.QrTransportMode
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportRouter.OutboundPairIntent
import com.omni.bridge.TransportType
import com.omni.bridge.WifiDirectQrPairingManager
import com.omni.bridge.data.DeviceFormFactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Handles QR pairing payload building, Bluetooth/Wi-Fi Direct QR hosting & joining,
 * 6-digit mutual verification handshakes, and HMAC saved-peer auto-reconnection for [TransportRouter].
 */
internal class TransportPairingAndQrCoordinator(
    private val router: TransportRouter
) {

    fun buildLocalQrPairingPayload(mode: QrTransportMode = QrTransportMode.WIFI): ControlPacket.QrPairingPayload {
        val activeGroup = router.qrPairingManager.activeGroupPayload.value
        val wfStatus = router._health.value.wifiDirectStatus
        val (hasSim, _) = router.signalMonitor.readLocalCellularTelemetry()
        val currentLanIp = router.lanTransport.getPrimaryLocalIpv4()
        val token = router.qrPairingManager.getOrCreateSessionAuthToken()
        val pin6 = PacketCodec.computeSixDigitVerificationCode(
            deviceIdA = router.localDeviceId,
            deviceIdB = "QR",
            nonceA = token,
            nonceB = mode.name,
            transport = if (mode == QrTransportMode.BLUETOOTH) TransportType.BLUETOOTH_RFCOMM else TransportType.WIFI_DIRECT
        )
        val localBtMac = router.bluetoothTransport.getLocalMacAddressOrFallback()
        return ControlPacket.QrPairingPayload(
            deviceId = router.localDeviceId,
            deviceName = router.localDeviceName,
            btMac = if (mode == QrTransportMode.BLUETOOTH) localBtMac else "",
            wifiDirectMac = "",
            topologyMode = router.settingsStore.topologyMode.value,
            lastKnownIp = if (mode == QrTransportMode.BLUETOOTH) null else currentLanIp,
            lanIpv4 = if (mode == QrTransportMode.BLUETOOTH) "" else currentLanIp.orEmpty(),
            lanPrefixLength = 24,
            wifiDirectSsid = if (mode == QrTransportMode.BLUETOOTH) "" else (
                activeGroup?.wifiDirectSsid?.ifBlank { wfStatus.groupNetworkName.orEmpty() }
                    ?: wfStatus.groupNetworkName.orEmpty()
                ),
            wifiDirectPassphrase = if (mode == QrTransportMode.BLUETOOTH) "" else activeGroup?.wifiDirectPassphrase.orEmpty(),
            groupOwnerIp = wfStatus.groupOwnerIp ?: WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP,
            controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
            sessionAuthToken = token,
            hasSimCard = hasSim,
            qrTransportMode = mode,
            verificationCode6Digit = pin6,
            l2capPsm = if (mode == QrTransportMode.BLUETOOTH) router.bluetoothTransport.listeningControlL2capPsm else 0
        )
    }

    fun prepareBluetoothQrHost() {
        val effectiveRole = if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        router.scope.launch(Dispatchers.IO) {
            router.bluetoothTransport.start()
            router.bluetoothTransport.stopDiscoveryScan()
            router.bleRoleBeaconManager.startAdvertisingRole(
                localDeviceId = router.localDeviceId,
                localDeviceName = router.localDeviceName,
                role = effectiveRole,
                isTablet = router.settingsStore.deviceFormFactor.value == DeviceFormFactor.TABLET
            )
            router.refreshHealthInternal("Bluetooth QR host ready (RFCOMM & L2CAP listening)")
        }
    }

    fun prepareWifiDirectQrGroup(onUpdated: (ControlPacket.QrPairingPayload) -> Unit = {}) {
        router.scope.launch(Dispatchers.IO) {
            if (!router.lanTransport.isRunning) router.lanTransport.start(router._health.value.isHubRole)
            router.ensureFileServerStarted()
            router.lanTransport.broadcastDiscoveryBeaconOnce()
            router.internetProxyServer.start()
            router.wifiDirectTransport.start()
            router.qrPairingManager.prepareWifiDirectGroupForQr(buildLocalQrPairingPayload(QrTransportMode.WIFI), onUpdated)
        }
    }

    fun connectFromQrPayload(payload: ControlPacket.QrPairingPayload) {
        router.clearPeerForgotten(payload.deviceId, payload.btMac)
        router.clearDormantStoppedPeer(payload.deviceId, payload.btMac)
        val existingSaved = router.settingsStore.getSavedPeer(payload.deviceId)
        val discoveredLanMatchIp = router.discoveredLanPeers.value.firstOrNull {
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
            router.bluetoothTransport.findMacByDeviceIdOrName(
                targetDeviceId = payload.deviceId,
                targetName = payload.deviceName,
                preferClassicOnly = preferClassicOnly
            ) ?: existingSaved?.btMac.orEmpty()
        }

        val targetKey = payload.deviceId.ifBlank { effectiveBtMac.ifBlank { targetIp } }
        router._connectingPeerId.value = targetKey
        router.setConnectAttemptStage(
            targetKey = targetKey,
            stage = ConnectAttemptStage.RESOLVING,
            detail = "Preparing ${payload.qrTransportMode.label} link to ${payload.deviceName}",
            targetName = payload.deviceName,
            transportLabel = if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) "Bluetooth" else "Wi-Fi Direct"
        )
        scheduleConnectingPeerWatchdog(targetKey, timeoutMs = 40_000L)

        val qrToken = payload.sessionAuthToken.ifBlank { existingSaved?.sessionAuthToken.orEmpty() }
        val pendingRecord = SavedPeerRecord(
            deviceId = payload.deviceId,
            customName = existingSaved?.customName ?: payload.deviceName,
            btMac = effectiveBtMac,
            wifiDirectMac = payload.wifiDirectMac.ifBlank { existingSaved?.wifiDirectMac.orEmpty() },
            lastIp = if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) existingSaved?.lastIp else targetIp,
            isDefault = existingSaved?.isDefault ?: router.settingsStore.savedPeers.value.isEmpty(),
            savedHotspotSsid = payload.wifiDirectSsid.ifBlank { existingSaved?.savedHotspotSsid },
            savedHotspotPassword = payload.wifiDirectPassphrase.ifBlank { existingSaved?.savedHotspotPassword },
            hasSimCard = payload.hasSimCard || (existingSaved?.hasSimCard == true),
            topologyMode = payload.topologyMode,
            sessionAuthToken = qrToken
        )
        if (payload.deviceId.isNotBlank()) {
            router.pendingQrPeerRecords[payload.deviceId] = pendingRecord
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
                initiatorDeviceId = router.localDeviceId
            )
        )
        if (payload.deviceId.isNotBlank()) router.pendingOutboundPairIntents[payload.deviceId] = qrPairIntent
        if (effectiveBtMac.isNotBlank()) router.pendingOutboundPairIntents[effectiveBtMac.uppercase()] = qrPairIntent
        if (payload.qrTransportMode != QrTransportMode.BLUETOOTH && targetIp.isNotBlank()) {
            router.pendingOutboundPairIntents[targetIp] = qrPairIntent
        }

        if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) {
            router.scope.launch(Dispatchers.IO) {
                router.bluetoothTransport.start()
                if (effectiveBtMac.isNotBlank()) {
                    router.pendingQrBtTimeoutJob?.cancel()
                    router.pendingQrBtTimeoutJob = null
                    router.pendingQrBtTargetDeviceId = null
                    router.pendingQrBtTargetName = null
                    router.pendingQrBtTargetPsm = 0
                    router.pendingQrBtRequiresClassic = false
                    router.connectBtDevice(effectiveBtMac, l2capPsmOverride = payload.l2capPsm)
                    router.refreshHealthInternal("Connecting Bluetooth QR -> ${payload.deviceName}")
                } else {
                    router.pendingQrBtTimeoutJob?.cancel()
                    router.pendingQrBtTargetDeviceId = payload.deviceId
                    router.pendingQrBtTargetName = payload.deviceName
                    router.pendingQrBtTargetPsm = payload.l2capPsm
                    router.pendingQrBtRequiresClassic = preferClassicOnly
                    router.startBtDiscoveryScan(forceActiveClassicInquiry = true)
                    router.refreshHealthInternal("Searching Bluetooth for ${payload.deviceName}...")
                    router.pendingQrBtTimeoutJob = router.scope.launch {
                        delay(18_000L)
                        if (router.pendingQrBtTargetDeviceId == payload.deviceId &&
                            !router.bluetoothTransport.hasPeer(payload.deviceId)
                        ) {
                            router.pendingQrBtTargetDeviceId = null
                            router.pendingQrBtTargetName = null
                            router.pendingQrBtTargetPsm = 0
                            router.pendingQrBtRequiresClassic = false
                            clearConnectingPeerIfMatches(payload.deviceId, payload.deviceName)
                            removePendingOutboundPairIntent(payload.deviceId, null, null)
                            router.refreshHealthInternal("Host not found over Bluetooth — tap Make Visible on Host and retry")
                        }
                    }
                }
            }
            return
        }

        router.scope.launch(Dispatchers.IO) {
            if (!router.lanTransport.isRunning) router.lanTransport.start(router._health.value.isHubRole)
            router.ensureFileServerStarted()
            router.internetProxyServer.start()
            if (fastLanIp.isNotBlank() && fastLanIp != WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP) {
                router.refreshHealthInternal("Checking shared Wi-Fi / Hotspot fast link to $fastLanIp...")
                val fastConnected = router.lanTransport.tryFastConnectToHost(
                    host = fastLanIp,
                    port = targetPort,
                    expectedPeerId = payload.deviceId,
                    timeoutMs = 1800
                )
                if (fastConnected) {
                    // Keep socket quarantined until PairConfirm / PairChallengeResponse completes.
                    dispatchPairRequestOnLiveSocket(
                        canonicalId = payload.deviceId,
                        btAddress = null,
                        transport = TransportType.LAN_MDNS
                    )
                    router.refreshHealthInternal("Verifying QR link over shared Wi-Fi -> ${payload.deviceName} ($fastLanIp)")
                    return@launch
                }
            }
            if (payload.wifiDirectSsid.isNotBlank()) {
                router.refreshHealthInternal("Joining Wi-Fi Direct (${payload.wifiDirectSsid})...")
                router.setConnectAttemptStage(
                    targetKey = targetKey,
                    stage = ConnectAttemptStage.JOINING_LINK,
                    detail = "Joining Wi-Fi Direct (${payload.wifiDirectSsid})",
                    targetName = payload.deviceName,
                    transportLabel = "Wi-Fi Direct"
                )
                val joinedFlag = AtomicBoolean(false)
                val joinGuardJob = router.scope.launch {
                    delay(38_000L)
                    if (!joinedFlag.get() && !router.lanTransport.hasPeer(payload.deviceId)) {
                        clearConnectingPeerIfMatches(payload.deviceId, targetIp)
                        removePendingOutboundPairIntent(payload.deviceId, null, targetIp)
                        val msg = "Wi-Fi Direct join timed out — keep Host QR open and confirm Android Wi-Fi prompt"
                        router.setConnectAttemptStage(targetKey, ConnectAttemptStage.FAILED, msg, errorReason = msg, targetName = payload.deviceName, transportLabel = "Wi-Fi Direct")
                        router.refreshHealthInternal(msg)
                    }
                }
                router.qrPairingManager.joinScannedWifiDirectGroup(
                    payload = payload,
                    onGroupJoined = { groupOwnerIp, port ->
                        joinedFlag.set(true)
                        joinGuardJob.cancel()
                        scheduleConnectingPeerWatchdog(targetKey, timeoutMs = 30_000L)
                        router.scope.launch {
                            var connected = false
                            for (attempt in 1..10) {
                                val ok = router.lanTransport.tryFastConnectToHost(
                                    host = groupOwnerIp,
                                    port = port,
                                    expectedPeerId = payload.deviceId,
                                    timeoutMs = 1800
                                )
                                if (ok) {
                                    connected = true
                                    dispatchPairRequestOnLiveSocket(
                                        canonicalId = payload.deviceId,
                                        btAddress = null,
                                        transport = TransportType.WIFI_DIRECT
                                    )
                                    break
                                }
                                delay(650L)
                            }
                            if (!connected && !router.lanTransport.hasPeer(payload.deviceId)) {
                                router.lanTransport.connectToHost(host = groupOwnerIp, port = port, expectedPeerId = payload.deviceId)
                            }
                        }
                        router.refreshHealthInternal("QR Wi-Fi Direct connecting -> ${payload.deviceName} ($groupOwnerIp:$port)")
                    },
                    onFailed = { reason ->
                        joinGuardJob.cancel()
                        clearConnectingPeerIfMatches(payload.deviceId, targetIp)
                        removePendingOutboundPairIntent(payload.deviceId, null, targetIp)
                        val msg = reason.ifBlank { "Wi-Fi Direct join failed — confirm Android Wi-Fi prompt" }
                        router.setConnectAttemptStage(targetKey, ConnectAttemptStage.FAILED, msg, errorReason = msg, targetName = payload.deviceName, transportLabel = "Wi-Fi Direct")
                        router.refreshHealthInternal(msg)
                    },
                    onProgress = { progressMsg ->
                        router.setConnectAttemptStage(targetKey, ConnectAttemptStage.JOINING_LINK, progressMsg, targetName = payload.deviceName, transportLabel = "Wi-Fi Direct")
                    }
                )
            } else if (fastLanIp.isNotBlank()) {
                router.lanTransport.connectToHost(host = fastLanIp, port = targetPort, expectedPeerId = payload.deviceId)
                router.refreshHealthInternal("QR TCP connecting -> ${payload.deviceName} ($fastLanIp:$targetPort)")
            } else {
                router.startWifiDiscoveryScan()
                if (effectiveBtMac.isNotBlank()) {
                    if (!router.bluetoothTransport.isRunning) router.bluetoothTransport.start()
                    router.connectBtDevice(effectiveBtMac)
                } else {
                    clearConnectingPeerIfMatches(payload.deviceId, targetIp)
                    router.refreshHealthInternal("Host Wi-Fi QR had no address yet — reopen Host Wi-Fi QR and rescan")
                }
            }
        }
    }

    private var activeWatchdogJob: kotlinx.coroutines.Job? = null
    private val recentlyAcceptedPairSessions = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    fun cancelActiveWatchdog() {
        activeWatchdogJob?.cancel()
        activeWatchdogJob = null
    }

    fun clearConnectingPeerIfMatches(vararg candidates: String?) {
        val current = router._connectingPeerId.value ?: return
        val matched = candidates.filterNotNull().any { candidate ->
            candidate.isNotBlank() && current.equals(candidate, ignoreCase = true)
        }
        if (matched || candidates.isEmpty()) {
            router._connectingPeerId.value = null
            cancelActiveWatchdog()
        }
    }

    fun scheduleConnectingPeerWatchdog(targetKey: String, timeoutMs: Long = 30_000L) {
        if (targetKey.isBlank()) return
        activeWatchdogJob?.cancel()
        activeWatchdogJob = router.scope.launch {
            delay(timeoutMs)
            val current = router._connectingPeerId.value
            if (current != null && current.equals(targetKey, ignoreCase = true)) {
                val activeStage = router._connectAttempt.value?.stage
                val timeoutMessage = when (activeStage) {
                    ConnectAttemptStage.RESOLVING -> "Device address could not be resolved — refresh list and retry"
                    ConnectAttemptStage.JOINING_LINK -> "Wi-Fi Direct / Hotspot link timed out — confirm prompt on both phones"
                    ConnectAttemptStage.AUTH_VERIFY -> "Verification timed out — accept the 6-digit code on the other phone"
                    else -> "Connection timed out — ensure Bridge is open and visible on the peer"
                }
                router._connectingPeerId.value = null
                removePendingOutboundPairIntent(targetKey, null, null)
                router.pendingQrPeerRecords.remove(targetKey)
                router.setConnectAttemptStage(
                    targetKey = targetKey,
                    stage = ConnectAttemptStage.FAILED,
                    detail = timeoutMessage,
                    errorReason = timeoutMessage
                )
                router.refreshHealthInternal(timeoutMessage)
            }
        }
    }

    fun removePendingOutboundPairIntent(peerId: String?, btMac: String?, ipAddress: String?) {
        router.pendingOutboundPairIntents.entries.removeIf { (key, intent) ->
            (!peerId.isNullOrBlank() && (key.equals(peerId, ignoreCase = true) || intent.peerDeviceId.equals(peerId, ignoreCase = true))) ||
                (!btMac.isNullOrBlank() && (key.equals(btMac, ignoreCase = true) || intent.btMac.equals(btMac, ignoreCase = true))) ||
                (!ipAddress.isNullOrBlank() && (key == ipAddress || intent.ipAddress == ipAddress))
        }
    }

    private fun promoteVerifiedPeer(
        peerId: String,
        peerName: String,
        peerRole: TopologyMode,
        transport: TransportType,
        btMac: String?,
        ipAddress: String?,
        sessionAuthToken: String,
        pairwiseSecretHex: String = ""
    ): Boolean {
        if (peerId.isBlank()) return false
        val pendingQr = router.pendingQrPeerRecords.remove(peerId)
            ?: router.pendingQrPeerRecords.entries.firstOrNull { (key, rec) ->
                peerId.startsWith(key, ignoreCase = true) ||
                    key.startsWith(peerId, ignoreCase = true) ||
                    (!btMac.isNullOrBlank() && rec.btMac.equals(btMac, ignoreCase = true))
            }?.let { (matchedKey, rec) ->
                router.pendingQrPeerRecords.remove(matchedKey)
                rec
            }
        val existingSaved = router.settingsStore.getSavedPeer(peerId)
        val baseRecord = existingSaved ?: pendingQr
        val defaultAccess = router.settingsStore.defaultAccessPermissions.value
        val resolvedMac = btMac?.takeIf { it.isNotBlank() }
            ?: router.bluetoothTransport.getPeerMacAddress(peerId)
            ?: baseRecord?.btMac.orEmpty()
        val resolvedIp = ipAddress?.takeIf { it.isNotBlank() }
            ?: router.peerMap[peerId]?.ipAddress
            ?: baseRecord?.lastIp
        val resolvedToken = sessionAuthToken.ifBlank {
            baseRecord?.sessionAuthToken?.takeIf { it.isNotBlank() }
                ?: router.qrPairingManager.getOrCreateSessionAuthToken()
        }
        val resolvedPairwiseSecret = pairwiseSecretHex.ifBlank {
            existingSaved?.pairwiseSecretHex.orEmpty()
        }.ifBlank { generatePairwiseSecretHex() }
        val resolvedAccess = existingSaved?.accessPermissions() ?: defaultAccess
        val resolvedTrustTier = existingSaved?.trustTier ?: pendingQr?.trustTier ?: PeerTrustTier.OWNER_TRUSTED
        val resolvedGroupId = existingSaved?.groupId ?: pendingQr?.groupId

        // Post-auth TLS pinning: pin peer certificate ONLY after explicit Accept or valid HMAC proof.
        val normResolvedIp = resolvedIp?.let { CanonicalPeerResolver.normalizeClientIp(it) }
        val isTcpTransport = transport != TransportType.BLUETOOTH_RFCOMM && transport != TransportType.BLE_GATT
        val capturedFp = if (isTcpTransport) {
            router.lanTransport.getPeerCertFingerprint(peerId)
                .ifBlank { normResolvedIp?.let { router.lanTransport.getPeerCertFingerprint(it) }.orEmpty() }
                .ifBlank { resolvedIp?.let { router.lanTransport.getPeerCertFingerprint(it) }.orEmpty() }
                .ifBlank { router.lanTransport.getSoleUnauthenticatedPeerCertFingerprint() }
                .takeIf { it.isNotBlank() }
        } else {
            null
        }
        if (!capturedFp.isNullOrBlank()) {
            val pinOk = router.deviceTlsKeystore.verifyOrPinPeerFingerprint(peerId, peerName.ifBlank { peerId }, capturedFp)
            if (!pinOk) {
                router.lanTransport.disconnectPeer(peerId)
                val msg = "Certificate mismatch for ${peerName.ifBlank { peerId }} — possible MITM blocked"
                router.setConnectAttemptStage(
                    targetKey = peerId,
                    stage = ConnectAttemptStage.FAILED,
                    detail = msg,
                    errorReason = msg,
                    targetName = peerName.ifBlank { peerId }
                )
                router.refreshHealthInternal(msg)
                return false
            }
        }
        router.canonicalPeerResolver.registerAliases(
            canonicalDeviceId = peerId,
            btClassicMac = resolvedMac,
            ipAddress = resolvedIp.orEmpty()
        )
        router.lanTransport.markPeerAuthenticated(peerId)
        router.bluetoothTransport.markPeerAuthenticated(peerId)
        removePendingOutboundPairIntent(peerId, resolvedMac, resolvedIp)

        router.settingsStore.upsertSavedPeer(
            SavedPeerRecord(
                deviceId = peerId,
                customName = baseRecord?.customName?.ifBlank { peerName } ?: peerName,
                btMac = resolvedMac,
                wifiDirectMac = baseRecord?.wifiDirectMac.orEmpty(),
                lastIp = resolvedIp,
                isDefault = baseRecord?.isDefault ?: router.settingsStore.savedPeers.value.isEmpty(),
                savedHotspotSsid = baseRecord?.savedHotspotSsid,
                savedHotspotPassword = baseRecord?.savedHotspotPassword,
                hasSimCard = (router.peerMap[peerId]?.hasSimCard == true) || (baseRecord?.hasSimCard == true),
                topologyMode = peerRole,
                androidSdkVersion = baseRecord?.androidSdkVersion ?: (router.peerMap[peerId]?.capabilities?.androidSdkVersion ?: 0),
                simSlotLabels = baseRecord?.simSlotLabels.orEmpty(),
                sessionAuthToken = resolvedToken,
                allowCalls = resolvedAccess.allowCalls,
                allowContacts = resolvedAccess.allowContacts,
                allowSms = resolvedAccess.allowSms,
                allowFiles = resolvedAccess.allowFiles,
                pairwiseSecretHex = resolvedPairwiseSecret,
                knownBleMac = existingSaved?.knownBleMac.orEmpty(),
                trustTier = resolvedTrustTier,
                groupId = resolvedGroupId
            )
        )
        val existingState = router.peerMap[peerId]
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
            activeTransport = router.packetCoordinator.pickHigherTransport(existingState?.activeTransport, transport),
            isSavedPeer = true,
            lastSeenEpochMs = System.currentTimeMillis(),
            connectionLifecycleState = ConnectionLifecycleState.CONNECTED,
            accessPermissions = resolvedAccess
        )
        router.peerMap[peerId] = router.packetCoordinator.enrichPeerWithSavedRecord(promoted, resolvedMac.ifBlank { null })
        clearConnectingPeerIfMatches(peerId, resolvedMac, resolvedIp)
        router.setConnectAttemptStage(
            targetKey = peerId,
            stage = ConnectAttemptStage.CONNECTED,
            detail = "Connected to ${peerName.ifBlank { peerId }}",
            targetName = peerName.ifBlank { peerId },
            transportLabel = transport.name
        )
        if (router.pendingOutboundPairIntents.isEmpty() && router.pendingQrPeerRecords.isEmpty()) {
            router.deviceTlsKeystore.endPairingWindow()
        }
        return true
    }

    private fun generatePairwiseSecretHex(): String {
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun dispatchPairRequestOnLiveSocket(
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
        val peerIp = router.peerMap[canonicalId]?.ipAddress
        val intent = router.pendingOutboundPairIntents.remove(canonicalId)
            ?: (btAddress?.uppercase()?.let { router.pendingOutboundPairIntents.remove(it) })
            ?: router.pendingOutboundPairIntents.values.firstOrNull {
                (btAddress != null && it.btMac.equals(btAddress, ignoreCase = true)) ||
                    it.peerDeviceId.equals(canonicalId, ignoreCase = true) ||
                    (it.peerDeviceId.isNotBlank() && (
                        canonicalId.startsWith(it.peerDeviceId, ignoreCase = true) ||
                            it.peerDeviceId.equals(peerShortId, ignoreCase = true)
                        )) ||
                    (!peerIp.isNullOrBlank() && it.ipAddress == peerIp) ||
                    (!peerIp.isNullOrBlank() &&
                        peerIp.startsWith("192.168.49.") &&
                        it.transport == TransportType.WIFI_DIRECT &&
                        (it.ipAddress.isNullOrBlank() || it.ipAddress.startsWith("192.168.49.")))
            }?.also { found ->
                router.pendingOutboundPairIntents.entries.removeIf { it.value.sessionId == found.sessionId }
            }

        if (intent != null) {
            router.pendingOutboundPairIntents.entries.removeIf { it.value.sessionId == intent.sessionId }
            val effectiveRole = if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
            val req = ControlPacket.PairRequestPacket(
                sessionId = intent.sessionId,
                initiatorDeviceId = router.localDeviceId,
                initiatorDeviceName = router.localDeviceName,
                initiatorRole = effectiveRole,
                initiatorNonce = intent.initiatorNonce,
                transport = transport,
                savedTokenHmac = intent.savedTokenHmac
            )
            // Keep intent active until promoteVerifiedPeer/decline/timeout so PairChallengeResponse and PairConfirm verify exact sessionId & nonce.
            val intentKey = canonicalId.ifBlank { intent.peerDeviceId }
            if (intentKey.isNotBlank()) {
                router.pendingOutboundPairIntents[intentKey] = intent.copy(peerDeviceId = intentKey)
            }
            val sent = router.sendPacketDirectInternal(
                packet = req,
                targetDeviceId = canonicalId.ifBlank { intent.peerDeviceId.takeIf { it.isNotBlank() } },
                preferLowPowerBt = intent.btMac.isNotBlank() || transport == TransportType.BLUETOOTH_RFCOMM
            )
            if (sent) {
                router.refreshHealthInternal("Socket connected to ${intent.peerDeviceName} — awaiting pairing confirmation...")
            }
            return sent
        }

        val savedRecord = router.settingsStore.findSavedPeerByIdOrMac(canonicalId, btAddress)
            ?: router.pendingQrPeerRecords[canonicalId]
        val userInitiatedConnection = router._connectingPeerId.value != null
        val shouldAutoInitiateHandshake = savedRecord != null ||
            (router.activePendingPairing == null && userInitiatedConnection)
        if (!shouldAutoInitiateHandshake) return false

        val effectiveRole = if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        val autoSessionId = "auto-pair-$now"
        val autoInitiatorNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
        val hmacSecret = savedRecord?.pairwiseSecretHex?.takeIf { it.isNotBlank() }
            ?: savedRecord?.sessionAuthToken.orEmpty()
        val autoHmac = computeSavedTokenHmacHex(
            token = hmacSecret,
            sessionId = autoSessionId,
            initiatorNonce = autoInitiatorNonce,
            initiatorDeviceId = router.localDeviceId
        )
        val autoIntent = OutboundPairIntent(
            sessionId = autoSessionId,
            peerDeviceId = canonicalId,
            peerDeviceName = savedRecord?.customName.orEmpty().ifBlank { canonicalId },
            peerRole = savedRecord?.topologyMode ?: TopologyMode.HOST,
            transport = transport,
            initiatorNonce = autoInitiatorNonce,
            btMac = btAddress.orEmpty(),
            ipAddress = peerIp,
            savedTokenHmac = autoHmac
        )
        if (canonicalId.isNotBlank()) {
            router.pendingOutboundPairIntents[canonicalId] = autoIntent
        }
        val autoReq = ControlPacket.PairRequestPacket(
            sessionId = autoSessionId,
            initiatorDeviceId = router.localDeviceId,
            initiatorDeviceName = router.localDeviceName,
            initiatorRole = effectiveRole,
            initiatorNonce = autoInitiatorNonce,
            transport = transport,
            savedTokenHmac = autoHmac
        )
        val sent = router.sendPacketDirectInternal(
            packet = autoReq,
            targetDeviceId = canonicalId.takeIf { it.isNotBlank() },
            preferLowPowerBt = transport == TransportType.BLUETOOTH_RFCOMM
        )
        if (!sent && canonicalId.isNotBlank()) {
            router.pendingOutboundPairIntents.remove(canonicalId)
        }
        return sent
    }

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
            router._connectingPeerId.value = targetConnectKey
            router.setConnectAttemptStage(
                targetKey = targetConnectKey,
                stage = ConnectAttemptStage.CONNECTING,
                detail = "Connecting to $peerDeviceName...",
                targetName = peerDeviceName,
                transportLabel = transport.name
            )
            scheduleConnectingPeerWatchdog(targetConnectKey, timeoutMs = 30_000L)
        }
        val sessionId = "pair-${System.currentTimeMillis()}"
        val initiatorNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
        val saved = router.settingsStore.getSavedPeer(peerDeviceId)
            ?: btMac.takeIf { it.isNotBlank() }?.let { mac ->
                router.settingsStore.savedPeers.value.firstOrNull { it.btMac.equals(mac, ignoreCase = true) }
            }
        val authSecret = saved?.pairwiseSecretHex?.takeIf { it.isNotBlank() }
            ?: saved?.sessionAuthToken.orEmpty()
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
                token = authSecret,
                sessionId = sessionId,
                initiatorNonce = initiatorNonce,
                initiatorDeviceId = router.localDeviceId
            )
        )
        if (peerDeviceId.isNotBlank()) router.pendingOutboundPairIntents[peerDeviceId] = intent
        if (btMac.isNotBlank()) router.pendingOutboundPairIntents[btMac.uppercase()] = intent
        if (!ipAddress.isNullOrBlank()) router.pendingOutboundPairIntents[ipAddress] = intent

        val alreadyConnectedOnSocket = (peerDeviceId.isNotBlank() &&
            (router.bluetoothTransport.hasPeer(peerDeviceId) || router.lanTransport.hasPeer(peerDeviceId))) ||
            (btMac.isNotBlank() && router.bluetoothTransport.hasPeer(btMac))

        if (btMac.isNotBlank() && (transport == TransportType.BLUETOOTH_RFCOMM || transport == TransportType.BLE_GATT)) {
            router.connectBtDevice(btMac)
        } else if (!ipAddress.isNullOrBlank()) {
            router.connectSavedPeerByIp(peerDeviceId, ipAddress)
        }

        if (alreadyConnectedOnSocket) {
            dispatchPairRequestOnLiveSocket(
                canonicalId = peerDeviceId.ifBlank { btMac },
                btAddress = btMac.ifBlank { null },
                transport = transport
            )
        } else {
            router.refreshHealthInternal("Connecting socket to $peerDeviceName...")
        }
    }

    fun acceptIncomingPairing() {
        val pending = router.activePendingPairing ?: return
        val token = router.qrPairingManager.getOrCreateSessionAuthToken()
        val existingPairwise = router.settingsStore.getSavedPeer(pending.peerDeviceId)?.pairwiseSecretHex.orEmpty()
        val pairwiseSecret = existingPairwise.ifBlank { generatePairwiseSecretHex() }
        val effectiveRole = if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        val promotedOk = promoteVerifiedPeer(
            peerId = pending.peerDeviceId,
            peerName = pending.peerDeviceName,
            peerRole = pending.peerRole,
            transport = pending.transport,
            btMac = pending.peerBtMac.ifBlank { null },
            ipAddress = pending.peerIpAddress,
            sessionAuthToken = token,
            pairwiseSecretHex = pairwiseSecret
        )
        val nowMs = System.currentTimeMillis()
        recentlyAcceptedPairSessions.entries.removeIf { nowMs - it.value.second > 60_000L }
        recentlyAcceptedPairSessions[pending.sessionId] = pending.peerDeviceId to nowMs
        router.activePendingPairing = null
        if (!promotedOk) return
        val confirm = ControlPacket.PairConfirmPacket(
            sessionId = pending.sessionId,
            senderDeviceId = router.localDeviceId,
            senderDeviceName = router.localDeviceName,
            senderRole = effectiveRole,
            accepted = true,
            verificationCode = pending.verificationCode,
            sessionAuthToken = token,
            pairwiseSecretHex = pairwiseSecret
        )
        router.sendPacket(
            confirm,
            targetDeviceId = pending.peerDeviceId.takeIf { it.isNotBlank() },
            preferLowPowerBt = pending.transport == TransportType.BLUETOOTH_RFCOMM
        )
        router.sendPacket(
            ControlPacket.HeartbeatPacket(
                state = router.getLocalPeerSnapshot(),
                sentAtEpochMs = System.currentTimeMillis()
            ),
            targetDeviceId = pending.peerDeviceId.takeIf { it.isNotBlank() }
        )
        router.publishPeersInternal()
        router.flushPendingWakeCommands(pending.peerDeviceId)
        router.refreshHealthInternal("Paired & verified with ${pending.peerDeviceName}")
        router.triggerAutoPersonalDataSyncOnConnect(pending.peerDeviceId)
    }

    fun declineIncomingPairing() {
        val pending = router.activePendingPairing ?: return
        val effectiveRole = if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        val confirm = ControlPacket.PairConfirmPacket(
            sessionId = pending.sessionId,
            senderDeviceId = router.localDeviceId,
            senderDeviceName = router.localDeviceName,
            senderRole = effectiveRole,
            accepted = false,
            verificationCode = pending.verificationCode,
            sessionAuthToken = ""
        )
        router.sendPacket(
            confirm,
            targetDeviceId = pending.peerDeviceId.takeIf { it.isNotBlank() },
            preferLowPowerBt = pending.transport == TransportType.BLUETOOTH_RFCOMM
        )
        if (router.peerMap[pending.peerDeviceId]?.connectionLifecycleState == ConnectionLifecycleState.VERIFYING) {
            router.peerMap.remove(pending.peerDeviceId)
        }
        router.activePendingPairing = null
        clearConnectingPeerIfMatches(pending.peerDeviceId, pending.peerBtMac, pending.peerIpAddress)
        router.setConnectAttemptStage(
            targetKey = pending.peerDeviceId,
            stage = ConnectAttemptStage.CANCELLED,
            detail = "Declined pairing with ${pending.peerDeviceName}",
            targetName = pending.peerDeviceName
        )
        router.publishPeersInternal()
        router.refreshHealthInternal("Declined pairing with ${pending.peerDeviceName}")
    }

    fun hasActivePairingForPeer(canonicalId: String): Boolean {
        if (canonicalId.isBlank()) return false
        if (router.activePendingPairing?.peerDeviceId?.equals(canonicalId, ignoreCase = true) == true) return true
        if (router.pendingQrPeerRecords.containsKey(canonicalId)) return true
        if (router.pendingOutboundPairIntents.containsKey(canonicalId)) return true
        return router.pendingOutboundPairIntents.values.any { it.peerDeviceId.equals(canonicalId, ignoreCase = true) }
    }

    fun computeSavedTokenHmacHex(
        token: String,
        sessionId: String,
        initiatorNonce: String,
        initiatorDeviceId: String
    ): String {
        if (token.isBlank()) return ""
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA256"))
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
        return expected.size == submitted.size && MessageDigest.isEqual(expected, submitted)
    }

    fun handleIncomingPairRequestInternal(
        peerKey: String,
        btAddress: String?,
        transport: TransportType,
        packet: ControlPacket.PairRequestPacket
    ) {
        val saved = router.settingsStore.findSavedPeerByIdOrMac(packet.initiatorDeviceId, btAddress)
        val localQrToken = router.qrPairingManager.getOrCreateSessionAuthToken()
        val hasValidQrToken = verifySavedTokenHmacHex(localQrToken, packet)
        val isForgotten = router.isPeerForgotten(packet.initiatorDeviceId, btAddress)
        // Security fix: empty saved token NEVER auto-accepts; require valid HMAC over pairwiseSecretHex or non-empty sessionAuthToken.
        val hasValidPairwiseSecret = !isForgotten && saved != null &&
            saved.pairwiseSecretHex.isNotBlank() &&
            verifySavedTokenHmacHex(saved.pairwiseSecretHex, packet)
        val hasValidSavedToken = hasValidPairwiseSecret || (
            !isForgotten && saved != null &&
                saved.sessionAuthToken.isNotBlank() &&
                verifySavedTokenHmacHex(saved.sessionAuthToken, packet)
            )
        if (hasValidQrToken && isForgotten) {
            router.clearPeerForgotten(packet.initiatorDeviceId, btAddress)
        }
        val autoAccept = hasValidSavedToken || hasValidQrToken

        val responderNonce = WifiDirectQrPairingManager.generateSessionAuthToken(8)
        val code = PacketCodec.computeSixDigitVerificationCode(
            deviceIdA = packet.initiatorDeviceId,
            deviceIdB = router.localDeviceId,
            nonceA = packet.initiatorNonce,
            nonceB = responderNonce,
            transport = transport
        )
        val effectiveRole = if (router._health.value.isHubRole) TopologyMode.HOST else TopologyMode.RECEIVER
        val token = if (hasValidSavedToken && !hasValidQrToken && !saved?.sessionAuthToken.isNullOrBlank()) {
            saved!!.sessionAuthToken
        } else {
            localQrToken
        }
        val pairwiseSecret = if (autoAccept) {
            saved?.pairwiseSecretHex?.takeIf { it.isNotBlank() } ?: generatePairwiseSecretHex()
        } else ""

        if (autoAccept) {
            val promotedOk = promoteVerifiedPeer(
                peerId = packet.initiatorDeviceId,
                peerName = packet.initiatorDeviceName,
                peerRole = packet.initiatorRole,
                transport = transport,
                btMac = btAddress,
                ipAddress = router.peerMap[packet.initiatorDeviceId]?.ipAddress,
                sessionAuthToken = token,
                pairwiseSecretHex = pairwiseSecret
            )
            if (!promotedOk) return
            val confirm = ControlPacket.PairConfirmPacket(
                sessionId = packet.sessionId,
                senderDeviceId = router.localDeviceId,
                senderDeviceName = router.localDeviceName,
                senderRole = effectiveRole,
                accepted = true,
                verificationCode = code,
                sessionAuthToken = token,
                pairwiseSecretHex = pairwiseSecret
            )
            router.sendPacket(
                confirm,
                targetDeviceId = packet.initiatorDeviceId.takeIf { it.isNotBlank() },
                preferLowPowerBt = transport == TransportType.BLUETOOTH_RFCOMM
            )
            router.sendPacket(
                ControlPacket.HeartbeatPacket(
                    state = router.getLocalPeerSnapshot(),
                    sentAtEpochMs = System.currentTimeMillis()
                ),
                targetDeviceId = packet.initiatorDeviceId.takeIf { it.isNotBlank() }
            )
            router.publishPeersInternal()
            router.flushPendingWakeCommands(packet.initiatorDeviceId)
            router.replayActiveNotificationsToPeer(packet.initiatorDeviceId)
            router.triggerAutoPersonalDataSyncOnConnect(packet.initiatorDeviceId)
        } else {
            router.activePendingPairing = PendingPairingSession(
                sessionId = packet.sessionId,
                peerDeviceId = packet.initiatorDeviceId,
                peerDeviceName = packet.initiatorDeviceName,
                peerRole = packet.initiatorRole,
                transport = transport,
                verificationCode = code,
                isIncoming = true,
                peerBtMac = btAddress.orEmpty(),
                peerIpAddress = router.peerMap[packet.initiatorDeviceId]?.ipAddress
            )
            router.setConnectAttemptStage(
                targetKey = packet.initiatorDeviceId,
                stage = ConnectAttemptStage.AUTH_VERIFY,
                detail = "Verify 6-digit code ${PacketCodec.formatSixDigitCode(code)}",
                targetName = packet.initiatorDeviceName,
                transportLabel = transport.name
            )
            scheduleConnectingPeerWatchdog(packet.initiatorDeviceId, timeoutMs = 45_000L)
        }

        val challenge = ControlPacket.PairChallengeResponsePacket(
            sessionId = packet.sessionId,
            responderDeviceId = router.localDeviceId,
            responderDeviceName = router.localDeviceName,
            responderRole = effectiveRole,
            initiatorNonce = packet.initiatorNonce,
            responderNonce = responderNonce,
            verificationCode = code,
            autoAcceptedSavedPeer = autoAccept,
            sessionAuthToken = if (autoAccept) token else "",
            pairwiseSecretHex = pairwiseSecret
        )
        router.sendPacket(
            challenge,
            targetDeviceId = packet.initiatorDeviceId.ifBlank { peerKey },
            preferLowPowerBt = transport == TransportType.BLUETOOTH_RFCOMM
        )
        router.refreshHealthInternal(
            if (autoAccept) "Reconnected saved device ${packet.initiatorDeviceName}"
            else "Incoming connection request from ${packet.initiatorDeviceName} (Code: ${PacketCodec.formatSixDigitCode(code)})"
        )
    }

    fun handleIncomingPairChallengeResponseInternal(
        peerKey: String,
        btAddress: String?,
        transport: TransportType,
        packet: ControlPacket.PairChallengeResponsePacket
    ) {
        val responderId = packet.responderDeviceId.ifBlank { peerKey }
        val existingSaved = router.settingsStore.findSavedPeerByIdOrMac(responderId, btAddress)
        val isSavedLocally = existingSaved != null
        val isForgotten = router.isPeerForgotten(responderId, btAddress)
        val matchingIntent = router.pendingOutboundPairIntents.values.firstOrNull {
            it.sessionId == packet.sessionId &&
                (it.initiatorNonce.isBlank() || it.initiatorNonce == packet.initiatorNonce) &&
                (it.peerDeviceId.isBlank() || it.peerDeviceId.equals(responderId, ignoreCase = true))
        }
        val hasFreshQrIntent = matchingIntent != null &&
            matchingIntent.sessionId.startsWith("qr-") &&
            router.pendingQrPeerRecords.containsKey(responderId)
        val isActiveOutboundPair = matchingIntent != null
        val allowAutoAccept = !isForgotten && packet.autoAcceptedSavedPeer && (
            (isSavedLocally && isActiveOutboundPair) ||
                hasFreshQrIntent
            )
        if (allowAutoAccept) {
            val preservedToken = if (!hasFreshQrIntent && !existingSaved?.sessionAuthToken.isNullOrBlank()) {
                existingSaved!!.sessionAuthToken
            } else {
                packet.sessionAuthToken
            }
            val preservedSecret = if (!hasFreshQrIntent && !existingSaved?.pairwiseSecretHex.isNullOrBlank()) {
                existingSaved!!.pairwiseSecretHex
            } else {
                packet.pairwiseSecretHex
            }
            val promotedOk = promoteVerifiedPeer(
                peerId = responderId,
                peerName = packet.responderDeviceName,
                peerRole = packet.responderRole,
                transport = transport,
                btMac = btAddress ?: router.activePendingPairing?.peerBtMac,
                ipAddress = router.peerMap[responderId]?.ipAddress ?: router.activePendingPairing?.peerIpAddress,
                sessionAuthToken = preservedToken,
                pairwiseSecretHex = preservedSecret
            )
            if (!promotedOk) return
            router.activePendingPairing = null
            router.publishPeersInternal()
            router.flushPendingWakeCommands(responderId)
            router.sendPacket(
                ControlPacket.HeartbeatPacket(
                    state = router.getLocalPeerSnapshot(),
                    sentAtEpochMs = System.currentTimeMillis()
                ),
                targetDeviceId = responderId
            )
            router.refreshHealthInternal("Connected to saved peer ${packet.responderDeviceName}")
            router.replayActiveNotificationsToPeer(responderId)
            router.triggerAutoPersonalDataSyncOnConnect(responderId)
            return
        }
        val code = PacketCodec.computeSixDigitVerificationCode(
            deviceIdA = router.localDeviceId,
            deviceIdB = responderId,
            nonceA = packet.initiatorNonce,
            nonceB = packet.responderNonce,
            transport = transport
        )
        clearConnectingPeerIfMatches(responderId, btAddress, router.peerMap[responderId]?.ipAddress)
        router.activePendingPairing = PendingPairingSession(
            sessionId = packet.sessionId,
            peerDeviceId = responderId,
            peerDeviceName = packet.responderDeviceName,
            peerRole = packet.responderRole,
            transport = transport,
            verificationCode = code,
            isIncoming = false,
            peerBtMac = btAddress ?: router.activePendingPairing?.peerBtMac.orEmpty(),
            peerIpAddress = router.peerMap[responderId]?.ipAddress ?: router.activePendingPairing?.peerIpAddress
        )
        router.setConnectAttemptStage(
            targetKey = responderId,
            stage = ConnectAttemptStage.AUTH_VERIFY,
            detail = "Confirm 6-digit code ${PacketCodec.formatSixDigitCode(code)}",
            targetName = packet.responderDeviceName,
            transportLabel = transport.name
        )
        router.refreshHealthInternal("Confirm 6-digit code ${PacketCodec.formatSixDigitCode(code)} on ${packet.responderDeviceName}")
    }

    fun handleIncomingPairConfirmInternal(
        peerKey: String,
        btAddress: String?,
        transport: TransportType,
        packet: ControlPacket.PairConfirmPacket
    ) {
        val senderId = packet.senderDeviceId.ifBlank { peerKey }
        val matchesActivePending = router.activePendingPairing?.let { pending ->
            pending.sessionId == packet.sessionId &&
                (pending.peerDeviceId.isBlank() || pending.peerDeviceId.equals(senderId, ignoreCase = true))
        } == true
        val matchesOutboundIntent = router.pendingOutboundPairIntents.values.any { intent ->
            intent.sessionId == packet.sessionId &&
                (intent.peerDeviceId.isBlank() || intent.peerDeviceId.equals(senderId, ignoreCase = true))
        }
        val nowMs = System.currentTimeMillis()
        recentlyAcceptedPairSessions.entries.removeIf { nowMs - it.value.second > 60_000L }
        val recentAccepted = recentlyAcceptedPairSessions[packet.sessionId]
        val matchesSimultaneousWinner = packet.accepted &&
            recentAccepted != null &&
            recentAccepted.first.equals(senderId, ignoreCase = true) &&
            senderId > router.localDeviceId
        if (!packet.accepted) {
            if (!matchesActivePending && !matchesOutboundIntent) return
            val pendingIp = router.activePendingPairing?.peerIpAddress
            if (router.peerMap[senderId]?.connectionLifecycleState == ConnectionLifecycleState.VERIFYING) {
                router.peerMap.remove(senderId)
            }
            router.activePendingPairing = null
            removePendingOutboundPairIntent(senderId, btAddress, pendingIp)
            router.pendingQrPeerRecords.remove(senderId)
            clearConnectingPeerIfMatches(senderId, btAddress, pendingIp)
            val declineMsg = "${packet.senderDeviceName} declined the connection"
            router.setConnectAttemptStage(
                targetKey = senderId,
                stage = ConnectAttemptStage.FAILED,
                detail = declineMsg,
                errorReason = declineMsg,
                targetName = packet.senderDeviceName
            )
            router.publishPeersInternal()
            router.refreshHealthInternal(declineMsg)
            return
        }
        val isForgotten = router.isPeerForgotten(senderId, btAddress)
        if (isForgotten || (!matchesActivePending && !matchesOutboundIntent && !matchesSimultaneousWinner)) {
            return
        }
        if (matchesSimultaneousWinner) {
            recentlyAcceptedPairSessions.remove(packet.sessionId)
        }
        val promotedOk = promoteVerifiedPeer(
            peerId = senderId,
            peerName = packet.senderDeviceName,
            peerRole = packet.senderRole,
            transport = transport,
            btMac = btAddress ?: router.activePendingPairing?.peerBtMac,
            ipAddress = router.peerMap[senderId]?.ipAddress ?: router.activePendingPairing?.peerIpAddress,
            sessionAuthToken = packet.sessionAuthToken,
            pairwiseSecretHex = packet.pairwiseSecretHex
        )
        if (!promotedOk) return
        router.activePendingPairing = null
        router.sendPacket(
            ControlPacket.HeartbeatPacket(
                state = router.getLocalPeerSnapshot(),
                sentAtEpochMs = System.currentTimeMillis()
            ),
            targetDeviceId = senderId
        )
        router.publishPeersInternal()
        router.flushPendingWakeCommands(senderId)
        router.refreshHealthInternal("Connected & verified with ${packet.senderDeviceName}")
        router.replayActiveNotificationsToPeer(senderId)
        router.triggerAutoPersonalDataSyncOnConnect(senderId)
    }
}
