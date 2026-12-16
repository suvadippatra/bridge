package com.omni.bridge.transport

import com.omni.bridge.ControlPacket
import com.omni.bridge.LanDiscoveryAndTcpTransport
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportType
import com.omni.bridge.WifiDirectQrPairingManager
import com.omni.bridge.WifiDirectTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates radio escalation and bidirectional transport switching between Bluetooth RFCOMM,
 * Same-Wi-Fi LAN TCP, and autonomous Wi-Fi Direct P2P groups for [TransportRouter].
 */
internal class TransportRadioEscalationHelper(
    private val router: TransportRouter
) {

    fun escalateToWifiDirect() {
        router.scope.launch(Dispatchers.IO) {
            if (!router.lanTransport.isRunning) router.lanTransport.start(router._health.value.isHubRole)
            router.ensureFileServerStarted()
            router.internetProxyServer.start()
            router.wifiDirectTransport.start()
            val connectedBtPeers = router.bluetoothTransport.connectedControlPeers()
            if (connectedBtPeers.isNotEmpty()) {
                autoBootstrapWifiDirectOverBt(connectedBtPeers.first())
            } else if (router._health.value.isHubRole) {
                router.wifiDirectTransport.createGroupOnDemand()
            } else {
                router.wifiDirectTransport.discoverPeers()
            }
            router.refreshHealthInternal("Escalating link to Wi-Fi Direct P2P...")
        }
    }

    fun isSameIpv4Subnet(ipA: String?, ipB: String?): Boolean {
        val a = ipA?.trim().orEmpty()
        val b = ipB?.trim().orEmpty()
        if (a.isBlank() || b.isBlank()) return false
        if (a.startsWith("127.") || b.startsWith("127.")) return false
        val partsA = a.split(".")
        val partsB = b.split(".")
        if (partsA.size != 4 || partsB.size != 4) return false
        return partsA[0] == partsB[0] && partsA[1] == partsB[1] && partsA[2] == partsB[2]
    }

    fun switchPeerToWifi(
        peerId: String? = null,
        preferWifiDirect: Boolean = false,
        reason: String = "manual"
    ): Boolean {
        val resolvedPeerId = peerId?.takeIf { it.isNotBlank() }
            ?: router.peerMap.keys.firstOrNull()
            ?: router.settingsStore.resolvePrimarySavedPeer()?.deviceId
            ?: return false

        router.manualBluetoothPinnedPeers.remove(resolvedPeerId)
        val existingPeer = router.peerMap[resolvedPeerId]
        if (existingPeer != null &&
            !existingPeer.ipAddress.isNullOrBlank() &&
            router.lanTransport.hasPeer(resolvedPeerId) &&
            (!preferWifiDirect || existingPeer.activeTransport == TransportType.WIFI_DIRECT)
        ) {
            router.refreshHealthInternal("Wi-Fi link already active (${existingPeer.ipAddress})")
            return true
        }

        if (!router.lanTransport.isRunning) {
            router.lanTransport.start(router._health.value.isHubRole, router.settingsStore.topologyMode.value)
        }
        router.ensureFileServerStarted()
        router.internetProxyServer.start()
        router.wifiDirectTransport.start()
        router.lanTransport.broadcastDiscoveryBeaconOnce()

        val localLanIp = router.lanTransport.getPrimaryLocalIpv4().orEmpty()
        val discoveredLan = router.lanTransport.discoveredLanPeers.value.firstOrNull { it.deviceId == resolvedPeerId }
        val savedPeer = router.settingsStore.getSavedPeer(resolvedPeerId)
        val sameSubnetSavedIp = savedPeer?.lastIp?.takeIf { isSameIpv4Subnet(localLanIp, it) }
        val targetLanIp = if (!preferWifiDirect) discoveredLan?.host ?: sameSubnetSavedIp else null
        val targetLanPort = discoveredLan?.tcpPort ?: LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT

        val targetTransport = if (preferWifiDirect || targetLanIp.isNullOrBlank()) {
            TransportType.WIFI_DIRECT
        } else {
            TransportType.LAN_MDNS
        }

        val switchCmd = ControlPacket.TransportSwitchCommand(
            requesterDeviceId = router.localDeviceId,
            requesterDeviceName = router.localDeviceName,
            targetTransport = targetTransport,
            requesterLanIp = localLanIp,
            requesterTcpPort = router.lanTransport.getBoundTcpPort(),
            requesterHttpPort = router.fileAndStreamServer.getListeningPort(),
            preferWifiDirect = preferWifiDirect,
            reason = reason
        )
        router.sendPacket(switchCmd, targetDeviceId = resolvedPeerId, preferLowPowerBt = true)

        if (!preferWifiDirect && !targetLanIp.isNullOrBlank()) {
            router.refreshHealthInternal("Switching ${existingPeer?.deviceName ?: resolvedPeerId} to Same Wi-Fi ($targetLanIp)...")
            router.lanTransport.connectToHost(
                host = targetLanIp,
                port = targetLanPort,
                expectedPeerId = resolvedPeerId
            )
            router.scope.launch(Dispatchers.IO) {
                delay(2_500L)
                val peerNow = router.peerMap[resolvedPeerId]
                val hasWifiNow = router.lanTransport.hasPeer(resolvedPeerId) || !peerNow?.ipAddress.isNullOrBlank()
                if (!hasWifiNow && !router.manualBluetoothPinnedPeers.containsKey(resolvedPeerId)) {
                    val p2pCmd = switchCmd.copy(
                        targetTransport = TransportType.WIFI_DIRECT,
                        preferWifiDirect = true,
                        reason = "${reason}_lan_fallback"
                    )
                    router.sendPacket(p2pCmd, targetDeviceId = resolvedPeerId, preferLowPowerBt = true)
                    autoBootstrapWifiDirectOverBt(resolvedPeerId)
                }
            }
            return true
        }

        router.refreshHealthInternal("Switching ${existingPeer?.deviceName ?: resolvedPeerId} to Wi-Fi Direct...")
        autoBootstrapWifiDirectOverBt(resolvedPeerId)
        return true
    }

    fun switchPeerToBluetooth(
        peerId: String? = null,
        reason: String = "manual"
    ): Boolean {
        val resolvedPeerId = peerId?.takeIf { it.isNotBlank() }
            ?: router.peerMap.keys.firstOrNull()
            ?: router.settingsStore.resolvePrimarySavedPeer()?.deviceId
            ?: return false

        router.manualBluetoothPinnedPeers[resolvedPeerId] = System.currentTimeMillis()
        val switchCmd = ControlPacket.TransportSwitchCommand(
            requesterDeviceId = router.localDeviceId,
            requesterDeviceName = router.localDeviceName,
            targetTransport = TransportType.BLUETOOTH_RFCOMM,
            reason = reason
        )
        router.sendPacket(switchCmd, targetDeviceId = resolvedPeerId, preferLowPowerBt = false)

        router.scope.launch(Dispatchers.IO) {
            if (!router.bluetoothTransport.isRunning) {
                router.bluetoothTransport.start()
            }
            val savedMac = router.settingsStore.getSavedPeer(resolvedPeerId)?.btMac
                ?: router.bluetoothTransport.getPeerMacAddress(resolvedPeerId)
            if (!router.bluetoothTransport.hasPeer(resolvedPeerId) && !savedMac.isNullOrBlank()) {
                router.bluetoothTransport.connectToDevice(savedMac)
                var waitedMs = 0L
                while (waitedMs < 5_000L && !router.bluetoothTransport.hasPeer(resolvedPeerId)) {
                    delay(250L)
                    waitedMs += 250L
                }
            }

            if (router.bluetoothTransport.hasPeer(resolvedPeerId) || !savedMac.isNullOrBlank()) {
                router.lanTransport.disconnectPeer(resolvedPeerId)
                val otherWifiDirectPeers = router.peerMap.values.any {
                    it.deviceId != resolvedPeerId && it.activeTransport == TransportType.WIFI_DIRECT
                }
                if (!otherWifiDirectPeers && !router.radioLeaseManager.hasActiveWifiDataLease()) {
                    router.qrPairingManager.releaseClientWifiDirectCallback()
                    router.wifiDirectTransport.stopPeerDiscovery()
                    router.lanTransport.pauseIdleDiscovery()
                }
                router.peerMap[resolvedPeerId]?.let { existing ->
                    router.peerMap[resolvedPeerId] = existing.copy(
                        activeTransport = TransportType.BLUETOOTH_RFCOMM,
                        ipAddress = null,
                        lastSeenEpochMs = System.currentTimeMillis()
                    )
                    router.publishPeersInternal()
                }
                router.refreshHealthInternal("Switched ${router.peerMap[resolvedPeerId]?.deviceName ?: resolvedPeerId} to Bluetooth")
            } else {
                router.refreshHealthInternal("Pair Bluetooth first to switch ${router.peerMap[resolvedPeerId]?.deviceName ?: resolvedPeerId} to Bluetooth")
            }
        }
        return true
    }

    fun handleIncomingTransportSwitchCommand(
        peerKey: String,
        btAddress: String?,
        cmd: ControlPacket.TransportSwitchCommand
    ) {
        val canonicalId = cmd.requesterDeviceId.ifBlank { peerKey }
        if (canonicalId.isBlank()) return

        when (cmd.targetTransport) {
            TransportType.BLUETOOTH_RFCOMM, TransportType.BLE_GATT -> {
                router.manualBluetoothPinnedPeers[canonicalId] = System.currentTimeMillis()
                router.scope.launch(Dispatchers.IO) {
                    if (!router.bluetoothTransport.isRunning) router.bluetoothTransport.start()
                    val mac = btAddress?.takeIf { it.isNotBlank() }
                        ?: router.settingsStore.getSavedPeer(canonicalId)?.btMac
                        ?: router.bluetoothTransport.getPeerMacAddress(canonicalId)
                    if (!router.bluetoothTransport.hasPeer(canonicalId) && !mac.isNullOrBlank()) {
                        router.bluetoothTransport.connectToDevice(mac)
                        var waitedMs = 0L
                        while (waitedMs < 4_500L && !router.bluetoothTransport.hasPeer(canonicalId)) {
                            delay(250L)
                            waitedMs += 250L
                        }
                    }
                    if (router.bluetoothTransport.hasPeer(canonicalId)) {
                        router.lanTransport.disconnectPeer(canonicalId)
                        router.peerMap[canonicalId]?.let { existing ->
                            router.peerMap[canonicalId] = existing.copy(
                                activeTransport = TransportType.BLUETOOTH_RFCOMM,
                                ipAddress = null,
                                lastSeenEpochMs = System.currentTimeMillis()
                            )
                            router.publishPeersInternal()
                        }
                        router.refreshHealthInternal("${cmd.requesterDeviceName.ifBlank { canonicalId }} switched link to Bluetooth")
                    }
                }
            }

            TransportType.LAN_MDNS, TransportType.WIFI_DIRECT, TransportType.HOTSPOT_AP -> {
                router.manualBluetoothPinnedPeers.remove(canonicalId)
                if (!router.lanTransport.isRunning) {
                    router.lanTransport.start(router._health.value.isHubRole, router.settingsStore.topologyMode.value)
                }
                router.ensureFileServerStarted()
                router.internetProxyServer.start()
                router.wifiDirectTransport.start()

                val localLanIp = router.lanTransport.getPrimaryLocalIpv4().orEmpty()
                val sameSubnet = !cmd.preferWifiDirect &&
                    cmd.requesterLanIp.isNotBlank() &&
                    isSameIpv4Subnet(localLanIp, cmd.requesterLanIp)

                if (sameSubnet) {
                    router.refreshHealthInternal("Same Wi-Fi switch requested by ${cmd.requesterDeviceName.ifBlank { canonicalId }} (${cmd.requesterLanIp})")
                    router.lanTransport.connectToHost(
                        host = cmd.requesterLanIp,
                        port = cmd.requesterTcpPort.takeIf { it > 0 } ?: LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                        expectedPeerId = canonicalId
                    )
                    return
                }

                router.refreshHealthInternal("Wi-Fi Direct switch requested by ${cmd.requesterDeviceName.ifBlank { canonicalId }}...")
                autoBootstrapWifiDirectOverBt(canonicalId, remoteRequestedSwitch = true)
            }

            else -> Unit
        }
    }

    fun autoBootstrapWifiDirectOverBt(
        peerId: String,
        remoteRequestedSwitch: Boolean = false
    ) {
        if (peerId.isBlank()) return
        val existingPeer = router.peerMap[peerId]
        if (existingPeer != null && !existingPeer.ipAddress.isNullOrBlank() && router.lanTransport.hasPeer(peerId)) {
            return
        }
        if (!router.lanTransport.isRunning) {
            router.lanTransport.start(router._health.value.isHubRole, router.settingsStore.topologyMode.value)
        }
        router.ensureFileServerStarted()
        router.internetProxyServer.start()
        router.wifiDirectTransport.start()

        val shouldBeGroupOwner = when {
            router._health.value.isHubRole && existingPeer?.topologyMode == TopologyMode.RECEIVER -> true
            !router._health.value.isHubRole && existingPeer?.topologyMode == TopologyMode.HOST -> false
            else -> router.localDeviceId >= peerId
        }

        if (shouldBeGroupOwner) {
            router.wifiDirectTransport.createGroupWithCredentials(
                onFailed = {
                    router.refreshHealthInternal("Wi-Fi Direct group creation unavailable — check Wi-Fi is enabled")
                }
            ) { ssid, passphrase, ownerIp ->
                val token = router.qrPairingManager.getOrCreateSessionAuthToken()
                val credPacket = ControlPacket.P2pGroupCredentialPacket(
                    hostDeviceId = router.localDeviceId,
                    hostDeviceName = router.localDeviceName,
                    ssid = ssid,
                    passphrase = passphrase,
                    groupOwnerIp = ownerIp.ifBlank { WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP },
                    controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                    httpPort = router.fileAndStreamServer.getListeningPort(),
                    sessionAuthToken = token
                )
                router.sendPacket(credPacket, targetDeviceId = peerId, preferLowPowerBt = true)
                router.refreshHealthInternal("Sent Wi-Fi Direct P2P credentials ($ssid) over Bluetooth")
            }
        } else {
            router.wifiDirectTransport.discoverPeers()
            val fallbackDelayMs = if (remoteRequestedSwitch) 2_200L else 3_000L
            router.scope.launch {
                delay(fallbackDelayMs)
                val peerNow = router.peerMap[peerId]
                val hasTcpLink = router.lanTransport.hasPeer(peerId) ||
                    (!peerNow?.ipAddress.isNullOrBlank() && router._health.value.tcpConnectedCount > 0)
                if (!hasTcpLink &&
                    router.bluetoothTransport.hasPeer(peerId) &&
                    !router.manualBluetoothPinnedPeers.containsKey(peerId)
                ) {
                    router.wifiDirectTransport.createGroupWithCredentials { ssid, passphrase, ownerIp ->
                        val token = router.qrPairingManager.getOrCreateSessionAuthToken()
                        val credPacket = ControlPacket.P2pGroupCredentialPacket(
                            hostDeviceId = router.localDeviceId,
                            hostDeviceName = router.localDeviceName,
                            ssid = ssid,
                            passphrase = passphrase,
                            groupOwnerIp = ownerIp.ifBlank { WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP },
                            controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                            httpPort = router.fileAndStreamServer.getListeningPort(),
                            sessionAuthToken = token
                        )
                        router.sendPacket(credPacket, targetDeviceId = peerId, preferLowPowerBt = true)
                        router.refreshHealthInternal("Fallback: Sent Wi-Fi Direct P2P credentials ($ssid) over Bluetooth")
                    }
                }
            }
        }
    }

    fun handleIncomingP2pGroupCredential(
        peerKey: String,
        btAddress: String?,
        packet: ControlPacket.P2pGroupCredentialPacket
    ) {
        val canonicalId = packet.hostDeviceId.ifBlank { peerKey }
        if (packet.ssid.isBlank() || packet.passphrase.isBlank()) return
        router.manualBluetoothPinnedPeers.remove(canonicalId)
        if (!router.lanTransport.isRunning) {
            router.lanTransport.start(router._health.value.isHubRole, router.settingsStore.topologyMode.value)
        }
        router.ensureFileServerStarted()
        router.internetProxyServer.start()

        val qrCompatPayload = ControlPacket.QrPairingPayload(
            deviceId = canonicalId,
            deviceName = packet.hostDeviceName.ifBlank { router.peerMap[canonicalId]?.deviceName ?: canonicalId },
            wifiDirectSsid = packet.ssid,
            wifiDirectPassphrase = packet.passphrase,
            groupOwnerIp = packet.groupOwnerIp.ifBlank { WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP },
            controlPort = if (packet.controlPort > 0) packet.controlPort else LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
            sessionAuthToken = packet.sessionAuthToken
        )

        router.qrPairingManager.joinScannedWifiDirectGroup(
            payload = qrCompatPayload,
            onGroupJoined = { ownerIp, port ->
                router.lanTransport.connectToHost(host = ownerIp, port = port, expectedPeerId = canonicalId)
                router.packetCoordinator.upsertDiscoveredPeer(
                    peerId = canonicalId,
                    host = ownerIp,
                    tcpPort = port,
                    transport = TransportType.WIFI_DIRECT
                )
                router.refreshHealthInternal("Auto-elevated Bluetooth to Wi-Fi Direct P2P ($ownerIp)")
            },
            onFailed = { reason ->
                router.refreshHealthInternal("Wi-Fi Direct join failed: $reason")
            }
        )
    }

    fun initiateStandaloneWifiDirectConnect(): Boolean {
        router.startWifiDiscoveryScan()
        val discoveredP2p = router.wifiDirectTransport.discoveredPeers.value
        if (discoveredP2p.isNotEmpty()) {
            val firstPeer = discoveredP2p.first()
            val intent = if (router._health.value.isHubRole) {
                WifiDirectTransport.HUB_GROUP_OWNER_INTENT
            } else {
                WifiDirectTransport.COMPANION_GROUP_OWNER_INTENT
            }
            router.wifiDirectTransport.connectToWifiP2pPeer(firstPeer.deviceAddress, intent)
            router.refreshHealthInternal("Connecting standalone Wi-Fi Direct to ${firstPeer.deviceName}...")
        } else {
            router.wifiDirectTransport.createGroupWithCredentials { ssid, passphrase, ownerIp ->
                val token = router.qrPairingManager.getOrCreateSessionAuthToken()
                val credPacket = ControlPacket.P2pGroupCredentialPacket(
                    hostDeviceId = router.localDeviceId,
                    hostDeviceName = router.localDeviceName,
                    ssid = ssid,
                    passphrase = passphrase,
                    groupOwnerIp = ownerIp.ifBlank { WifiDirectQrPairingManager.DEFAULT_GROUP_OWNER_IP },
                    controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                    httpPort = router.fileAndStreamServer.getListeningPort(),
                    sessionAuthToken = token
                )
                router.bluetoothTransport.connectedControlPeers().forEach { btPeer ->
                    router.sendPacket(credPacket, targetDeviceId = btPeer, preferLowPowerBt = true)
                }
                router.refreshHealthInternal("Standalone Wi-Fi Direct Group ready ($ssid @ $ownerIp)")
            }
        }
        return true
    }
}
