package com.omni.bridge.power

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Evaluates Android OS capabilities across Android 8.0 (API 26) through Android 16 (API 36)
 * so restricted features are cleanly gated on older Android versions without crashes.
 */
data class AndroidOsCapabilityReport(
    val sdkInt: Int = Build.VERSION.SDK_INT,
    val releaseName: String = Build.VERSION.RELEASE ?: "8.0",
    val supportsSystemAudioCapture: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
    val supportsWifiNetworkSpecifier: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
    val supportsVirtualDesktopProjection: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O,
    val supportsSecondaryDisplayActivityLaunch: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O,
    val supportsWirelessAdbLoopback: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
    val requiresRuntimeBluetoothPermissions: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
    val requiresRuntimePostNotifications: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
    val requiresTypedConnectedDeviceFgs: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
    val supportsBleL2capCoc: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
    val supportsWifiAwareNan: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
    val blocksBackgroundClipboardRead: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
    val supportsSoftApConfig: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
    val usesAudioCommunicationDevice: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
    val requiresProjectionReconsentPerSession: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
    val usesEnforcedEdgeToEdge: Boolean = Build.VERSION.SDK_INT >= 35,
    val supportsPredictiveBack: Boolean = Build.VERSION.SDK_INT >= 36,
    val restrictedFeatureNotes: List<String> = emptyList()
) {
    val androidReleaseLabel: String
        get() = if (releaseName.startsWith("Android", ignoreCase = true)) releaseName else "Android $releaseName"
    val supportsSystemAudioPlaybackCapture: Boolean get() = supportsSystemAudioCapture
    val supportsVirtualDesktopPresentation: Boolean get() = supportsVirtualDesktopProjection
    val requiresExplicitForegroundServiceTypes: Boolean get() = requiresTypedConnectedDeviceFgs
}

object AndroidVersionCapabilityGate {
    fun evaluateCurrentDevice(): AndroidOsCapabilityReport = evaluate()

    fun evaluateForSdk(sdkInt: Int): AndroidOsCapabilityReport {
        val label = when (sdkInt) {
            26 -> "8.0"
            27 -> "8.1"
            28 -> "9"
            29 -> "10"
            30 -> "11"
            31, 32 -> "12"
            33 -> "13"
            34 -> "14"
            35 -> "15"
            36 -> "16"
            else -> "$sdkInt"
        }
        return evaluate(sdkInt = sdkInt, releaseName = label)
    }

    fun evaluate(sdkInt: Int = Build.VERSION.SDK_INT, releaseName: String? = Build.VERSION.RELEASE): AndroidOsCapabilityReport {
        val notes = buildList {
            if (sdkInt < Build.VERSION_CODES.Q) {
                add("System Audio Capture requires Android 10+ (Live Mic & File Stream remain active)")
                add("Wi-Fi Direct Fast Specifier uses legacy Wi-Fi configuration on Android 8–9")
            }
            if (sdkInt < Build.VERSION_CODES.R) {
                add("On-device Wireless Debugging loopback requires Android 11+ (Standard VirtualDisplay remains active)")
            }
        }
        return AndroidOsCapabilityReport(
            sdkInt = sdkInt,
            releaseName = releaseName ?: "8.0",
            supportsSystemAudioCapture = sdkInt >= Build.VERSION_CODES.Q,
            supportsWifiNetworkSpecifier = sdkInt >= Build.VERSION_CODES.Q,
            supportsVirtualDesktopProjection = sdkInt >= Build.VERSION_CODES.O,
            supportsSecondaryDisplayActivityLaunch = sdkInt >= Build.VERSION_CODES.O,
            supportsWirelessAdbLoopback = sdkInt >= Build.VERSION_CODES.R,
            requiresRuntimeBluetoothPermissions = sdkInt >= Build.VERSION_CODES.S,
            requiresRuntimePostNotifications = sdkInt >= Build.VERSION_CODES.TIRAMISU,
            requiresTypedConnectedDeviceFgs = sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            supportsBleL2capCoc = sdkInt >= Build.VERSION_CODES.Q,
            supportsWifiAwareNan = sdkInt >= Build.VERSION_CODES.Q,
            blocksBackgroundClipboardRead = sdkInt >= Build.VERSION_CODES.Q,
            supportsSoftApConfig = sdkInt >= Build.VERSION_CODES.R,
            usesAudioCommunicationDevice = sdkInt >= Build.VERSION_CODES.S,
            requiresProjectionReconsentPerSession = sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            usesEnforcedEdgeToEdge = sdkInt >= 35,
            supportsPredictiveBack = sdkInt >= 36,
            restrictedFeatureNotes = notes
        )
    }
}

/**
 * State emitted by [PowerTaskGateMonitor] to automatically disable non-critical background
 * sync tasks when battery is low (`<= 20%` and not charging) or Android Battery Saver is active.
 */
data class PowerTaskGateState(
    val batteryPct: Int = 100,
    val isCharging: Boolean = false,
    val isSystemPowerSaveMode: Boolean = false,
    val isDeviceIdleMode: Boolean = false,
    val isLowRamDevice: Boolean = false,
    val autoGateEnabled: Boolean = true,
    val isLowBatteryGated: Boolean = false,
    val isUltraLowBattery: Boolean = false,
    val pausedNonCriticalTasks: List<String> = emptyList(),
    val statusSummary: String = "Normal Power · All sync tasks active"
) {
    val isDozeMode: Boolean get() = isDeviceIdleMode
    val pausedBackgroundTasks: List<String> get() = pausedNonCriticalTasks
    val allowClipboardAutoPoll: Boolean get() = !isLowBatteryGated && !isUltraLowBattery
    val allowThumbnailPrefetch: Boolean get() = !isLowBatteryGated && !isUltraLowBattery && !isLowRamDevice
    val allowFastDiscoveryBeacons: Boolean get() = !isLowBatteryGated && !isUltraLowBattery
    val allowIdleCastDiscovery: Boolean get() = !isLowBatteryGated && !isUltraLowBattery
    val allowHeavyMediaStreaming: Boolean get() = !isUltraLowBattery
}

class PowerTaskGateMonitor(
    private val context: Context,
    private val onLowBatteryGateChanged: (PowerTaskGateState) -> Unit = {}
) {
    private val powerManager: PowerManager? = context.getSystemService(PowerManager::class.java)
    private val activityManager: ActivityManager? = context.getSystemService(ActivityManager::class.java)
    private val _state = MutableStateFlow(PowerTaskGateState(isLowRamDevice = isLowRamDeviceActive()))
    val state: StateFlow<PowerTaskGateState> = _state.asStateFlow()

    @Volatile
    private var receiverRegistered = false

    fun shouldPauseNonCriticalSync(): Boolean =
        _state.value.isLowBatteryGated || _state.value.isUltraLowBattery || _state.value.isDeviceIdleMode

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                    val pct = if (level >= 0) ((level * 100) / scale).coerceIn(0, 100) else _state.value.batteryPct
                    evaluatePowerGate(
                        batteryPct = pct,
                        isCharging = charging,
                        isSystemPowerSaveMode = isDevicePowerSaveActive(),
                        isDeviceIdleMode = isDeviceIdleActive(),
                        isLowRamDevice = isLowRamDeviceActive()
                    )
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED,
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    evaluatePowerGate(
                        batteryPct = _state.value.batteryPct,
                        isCharging = _state.value.isCharging,
                        isSystemPowerSaveMode = isDevicePowerSaveActive(),
                        isDeviceIdleMode = isDeviceIdleActive(),
                        isLowRamDevice = isLowRamDeviceActive()
                    )
                }
            }
        }
    }

    fun start() {
        if (receiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
            val sticky = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(powerReceiver, filter)
            }
            receiverRegistered = true
            if (sticky != null) {
                val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, 100)
                val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                evaluatePowerGate(
                    batteryPct = ((level * 100) / scale).coerceIn(0, 100),
                    isCharging = charging,
                    isSystemPowerSaveMode = isDevicePowerSaveActive(),
                    isDeviceIdleMode = isDeviceIdleActive(),
                    isLowRamDevice = isLowRamDeviceActive()
                )
            } else {
                evaluatePowerGate(
                    batteryPct = _state.value.batteryPct,
                    isCharging = _state.value.isCharging,
                    isSystemPowerSaveMode = isDevicePowerSaveActive(),
                    isDeviceIdleMode = isDeviceIdleActive(),
                    isLowRamDevice = isLowRamDeviceActive()
                )
            }
        }
    }

    fun stop() {
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { context.unregisterReceiver(powerReceiver) }
    }

    fun setAutoGateEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(autoGateEnabled = enabled)
        evaluatePowerGate(
            batteryPct = _state.value.batteryPct,
            isCharging = _state.value.isCharging,
            isSystemPowerSaveMode = _state.value.isSystemPowerSaveMode,
            isDeviceIdleMode = _state.value.isDeviceIdleMode,
            isLowRamDevice = _state.value.isLowRamDevice
        )
    }

    fun evaluatePowerGate(
        batteryPct: Int,
        isCharging: Boolean,
        isSystemPowerSaveMode: Boolean = isDevicePowerSaveActive(),
        isDeviceIdleMode: Boolean = isDeviceIdleActive(),
        isLowRamDevice: Boolean = isLowRamDeviceActive()
    ): PowerTaskGateState {
        val current = _state.value
        val updated = computeGateState(
            batteryPct = batteryPct,
            isCharging = isCharging,
            isSystemPowerSaveMode = isSystemPowerSaveMode,
            autoGateEnabled = current.autoGateEnabled,
            isDeviceIdleMode = isDeviceIdleMode,
            isLowRamDevice = isLowRamDevice
        )
        val changed = updated.isLowBatteryGated != current.isLowBatteryGated ||
            updated.isUltraLowBattery != current.isUltraLowBattery ||
            updated.isDeviceIdleMode != current.isDeviceIdleMode
        _state.value = updated
        if (changed) {
            onLowBatteryGateChanged(updated)
        }
        return updated
    }

    private fun isDevicePowerSaveActive(): Boolean = runCatching {
        powerManager?.isPowerSaveMode == true
    }.getOrDefault(false)

    private fun isDeviceIdleActive(): Boolean = runCatching {
        powerManager?.isDeviceIdleMode == true
    }.getOrDefault(false)

    private fun isLowRamDeviceActive(): Boolean = runCatching {
        val am = activityManager ?: return@runCatching false
        if (am.isLowRamDevice) return@runCatching true
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        memInfo.totalMem in 1L..LOW_RAM_THRESHOLD_BYTES
    }.getOrDefault(false)

    companion object {
        const val LOW_BATTERY_GATE_PCT = 20
        const val CRITICAL_BATTERY_GATE_PCT = 10
        const val LOW_RAM_THRESHOLD_BYTES = 3L * 1024L * 1024L * 1024L

        fun computeGateState(
            batteryPct: Int,
            isCharging: Boolean,
            isSystemPowerSaveMode: Boolean,
            autoGateEnabled: Boolean = true,
            isDeviceIdleMode: Boolean = false,
            isLowRamDevice: Boolean = false
        ): PowerTaskGateState {
            val isUltraLow = autoGateEnabled && !isCharging && batteryPct <= CRITICAL_BATTERY_GATE_PCT
            val shouldGate = autoGateEnabled &&
                ((!isCharging && batteryPct <= LOW_BATTERY_GATE_PCT) || isSystemPowerSaveMode || isDeviceIdleMode)
            val pausedTasks = if (shouldGate || isUltraLow) {
                buildList {
                    add("Clipboard Auto-Sync")
                    add("Thumbnail Prefetching")
                    add("Fast UDP Discovery Beacons")
                    add("Idle Cast Discovery")
                    if (isUltraLow) {
                        add("Heavy Media & Cast Streaming")
                    }
                }
            } else {
                emptyList()
            }
            val summary = when {
                isUltraLow ->
                    "Ultra-Low Battery ($batteryPct%) · Critical-only mode"
                shouldGate && isDeviceIdleMode ->
                    "Device Doze Active ($batteryPct%) · Non-critical sync paused"
                shouldGate && isSystemPowerSaveMode ->
                    "Battery Saver Active ($batteryPct%) · Non-critical sync paused"
                shouldGate ->
                    "Low Battery Guard ($batteryPct%) · Non-critical sync paused"
                isCharging ->
                    "Charging ($batteryPct%) · All sync tasks active"
                else ->
                    "Normal Power ($batteryPct%) · All sync tasks active"
            }
            return PowerTaskGateState(
                batteryPct = batteryPct,
                isCharging = isCharging,
                isSystemPowerSaveMode = isSystemPowerSaveMode,
                isDeviceIdleMode = isDeviceIdleMode,
                isLowRamDevice = isLowRamDevice,
                autoGateEnabled = autoGateEnabled,
                isLowBatteryGated = shouldGate,
                isUltraLowBattery = isUltraLow,
                pausedNonCriticalTasks = pausedTasks,
                statusSummary = summary
            )
        }
    }
}
