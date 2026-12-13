package com.omni.bridge.transport

import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.HotspotWakeState
import com.omni.bridge.PendingPairingSession
import com.omni.bridge.WifiDirectStatus

/**
 * Health telemetry state describing all active mesh link statuses, socket counts,
 * packet throughput, 3-state connection lifecycle (`Searching` / `Verifying` / `Connected`),
 * and watchdog auto-heal notes.
 */
data class TransportHealthState(
    val isStarted: Boolean = false,
    val isHubRole: Boolean = true,
    val isBackpackMode: Boolean = false,
    val localDeviceId: String = "",
    val localIpv4: String? = null,
    val isBluetoothEnabled: Boolean = false,
    val isBluetoothPausedOnHotspot: Boolean = false,
    val bluetoothConnectedCount: Int = 0,
    val tcpConnectedCount: Int = 0,
    val txPacketCount: Long = 0L,
    val rxPacketCount: Long = 0L,
    val wifiDirectStatus: WifiDirectStatus = WifiDirectStatus(),
    val hotspotWakeState: HotspotWakeState = HotspotWakeState(),
    val watchdogBackoffStepSec: Int = 0,
    val lastWatchdogNote: String = "Idle",
    val powerTier: PowerTierState = PowerTierState.ACTIVE,
    val heartbeatIntervalMs: Long = 5_000L,
    val powerStatusNote: String = "Active (Peak Performance)",
    val connectionLifecycleState: ConnectionLifecycleState = ConnectionLifecycleState.IDLE,
    val pendingPairingSession: PendingPairingSession? = null,
    val isAutoHealing: Boolean = false,
    val pendingWakeCommandCount: Int = 0,
    val autoHealReason: String = ""
)

/**
 * Physical or logical transport method currently carrying or available for Bridge traffic.
 */
enum class ConnectionMethod {
    BLUETOOTH,
    WIFI_DIRECT,
    LAN_WIFI,
    HOTSPOT,
    USB,
    NONE
}

/**
 * Current link utilization tier derived from real measured throughput relative to transport capacity.
 */
enum class LinkLoadLevel {
    IDLE,
    NORMAL,
    HIGH,
    SATURATED
}

/**
 * 1Hz real-time snapshot of the active connection method, available fallback methods,
 * measured throughput, latency/jitter, packet drops, and auto-escalation metadata.
 */
data class ConnectionMethodMonitorState(
    val activeMethod: ConnectionMethod = ConnectionMethod.NONE,
    val availableMethods: Set<ConnectionMethod> = emptySet(),
    val linkQualityPct: Int = 0,
    val loadLevel: LinkLoadLevel = LinkLoadLevel.IDLE,
    val realTxKbps: Float = 0f,
    val realRxKbps: Float = 0f,
    val rttMs: Int = 0,
    val jitterMs: Int = 0,
    val packetDropCount: Int = 0,
    val autoEscalationReason: String? = null,
    val escalatedAtMs: Long? = null
)

