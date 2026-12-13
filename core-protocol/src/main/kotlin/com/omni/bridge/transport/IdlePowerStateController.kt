package com.omni.bridge.transport

import com.omni.bridge.AlertCategory
import com.omni.bridge.AlertSeverity
import com.omni.bridge.ControlPacket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PowerTierState(val label: String) {
    ACTIVE("Active"),
    STANDBY("Standby"),
    DEEP_DORMANT("Connected (Eco)"),
    ULTRA_LOW_BATTERY("Ultra Low Battery (<10%)")
}

data class IdlePowerSnapshot(
    val tier: PowerTierState = PowerTierState.ACTIVE,
    val heartbeatIntervalMs: Long = IdlePowerStateController.ACTIVE_HEARTBEAT_MS,
    val isWifiRadioThrottled: Boolean = false,
    val isThermalThrottled: Boolean = false,
    val isIdleEcoMode: Boolean = false,
    val isUltraLowBattery: Boolean = false,
    val isBatterySaverActive: Boolean = false,
    val isDozeModeActive: Boolean = false,
    val lastActivityElapsedMs: Long = 0L,
    val statusNote: String = "Active (Peak Performance)"
)

/**
 * Super Battery & Thermal Optimization Engine (< 160 lines):
 * 1. Active (Screen On / Streaming): 10s heartbeat.
 * 2. Standby (Screen Off or 5m idle): 45s heartbeat with batched telemetry.
 * 3. Deep Dormant / Backpack Standby: 90s keep-alive pulse; Bluetooth RFCOMM stays bound so
 *    incoming calls/SMS wake in < 400ms without holding an always-on CPU wake lock.
 * 4. Thermal Protection: If temperature >= 42.0°C, throttles Wi-Fi and notifies peers.
 */
class IdlePowerStateController(
    private val onAlertTriggered: (ControlPacket.SystemAlertPacket) -> Unit = {}
) {
    private val _powerState = MutableStateFlow(IdlePowerSnapshot())
    val powerState: StateFlow<IdlePowerSnapshot> = _powerState.asStateFlow()

    @Volatile
    private var lastActivityEpochMs: Long = System.currentTimeMillis()

    @Volatile
    private var lastThermalWarningMs: Long = 0L

    @Volatile
    private var isBatterySaverMode: Boolean = false

    @Volatile
    private var lastBatteryPct: Int = 100

    fun notifyUserActivity() {
        lastActivityEpochMs = System.currentTimeMillis()
        val current = _powerState.value
        if (current.isThermalThrottled || isBatterySaverMode || lastBatteryPct < ULTRA_LOW_BATTERY_THRESHOLD_PCT) {
            return
        }
        if (current.tier != PowerTierState.ACTIVE) {
            _powerState.value = current.copy(
                tier = PowerTierState.ACTIVE,
                heartbeatIntervalMs = ACTIVE_HEARTBEAT_MS,
                isWifiRadioThrottled = false,
                isIdleEcoMode = false,
                statusNote = "Active (Peak Performance)"
            )
        }
    }

    fun evaluatePowerState(
        batteryPct: Int,
        tempCelsius: Float,
        isBackpackMode: Boolean,
        hasActiveTransfersOrStreams: Boolean,
        isScreenInteractive: Boolean = true,
        nowEpochMs: Long = System.currentTimeMillis(),
        isBatterySaverActive: Boolean = isBatterySaverMode,
        isDozeModeActive: Boolean = false,
        isPlatformThermalThrottled: Boolean = false
    ): IdlePowerSnapshot {
        isBatterySaverMode = isBatterySaverActive
        lastBatteryPct = batteryPct
        if (hasActiveTransfersOrStreams) {
            lastActivityEpochMs = nowEpochMs
        }
        val idleMs = (nowEpochMs - lastActivityEpochMs).coerceAtLeast(0L)

        // Thermal evaluation (unified 42.0°C trigger, <= 38.0°C recovery)
        val isHot = tempCelsius >= THERMAL_CRITICAL_TEMP_C || isPlatformThermalThrottled
        val isRecovered = tempCelsius <= THERMAL_RECOVERY_TEMP_C && !isPlatformThermalThrottled
        val thermalThrottled = if (isHot) true else if (isRecovered) false else _powerState.value.isThermalThrottled

        if (isHot && (nowEpochMs - lastThermalWarningMs) > THERMAL_ALERT_COOLDOWN_MS) {
            lastThermalWarningMs = nowEpochMs
            onAlertTriggered(
                ControlPacket.SystemAlertPacket(
                    deviceId = "",
                    category = AlertCategory.THERMAL_OVERHEAT,
                    severity = AlertSeverity.CRITICAL,
                    title = "Device Overheating",
                    message = "Temperature reached ${tempCelsius}°C. High-power radios throttled to cool device.",
                    tempCelsius = tempCelsius,
                    batteryPct = batteryPct,
                    timestampMs = nowEpochMs
                )
            )
        }

        val isUltraLowBattery = batteryPct < ULTRA_LOW_BATTERY_THRESHOLD_PCT
        val dormantThresholdMs = if (isBackpackMode) BACKPACK_DEEP_DORMANT_TIMEOUT_MS else DEEP_DORMANT_TIMEOUT_MS
        val isDeepDormant = (!hasActiveTransfersOrStreams && (idleMs >= dormantThresholdMs || batteryPct < LOW_BATTERY_THRESHOLD_PCT)) ||
            thermalThrottled ||
            isDozeModeActive
        val isStandby = (!hasActiveTransfersOrStreams && (!isScreenInteractive || idleMs >= STANDBY_TIMEOUT_MS)) ||
            isBatterySaverActive

        val nextTier = when {
            isUltraLowBattery -> PowerTierState.ULTRA_LOW_BATTERY
            isDeepDormant -> PowerTierState.DEEP_DORMANT
            isStandby -> PowerTierState.STANDBY
            else -> PowerTierState.ACTIVE
        }

        val nextHeartbeatInterval = when {
            nextTier == PowerTierState.ULTRA_LOW_BATTERY || nextTier == PowerTierState.DEEP_DORMANT -> DORMANT_HEARTBEAT_MS
            isBackpackMode && nextTier == PowerTierState.STANDBY -> BACKPACK_STANDBY_HEARTBEAT_MS
            nextTier == PowerTierState.STANDBY -> STANDBY_HEARTBEAT_MS
            else -> ACTIVE_HEARTBEAT_MS
        }

        // Preserve intentional Hotspot/LAN during Backpack Mode unless overheating or <10% ultra-low battery
        val wifiThrottled = (nextTier != PowerTierState.ACTIVE && !isBackpackMode) || thermalThrottled || isUltraLowBattery
        val isIdleEco = isUltraLowBattery || (!hasActiveTransfersOrStreams && nextTier != PowerTierState.ACTIVE)

        val note = when {
            isUltraLowBattery -> "Ultra Low Battery ($batteryPct%) — Wi-Fi off · Peer Sleep"
            thermalThrottled -> "Thermal Throttling (${tempCelsius}°C) — Wi-Fi stepped down"
            isDozeModeActive -> "Doze Mode Eco (90s Keep-Alive · BLE Passive)"
            isBackpackMode && nextTier != PowerTierState.ACTIVE -> "Backpack Eco Sleep (90s Keep-Alive · BT Instant Wake)"
            nextTier == PowerTierState.DEEP_DORMANT -> "Connected (Eco) · Bluetooth Instant Wake"
            nextTier == PowerTierState.STANDBY -> "Screen-Off Standby (45s Heartbeat · BT Active)"
            isBackpackMode -> "Backpack Mode Active (Speaker Guard + Thermal Monitor)"
            else -> "Active (Peak Performance)"
        }

        val snapshot = IdlePowerSnapshot(
            tier = nextTier,
            heartbeatIntervalMs = nextHeartbeatInterval,
            isWifiRadioThrottled = wifiThrottled,
            isThermalThrottled = thermalThrottled,
            isIdleEcoMode = isIdleEco,
            isUltraLowBattery = isUltraLowBattery,
            isBatterySaverActive = isBatterySaverActive,
            isDozeModeActive = isDozeModeActive,
            lastActivityElapsedMs = idleMs,
            statusNote = note
        )
        _powerState.value = snapshot
        return snapshot
    }

    companion object {
        const val ACTIVE_HEARTBEAT_MS = 10_000L
        const val STANDBY_HEARTBEAT_MS = 45_000L
        const val BACKPACK_STANDBY_HEARTBEAT_MS = 90_000L
        const val DORMANT_HEARTBEAT_MS = 90_000L
        const val STANDBY_TIMEOUT_MS = 5 * 60 * 1000L // 5 minutes
        const val BACKPACK_DEEP_DORMANT_TIMEOUT_MS = 15 * 60 * 1000L // 15 minutes for 6hr+ backpack
        const val DEEP_DORMANT_TIMEOUT_MS = 30 * 60 * 1000L // 30 minutes
        const val ULTRA_LOW_BATTERY_THRESHOLD_PCT = 10
        const val LOW_BATTERY_THRESHOLD_PCT = 20
        const val THERMAL_CRITICAL_TEMP_C = 42.0f
        const val THERMAL_RECOVERY_TEMP_C = 38.0f
        private const val THERMAL_ALERT_COOLDOWN_MS = 60_000L
    }
}
