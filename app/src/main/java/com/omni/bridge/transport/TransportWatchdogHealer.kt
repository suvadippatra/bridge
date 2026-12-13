package com.omni.bridge.transport

import com.omni.bridge.BackpackAndPowerManager
import com.omni.bridge.BluetoothRfcommTransport
import com.omni.bridge.ControlPacket
import com.omni.bridge.LanDiscoveryAndTcpTransport
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.WifiDirectTransport
import com.omni.bridge.data.ConnectionPriority
import com.omni.bridge.data.BridgeSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Controller dedicated to Heartbeat transmission, Watchdog link healing,
 * exponential backoff retry cycles, and stale peer pruning.
 *
 * Strictly honors Quick Share / single-tap connect rules:
 * - Never auto-connects paired or saved Bluetooth devices when idle.
 * - Only heals an already-established link if it drops mid-session (e.g., Backpack Mode).
 */
class TransportWatchdogHealer(
    private val scope: CoroutineScope,
    private val settingsStore: BridgeSettingsStore,
    private val backpackManager: BackpackAndPowerManager,
    private val bluetoothTransport: BluetoothRfcommTransport,
    private val lanTransport: LanDiscoveryAndTcpTransport,
    private val wifiDirectTransport: WifiDirectTransport,
    private val signalMonitor: HeartbeatAndSignalMonitor,
    private val healthStateReader: () -> TransportHealthState,
    private val healthStateUpdater: (TransportHealthState.() -> TransportHealthState) -> Unit,
    private val snapshotProvider: () -> PeerDeviceState,
    private val reconnectSavedBtPeers: () -> Unit,
    private val pruneStalePeersAction: () -> Unit,
    private val refreshHealthAction: (String?) -> Unit,
    private val txCounterIncrement: () -> Unit,
    private val meshPeersProvider: () -> List<PeerDeviceState> = { emptyList() },
    private val heartbeatIntervalProvider: () -> Long = { HEARTBEAT_INTERVAL_MS },
    private val wifiThrottledProvider: () -> Boolean = { false },
    private val isIdleEcoProvider: () -> Boolean = { false },
    private val dormantStoppedPeersProvider: () -> Set<String> = { emptySet() },
    private val onTransitionToPassiveBleScan: (List<String>) -> Unit = {},
    private val onHealEvent: (title: String, detail: String, isError: Boolean) -> Unit = { _, _, _ -> }
) {
    companion object {
        const val HEARTBEAT_INTERVAL_MS = 5_000L
        val BACKOFF_STEPS_MS = listOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L)
    }

    private var heartbeatJob: Job? = null
    private var watchdogJob: Job? = null

    val isWatchdogActive: Boolean
        get() = watchdogJob?.isActive == true

    fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            var cycleCount = 0L
            while (isActive && healthStateReader().isStarted) {
                val hasTcpPeers = lanTransport.connectedPeerIds().isNotEmpty()
                val hasBtPeers = !healthStateReader().isBluetoothPausedOnHotspot &&
                    bluetoothTransport.connectedControlPeers().isNotEmpty()
                val idleEco = isIdleEcoProvider()
                signalMonitor.isLowPowerIdle = idleEco

                if (hasTcpPeers || hasBtPeers) {
                    val localSnapshot = snapshotProvider()
                    val heartbeat = ControlPacket.HeartbeatPacket(
                        state = localSnapshot,
                        sentAtEpochMs = System.currentTimeMillis(),
                        meshTelemetry = meshPeersProvider()
                    )
                    val ping = if (!idleEco) ControlPacket.ClockPingPong(t1 = System.currentTimeMillis()) else null
                    if (hasTcpPeers) {
                        if (lanTransport.sendPacket(null, heartbeat)) txCounterIncrement()
                        if (ping != null && lanTransport.sendPacket(null, ping)) txCounterIncrement()
                    }
                    if (hasBtPeers) {
                        if (!idleEco && cycleCount % 3L == 0L) {
                            val burstProbe = signalMonitor.createTimedBurstPing()
                            if (bluetoothTransport.sendPacket(null, burstProbe)) txCounterIncrement()
                        }
                        if (bluetoothTransport.sendPacket(null, heartbeat)) txCounterIncrement()
                        if (ping != null && cycleCount % 2L == 0L) {
                            if (bluetoothTransport.sendPacket(null, ping)) txCounterIncrement()
                        }
                    }
                    cycleCount++
                }
                pruneStalePeersAction()
                refreshHealthAction(null)
                delay(heartbeatIntervalProvider())
            }
        }
    }

    fun startWatchdogLoop() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            var backoffIdx = 0
            while (isActive && healthStateReader().isStarted) {
                val isBackpackMode = healthStateReader().isBackpackMode
                val backgroundAutoHealDefault = settingsStore.backgroundAutoReconnectDefault.value &&
                    settingsStore.savedPeers.value.isNotEmpty()
                val hasQueuedCommands = healthStateReader().pendingWakeCommandCount > 0 &&
                    settingsStore.savedPeers.value.isNotEmpty()
                val shouldHealLinks = isBackpackMode || backgroundAutoHealDefault || hasQueuedCommands
                val wifiAllowed = settingsStore.connectionPriority.value != ConnectionPriority.BLUETOOTH_LOW_POWER &&
                    !wifiThrottledProvider()
                val savedList = settingsStore.savedPeers.value
                val connectedBtIds = bluetoothTransport.connectedControlPeers()
                val connectedTcpIds = lanTransport.connectedPeerIds()
                val dormantStopped = dormantStoppedPeersProvider()
                val disconnectedSavedPeers = savedList.filter { record ->
                    !connectedBtIds.contains(record.deviceId) &&
                        !connectedTcpIds.contains(record.deviceId) &&
                        !dormantStopped.contains(record.deviceId) &&
                        !dormantStopped.contains(record.btMac.uppercase())
                }
                val hasDisconnectedBtTarget = disconnectedSavedPeers.any { it.btMac.isNotBlank() }
                val hasDisconnectedIpTarget = disconnectedSavedPeers.any { !it.lastIp.isNullOrBlank() }
                val wifiNeedsHeal = shouldHealLinks && wifiAllowed && (!lanTransport.isRunning || hasDisconnectedIpTarget)
                val btNeedsHeal = shouldHealLinks &&
                    hasDisconnectedBtTarget &&
                    !healthStateReader().isBluetoothPausedOnHotspot &&
                    bluetoothTransport.isBluetoothEnabled()

                if (btNeedsHeal || wifiNeedsHeal) {
                    if (backoffIdx >= BACKOFF_STEPS_MS.size) {
                        val targetMacs = disconnectedSavedPeers.map { it.btMac }.filter { it.isNotBlank() }
                        healthStateUpdater {
                            copy(
                                watchdogBackoffStepSec = 0,
                                isAutoHealing = false,
                                autoHealReason = "",
                                lastWatchdogNote = "Passive BLE wake scan active (backoff capped at 5 steps)"
                            )
                        }
                        onHealEvent("Passive BLE Wake", "Switched to hardware-filtered low-power BLE wake scan", false)
                        onTransitionToPassiveBleScan(targetMacs)
                        break
                    }
                    val delayMs = BACKOFF_STEPS_MS[backoffIdx]
                    val healReason = buildString {
                        append("Waking saved link in ${delayMs / 1000L}s (")
                        val parts = mutableListOf<String>()
                        if (btNeedsHeal) parts.add("BT")
                        if (wifiNeedsHeal) parts.add("Wi-Fi")
                        append(parts.joinToString(" + "))
                        append(")")
                    }
                    healthStateUpdater {
                        copy(
                            watchdogBackoffStepSec = (delayMs / 1000L).toInt(),
                            isAutoHealing = true,
                            autoHealReason = healReason,
                            lastWatchdogNote = "Backoff heal in ${delayMs / 1000L}s (BT=$btNeedsHeal, WiFi=$wifiNeedsHeal)"
                        )
                    }
                    onHealEvent("Auto-Heal scheduled", healReason, false)
                    delay(delayMs)
                    if (!isActive || !healthStateReader().isStarted) break
                    if (btNeedsHeal) {
                        reconnectSavedBtPeers()
                    }
                    if (wifiAllowed && wifiNeedsHeal) {
                        if (!lanTransport.isRunning) {
                            lanTransport.start(healthStateReader().isHubRole, settingsStore.topologyMode.value)
                        }
                        val currentConnectedTcp = lanTransport.connectedPeerIds()
                        settingsStore.savedPeers.value
                            .sortedByDescending { it.isDefault }
                            .forEach { peer ->
                                val savedIp = peer.lastIp
                                if (!savedIp.isNullOrBlank() &&
                                    !currentConnectedTcp.contains(peer.deviceId) &&
                                    !dormantStopped.contains(peer.deviceId)
                                ) {
                                    lanTransport.connectToHost(
                                        host = savedIp,
                                        port = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                                        expectedPeerId = peer.deviceId
                                    )
                                }
                            }
                    }
                    backoffIdx++
                } else {
                    if (backoffIdx != 0 || healthStateReader().isAutoHealing) {
                        backoffIdx = 0
                        healthStateUpdater {
                            copy(
                                watchdogBackoffStepSec = 0,
                                isAutoHealing = false,
                                autoHealReason = "",
                                lastWatchdogNote = "Links healthy"
                            )
                        }
                        onHealEvent("Auto-Heal complete", "Saved device link restored cleanly", false)
                    }
                    delay(maxOf(HEARTBEAT_INTERVAL_MS, heartbeatIntervalProvider()))
                }
            }
        }
    }

    fun triggerSelfHealNow(reason: String) {
        scope.launch {
            healthStateUpdater { copy(isAutoHealing = true, autoHealReason = reason) }
            if (settingsStore.connectionPriority.value != ConnectionPriority.BLUETOOTH_LOW_POWER && !lanTransport.isRunning) {
                lanTransport.start(healthStateReader().isHubRole, settingsStore.topologyMode.value)
            }
            refreshHealthAction("Self-healed: $reason")
            onHealEvent("Auto-Heal triggered", reason, false)
        }
    }

    fun scheduleBackoffHeal(reason: String) {
        healthStateUpdater { copy(isAutoHealing = true, autoHealReason = reason) }
        refreshHealthAction(reason)
        onHealEvent("Link drop detected", reason, false)
        if (watchdogJob?.isActive != true && healthStateReader().isStarted) {
            startWatchdogLoop()
        }
    }

    fun cancelAll() {
        heartbeatJob?.cancel()
        watchdogJob?.cancel()
        heartbeatJob = null
        watchdogJob = null
    }
}
