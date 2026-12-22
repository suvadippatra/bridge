package com.omni.bridge.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.omni.bridge.ControlPacket
import com.omni.bridge.HotspotBand
import com.omni.bridge.HotspotWakeController
import com.omni.bridge.LanDiscoveryAndTcpTransport
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportType
import com.omni.bridge.network.BluetoothPanController
import com.omni.bridge.network.InternetShareProxyServer
import com.omni.bridge.network.TetheringAutoOffWatchdog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

enum class SingleRadioLadderStep {
    SAME_ROUTER_LAN,
    WIFI_DIRECT_OR_NAN,
    TEMPORARY_BURST_HOTSPOT,
    BLUETOOTH_RFCOMM
}

/**
 * Coordinator managing Hotspot wake escalation, Single-Radio Swap Ladder,
 * Bluetooth PAN fallback, TetheringAutoOffWatchdog (3m idle / PEER_SERVICE_STOPPED),
 * and TCP link establishment over active local Wi-Fi Hotspots.
 */
class HotspotConnectionCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val hotspotWakeController: HotspotWakeController,
    private val lanTransport: LanDiscoveryAndTcpTransport,
    private val internetProxyServer: InternetShareProxyServer,
    private val ensureFileServerStartedAction: () -> Unit,
    private val requestRemoteHotspotOverBtAction: (targetPeerKey: String?, enableHotspot: Boolean, preferredBand: HotspotBand) -> Boolean,
    private val healthStateReader: () -> TransportHealthState,
    private val healthStateUpdater: (TransportHealthState.() -> TransportHealthState) -> Unit,
    private val packetCoordinatorProvider: () -> TransportPacketCoordinator,
    private val sendPacketAction: (ControlPacket, String?, Boolean) -> Boolean,
    private val refreshHealthAction: (String?) -> Unit,
    private val hasActivePeersProvider: () -> Boolean = { false }
) {
    private val wifiManager: WifiManager? =
        context.applicationContext.getSystemService(WifiManager::class.java)

    val bluetoothPanController: BluetoothPanController = BluetoothPanController(context)

    val tetheringAutoOffWatchdog: TetheringAutoOffWatchdog = TetheringAutoOffWatchdog(
        idleTimeoutMs = TETHERING_AUTO_OFF_IDLE_MS,
        onAutoOff = { reason -> stopAllTethering(reason) }
    )

    @Volatile
    private var savedWifiStaEnabledForBurst: Boolean? = null

    @Volatile
    private var savedWifiStaNetworkIdForBurst: Int = -1

    private val isEscalatingHotspot = AtomicBoolean(false)

    fun escalateToSystemHotspot(
        preferredBand: HotspotBand = HotspotBand.BAND_5GHZ,
        targetPeerKey: String? = null,
        requireClientJoin: Boolean = false,
        onClientJoined: (() -> Unit)? = null
    ) {
        if (!isEscalatingHotspot.compareAndSet(false, true)) {
            refreshHealthAction("Hotspot request already in progress...")
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                refreshHealthAction("Activating Remote Hotspot & Internet Sharing Proxy...")
                if (!lanTransport.isRunning) lanTransport.start(healthStateReader().isHubRole)
                ensureFileServerStartedAction()
                // Ensure InternetShareProxyServer (45458 / 45460 relay) is active as fallback when system tethering is restricted
                internetProxyServer.start()

                if (!isStaApConcurrencySupported()) {
                    saveWifiStaStateBeforeBurst()
                }

                val isHub = healthStateReader().isHubRole
                val staApConcurrent = isStaApConcurrencySupported()
                if (!targetPeerKey.isNullOrBlank()) {
                    val sent = requestRemoteHotspotOverBtAction(targetPeerKey, true, preferredBand)
                    com.omni.bridge.diagnostics.BugReportRecorder.record(
                        level = if (sent) com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND else com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                        category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                        feature = "HotspotConnectionCoordinator",
                        summary = "Remote hotspot wake requested for peer",
                        detail = "hub=$isHub band=${preferredBand.label} staAp=$staApConcurrent btSent=$sent proxy=${internetProxyServer.isRunning}"
                    )
                    val localIp = lanTransport.getPrimaryLocalIpv4() ?: "192.168.43.1"
                    sendPacketAction(
                        ControlPacket.HotspotStatusPacket(
                            isActive = true,
                            ssid = hotspotWakeController.state.value.ssid,
                            internetSharedNatively = hotspotWakeController.state.value.isSystemTetheredHotspot,
                            isProxyRunning = internetProxyServer.isRunning,
                            proxyPort = internetProxyServer.listenPort,
                            hostIp = localIp,
                            statusMessage = if (sent) {
                                "Remote Hotspot & Internet Proxy (:${internetProxyServer.listenPort}) active"
                            } else {
                                "Internet Proxy (:${internetProxyServer.listenPort}) active"
                            }
                        ),
                        targetPeerKey,
                        false
                    )
                    if (!sent && isHub) {
                        hotspotWakeController.startSystemTetheredHotspot(preferredBand)
                        onClientJoined?.invoke()
                    }
                } else if (isHub) {
                    com.omni.bridge.diagnostics.BugReportRecorder.record(
                        level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                        category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                        feature = "HotspotConnectionCoordinator",
                        summary = "Hub activating system/local hotspot",
                        detail = "band=${preferredBand.label} staAp=$staApConcurrent"
                    )
                    hotspotWakeController.startSystemTetheredHotspot(preferredBand)
                    if (!requireClientJoin) {
                        onClientJoined?.invoke()
                    }
                } else {
                    val sent = requestRemoteHotspotOverBtAction(null, true, preferredBand)
                    com.omni.bridge.diagnostics.BugReportRecorder.record(
                        level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                        category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                        feature = "HotspotConnectionCoordinator",
                        summary = "Receiver broadcast hotspot wake request",
                        detail = "band=${preferredBand.label} staAp=$staApConcurrent btSent=$sent"
                    )
                    if (!sent) {
                        sendPacketAction(
                            ControlPacket.HotspotWakeCommand(enableHotspot = true, preferredBand = preferredBand),
                            null,
                            true
                        )
                    }
                }

                resetTetheringAutoOffWatchdog()
            } finally {
                isEscalatingHotspot.set(false)
            }
        }
    }

    /**
     * Checks whether the device hardware supports simultaneous Wi-Fi STA + AP (hotspot) concurrency.
     */
    fun isStaApConcurrencySupported(): Boolean {
        val wm = wifiManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.isStaApConcurrencySupported }.getOrDefault(false)
        } else {
            false
        }
    }

    /**
     * Single-Radio Swap Ladder:
     * Same-router LAN -> Wi-Fi Direct / NAN -> Temporary Burst Hotspot (save & restore STA) -> BT RFCOMM.
     */
    fun resolveSingleRadioSwapLadder(
        hasSameRouterLan: Boolean,
        hasWifiDirectOrNan: Boolean,
        hasBluetoothRfcomm: Boolean
    ): List<SingleRadioLadderStep> = buildList {
        if (hasSameRouterLan) add(SingleRadioLadderStep.SAME_ROUTER_LAN)
        if (hasWifiDirectOrNan) add(SingleRadioLadderStep.WIFI_DIRECT_OR_NAN)
        add(SingleRadioLadderStep.TEMPORARY_BURST_HOTSPOT)
        if (hasBluetoothRfcomm) add(SingleRadioLadderStep.BLUETOOTH_RFCOMM)
    }

    @Suppress("DEPRECATION")
    private fun saveWifiStaStateBeforeBurst() {
        val wm = wifiManager ?: return
        runCatching {
            if (savedWifiStaEnabledForBurst == null) {
                savedWifiStaEnabledForBurst = wm.isWifiEnabled
                savedWifiStaNetworkIdForBurst = wm.connectionInfo?.networkId ?: -1
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreWifiStaAfterBurst() {
        val wasEnabled = savedWifiStaEnabledForBurst ?: return
        val netId = savedWifiStaNetworkIdForBurst
        savedWifiStaEnabledForBurst = null
        savedWifiStaNetworkIdForBurst = -1
        if (!wasEnabled) return
        val wm = wifiManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !wm.isWifiEnabled) {
                wm.isWifiEnabled = true
            }
            if (netId != -1) {
                wm.enableNetwork(netId, true)
            }
            wm.reconnect()
        }
    }

    /**
     * Coordinates TetheringAutoOffWatchdog: stops Host/Receiver tethering after 3 minutes of idle.
     */
    fun resetTetheringAutoOffWatchdog() {
        if (!tetheringAutoOffWatchdog.isRunning) {
            tetheringAutoOffWatchdog.start()
        } else {
            tetheringAutoOffWatchdog.recordActivity()
        }
    }

    fun onPeerServiceStopped(peerId: String?) {
        if (!hasActivePeersProvider() && lanTransport.connectedPeerIds().isEmpty()) {
            if (tetheringAutoOffWatchdog.isRunning) {
                tetheringAutoOffWatchdog.triggerNow("PEER_SERVICE_STOPPED (${peerId ?: "remote"})")
            } else {
                stopAllTethering("PEER_SERVICE_STOPPED (${peerId ?: "remote"})")
            }
        }
    }

    fun stopAllTethering(reason: String) {
        tetheringAutoOffWatchdog.stop()
        hotspotWakeController.stopLocalHotspot()
        hotspotWakeController.disconnectRemoteHotspot()
        if (bluetoothPanController.isTetheringEnabled.value) {
            bluetoothPanController.setBluetoothTethering(false)
        }
        restoreWifiStaAfterBurst()
        refreshHealthAction("Hotspot tethering stopped ($reason)")
    }

    /**
     * Coordinates [BluetoothPanController] fallback (profile ID 5) when Wi-Fi transports are unavailable.
     */
    @SuppressLint("MissingPermission")
    fun tryBluetoothPanFallback(peerBtMac: String?): Boolean {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        if (!adapter.isEnabled) return false

        bluetoothPanController.ensureProxy()
        scope.launch {
            val proxy = bluetoothPanController.awaitProxy() ?: return@launch
            if (peerBtMac.isNullOrBlank()) {
                val enabled = bluetoothPanController.setBluetoothTetheringAsync(true)
                if (enabled) {
                    resetTetheringAutoOffWatchdog()
                    refreshHealthAction("Bluetooth PAN tethering enabled (fallback)")
                }
            } else {
                val device = runCatching { adapter.getRemoteDevice(peerBtMac) }.getOrNull()
                if (device != null && bluetoothPanController.connect(device)) {
                    resetTetheringAutoOffWatchdog()
                    refreshHealthAction("Bluetooth PAN connected to $peerBtMac (fallback)")
                }
            }
            @Suppress("UNUSED_VARIABLE")
            val unusedProxy = proxy
        }
        return true
    }

    fun setBluetoothEnabledWhileOnHotspot(enabled: Boolean, peerId: String? = null) {
        healthStateUpdater { copy(isBluetoothPausedOnHotspot = !enabled) }
        val cmd = ControlPacket.HotspotWakeCommand(enableHotspot = true)
        sendPacketAction(cmd, peerId, true)
    }

    fun requestHotspotPasswordFromHost(targetPeerId: String? = null): Boolean {
        val req = ControlPacket.HotspotPasswordRequestPacket(requesterDeviceId = healthStateReader().localDeviceId)
        return sendPacketAction(req, targetPeerId, true)
    }

    fun joinHostHotspotAndConnectTcp(
        ssid: String,
        passphrase: String,
        targetIp: String?,
        preferredBand: HotspotBand,
        expectedPeerId: String?
    ) {
        if (!isStaApConcurrencySupported()) {
            saveWifiStaStateBeforeBurst()
        }
        hotspotWakeController.joinRemoteHotspot(ssid, passphrase, targetIp, preferredBand) { boundTargetIp ->
            if (boundTargetIp != null) {
                connectTcpOverJoinedHotspot(boundTargetIp, targetIp, ssid, preferredBand, expectedPeerId)
                resetTetheringAutoOffWatchdog()
            } else {
                restoreWifiStaAfterBurst()
                refreshHealthAction("Hotspot join failed/timed out for $ssid")
            }
        }
    }

    fun connectTcpOverJoinedHotspot(
        boundTargetIp: String?,
        fallbackTargetIp: String?,
        ssid: String,
        preferredBand: HotspotBand,
        expectedPeerId: String?
    ) {
        scope.launch(Dispatchers.IO) {
            val host = boundTargetIp?.takeIf { it.isNotBlank() }
                ?: fallbackTargetIp?.takeIf { it.isNotBlank() }
                ?: "192.168.43.1"
            val isHub = healthStateReader().isHubRole
            val role = if (isHub) TopologyMode.HOST else TopologyMode.RECEIVER
            if (!lanTransport.isRunning) lanTransport.start(isHub, role)
            lanTransport.connectToHost(
                host = host,
                port = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                expectedPeerId = expectedPeerId
            )
            if (expectedPeerId != null) {
                packetCoordinatorProvider().upsertDiscoveredPeer(
                    expectedPeerId,
                    host,
                    LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                    TransportType.HOTSPOT_AP
                )
            }
            refreshHealthAction("Auto-joined hotspot $ssid (${preferredBand.label}) -> $host")
        }
    }

    companion object {
        const val TETHERING_AUTO_OFF_IDLE_MS = 3 * 60 * 1000L
    }
}
