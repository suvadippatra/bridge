package com.omni.bridge

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.NetworkInterface

data class PowerSavingModules(
    val isTruecallerScraperEnabled: Boolean = false,
    val isSingleHeadphoneBypassEnabled: Boolean = false
) {
    fun toModuleMap(): Map<String, Boolean> = mapOf(
        BridgeModuleKeys.TRUECALLER_SCRAPER to isTruecallerScraperEnabled,
        BridgeModuleKeys.SINGLE_HEADPHONE_BYPASS to isSingleHeadphoneBypassEnabled
    )
}

data class BatteryThermalState(
    val batteryPct: Int = 100,
    val tempCelsius: Float = 28.0f,
    val isCharging: Boolean = false,
    val isOverheating: Boolean = false,
    val lastOverheatAlertMs: Long = 0L
)

data class BackpackFirewallState(
    val isBackpackMode: Boolean = false,
    val isSpeakerFirewallEnabled: Boolean = true,
    val isSpeakerMuted: Boolean = false,
    val isBluetoothHeadsetConnected: Boolean = false,
    val connectedHeadsetName: String? = null,
    val hasDndPolicyAccess: Boolean = false,
    val batteryThermal: BatteryThermalState = BatteryThermalState(),
    val modules: PowerSavingModules = PowerSavingModules(),
    val isIgnoringBatteryOptimizations: Boolean = false,
    val isHotspotActive: Boolean = false,
    val isDozeModeActive: Boolean = false,
    val isBatterySaverActive: Boolean = false,
    val isThermalStatusThrottled: Boolean = false,
    val thermalStatus: Int = 0
)

/**
 * Callback interface allowing optional subsystems (Truecaller Scraper, Headphone Bypass)
 * to start or stop dynamically when toggled.
 */
interface ModuleLifecycleController {
    fun onTruecallerScraperToggled(enabled: Boolean) {}
    fun onSingleHeadphoneBypassToggled(enabled: Boolean) {}
}

/**
 * Manages symmetric Backpack Mode, strict loudspeaker firewall via AudioDeviceCallback,
 * battery & thermal watchdog (> 43.0°C alerts), 5 modular power-saving toggles,
 * and battery-optimization / hotspot readiness checks.
 */
class BackpackAndPowerManager(
    private val context: Context,
    private val localDeviceId: String,
    private val onSendPacket: (ControlPacket) -> Unit,
    private val onBackpackChanged: (Boolean) -> Unit = {},
    private val moduleController: ModuleLifecycleController? = null,
    private val onPowerConstraintsChanged: () -> Unit = {}
) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val notificationManager =
        context.applicationContext.getSystemService(NotificationManager::class.java)
    private val powerManager = context.applicationContext.getSystemService(PowerManager::class.java)
    private val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(
        BackpackFirewallState(
            hasDndPolicyAccess = isNotificationPolicyAccessGranted(),
            isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
            isHotspotActive = isHotspotActive()
        )
    )
    val state: StateFlow<BackpackFirewallState> = _state.asStateFlow()

    private var savedRingerMode: Int? = null
    private val savedStreamVolumes = mutableMapOf<Int, Int>()
    private var audioCallbackRegistered = false
    private var batteryReceiverRegistered = false
    private var powerModeReceiverRegistered = false
    private var thermalListenerRegistered = false
    private var thermalStatusListener: Any? = null

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            evaluateAudioFirewall(previousBtConnected = _state.value.isBluetoothHeadsetConnected)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val hadHeadset = _state.value.isBluetoothHeadsetConnected
            val removedBt = removedDevices.any { isBluetoothAudioDevice(it) }
            val stillHasBt = findConnectedBluetoothHeadset() != null

            if (_state.value.isBackpackMode && (hadHeadset || removedBt) && !stillHasBt) {
                enforceSpeakerMuteImmediate()
                sendHeadphoneDisconnectedAlert()
            }
            evaluateAudioFirewall(previousBtConnected = hadHeadset)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                processBatteryIntent(intent)
            }
        }
    }

    private val powerModeReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED,
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    refreshPowerGovernanceFlags()
                    onPowerConstraintsChanged()
                }
            }
        }
    }

    fun startWatchdogs() {
        registerBatteryReceiver()
        registerPowerModeReceiver()
        registerThermalStatusListener()
        registerAudioDeviceCallbackIfNeeded()
        readBatterySnapshot()
        refreshPowerGovernanceFlags()
        refreshReadinessSnapshot()
        if (_state.value.isBackpackMode) {
            evaluateAudioFirewall(previousBtConnected = _state.value.isBluetoothHeadsetConnected)
        }
    }

    fun stopWatchdogs() {
        unregisterBatteryReceiver()
        unregisterPowerModeReceiver()
        unregisterThermalStatusListener()
        unregisterAudioDeviceCallback()
        if (_state.value.isBackpackMode) {
            restoreSavedAudioState()
        }
    }

    /**
     * Symmetric local or remote toggle for Backpack Mode.
     */
    fun setBackpackMode(enabled: Boolean, broadcastToPeers: Boolean = true) {
        if (_state.value.isBackpackMode == enabled) {
            if (enabled) evaluateAudioFirewall(_state.value.isBluetoothHeadsetConnected)
            return
        }

        if (enabled) {
            snapshotCurrentAudioState()
            _state.value = _state.value.copy(isBackpackMode = true)
            registerAudioDeviceCallbackIfNeeded()
            evaluateAudioFirewall(previousBtConnected = false)
        } else {
            _state.value = _state.value.copy(isBackpackMode = false, isSpeakerMuted = false)
            restoreSavedAudioState()
        }

        onBackpackChanged(enabled)
        if (broadcastToPeers) {
            onSendPacket(
                ControlPacket.ModeToggleCommand(
                    targetDeviceId = localDeviceId,
                    enableBackpackMode = enabled,
                    moduleToggles = _state.value.modules.toModuleMap()
                )
            )
        }
    }

    /**
     * Applies a remote [ControlPacket.ModeToggleCommand] received from a peer device.
     */
    fun applyRemoteModeCommand(command: ControlPacket.ModeToggleCommand) {
        if (command.targetDeviceId.isNotBlank() && command.targetDeviceId != localDeviceId) {
            // Still allow symmetric mode sync if targeted to this node or broadcast.
            if (command.targetDeviceId != "*") return
        }
        setBackpackMode(command.enableBackpackMode, broadcastToPeers = false)
        if (command.moduleToggles.isNotEmpty()) {
            applyModuleMap(command.moduleToggles, broadcastToPeers = false)
        }
    }

    /**
     * Commands paired companion/host devices to arm or disarm Backpack Mode without forcing local speaker mute.
     */
    fun sendRemoteBackpackCommand(enableRemote: Boolean, targetDeviceId: String = "*") {
        onSendPacket(
            ControlPacket.ModeToggleCommand(
                targetDeviceId = targetDeviceId,
                enableBackpackMode = enableRemote,
                moduleToggles = _state.value.modules.toModuleMap()
            )
        )
    }

    /**
     * Updates any of the 5 modular battery-saving switches and dynamically starts/stops listeners.
     */
    fun updateModules(
        transform: (PowerSavingModules) -> PowerSavingModules,
        broadcastToPeers: Boolean = true
    ) {
        val old = _state.value.modules
        val updated = transform(old)
        if (old == updated) return

        _state.value = _state.value.copy(modules = updated)
        dispatchModuleLifecycleChanges(old, updated)

        if (broadcastToPeers) {
            onSendPacket(
                ControlPacket.ModeToggleCommand(
                    targetDeviceId = localDeviceId,
                    enableBackpackMode = _state.value.isBackpackMode,
                    moduleToggles = updated.toModuleMap()
                )
            )
        }
    }

    fun applyModuleMap(toggles: Map<String, Boolean>, broadcastToPeers: Boolean = false) {
        updateModules(
            transform = { current ->
                current.copy(
                    isTruecallerScraperEnabled = toggles[BridgeModuleKeys.TRUECALLER_SCRAPER]
                        ?: current.isTruecallerScraperEnabled,
                    isSingleHeadphoneBypassEnabled = toggles[BridgeModuleKeys.SINGLE_HEADPHONE_BYPASS]
                        ?: current.isSingleHeadphoneBypassEnabled
                )
            },
            broadcastToPeers = broadcastToPeers
        )
    }

    fun initializeModules(modules: PowerSavingModules) {
        val old = _state.value.modules
        _state.value = _state.value.copy(modules = modules)
        dispatchModuleLifecycleChanges(old, modules)
    }

    fun setSpeakerFirewallEnabled(enabled: Boolean) {
        if (_state.value.isSpeakerFirewallEnabled == enabled) return
        _state.value = _state.value.copy(isSpeakerFirewallEnabled = enabled)
        if (!enabled && _state.value.isSpeakerMuted) {
            restoreSavedAudioState()
            _state.value = _state.value.copy(isSpeakerMuted = false)
        } else if (enabled && _state.value.isBackpackMode) {
            evaluateAudioFirewall(previousBtConnected = _state.value.isBluetoothHeadsetConnected)
        }
    }

    fun refreshReadinessSnapshot() {
        val btHeadset = findConnectedBluetoothHeadset()
        _state.value = _state.value.copy(
            hasDndPolicyAccess = isNotificationPolicyAccessGranted(),
            isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
            isHotspotActive = isHotspotActive(),
            isBluetoothHeadsetConnected = btHeadset != null,
            connectedHeadsetName = btHeadset?.productName?.toString()
        )
    }

    fun isIgnoringBatteryOptimizations(): Boolean {
        return runCatching {
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)
    }

    fun isNotificationPolicyAccessGranted(): Boolean {
        return runCatching {
            notificationManager?.isNotificationPolicyAccessGranted == true
        }.getOrDefault(false)
    }

    /**
     * Checks whether Android Wi-Fi Hotspot / SoftAP tethering is currently active.
     */
    fun isHotspotActive(): Boolean {
        val apEnabledViaReflection = runCatching {
            val method = wifiManager?.javaClass?.getDeclaredMethod("isWifiApEnabled")
            method?.isAccessible = true
            method?.invoke(wifiManager) as? Boolean ?: false
        }.getOrDefault(false)
        if (apEnabledViaReflection) return true

        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                if (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("wlan1")) {
                    return true
                }
            }
            false
        }.getOrDefault(false)
    }

    fun buildIgnoreBatteryOptimizationsIntent(): Intent {
        return Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Builds a one-tap Intent to the Hotspot & Tethering settings screen so the user
     * can disable "Turn off hotspot automatically" for uninterrupted backpack hosting.
     */
    fun buildHotspotSettingsIntent(): Intent {
        val tetherComponentIntent = Intent().apply {
            component = ComponentName("com.android.settings", "com.android.settings.TetherSettings")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pm = context.packageManager
        val resolves = runCatching { pm.resolveActivity(tetherComponentIntent, 0) != null }.getOrDefault(false)
        return if (resolves) {
            tetherComponentIntent
        } else {
            Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    fun buildNotificationPolicySettingsIntent(): Intent {
        return Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun getHotspotAutoOffWarningText(): String =
        "Disable 'Turn off hotspot automatically' in Hotspot settings to keep Bridge reachable inside a backpack."

    private fun dispatchModuleLifecycleChanges(old: PowerSavingModules, updated: PowerSavingModules) {
        if (old.isTruecallerScraperEnabled != updated.isTruecallerScraperEnabled) {
            AutoBypassAccessibilityService.setTruecallerScraperEnabled(updated.isTruecallerScraperEnabled)
            moduleController?.onTruecallerScraperToggled(updated.isTruecallerScraperEnabled)
        }
        if (old.isSingleHeadphoneBypassEnabled != updated.isSingleHeadphoneBypassEnabled) {
            AutoBypassAccessibilityService.setSingleHeadphoneBypassEnabled(updated.isSingleHeadphoneBypassEnabled)
            moduleController?.onSingleHeadphoneBypassToggled(updated.isSingleHeadphoneBypassEnabled)
        }
    }

    private fun evaluateAudioFirewall(previousBtConnected: Boolean) {
        val headset = findConnectedBluetoothHeadset()
        val btConnected = headset != null
        val headsetName = headset?.productName?.toString()

        if (!_state.value.isBackpackMode || !_state.value.isSpeakerFirewallEnabled) {
            if (_state.value.isSpeakerMuted) {
                restoreSavedAudioState()
            }
            _state.value = _state.value.copy(
                isBluetoothHeadsetConnected = btConnected,
                connectedHeadsetName = headsetName,
                isSpeakerMuted = false
            )
            return
        }

        if (btConnected) {
            restoreSavedAudioState()
            _state.value = _state.value.copy(
                isBluetoothHeadsetConnected = true,
                connectedHeadsetName = headsetName,
                isSpeakerMuted = false
            )
        } else {
            enforceSpeakerMuteImmediate()
            _state.value = _state.value.copy(
                isBluetoothHeadsetConnected = false,
                connectedHeadsetName = null,
                isSpeakerMuted = true
            )
            if (previousBtConnected) {
                sendHeadphoneDisconnectedAlert()
            }
        }
    }

    private fun enforceSpeakerMuteImmediate() {
        val mgr = audioManager ?: return

        if (isNotificationPolicyAccessGranted()) {
            runCatching {
                if (mgr.ringerMode != AudioManager.RINGER_MODE_SILENT) {
                    mgr.ringerMode = AudioManager.RINGER_MODE_SILENT
                }
            }.onFailure { err ->
                Log.w(TAG, "Unable to force RINGER_MODE_SILENT: ${err.message}")
            }
        }

        PROTECTED_STREAMS.forEach { stream ->
            runCatching {
                mgr.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                mgr.setStreamVolume(stream, 0, 0)
            }
        }
        _state.value = _state.value.copy(isSpeakerMuted = true)
    }

    private fun snapshotCurrentAudioState() {
        val mgr = audioManager ?: return
        if (savedRingerMode == null) {
            savedRingerMode = runCatching { mgr.ringerMode }.getOrNull()
        }
        PROTECTED_STREAMS.forEach { stream ->
            if (!savedStreamVolumes.containsKey(stream)) {
                runCatching { savedStreamVolumes[stream] = mgr.getStreamVolume(stream) }
            }
        }
    }

    private fun restoreSavedAudioState() {
        val mgr = audioManager ?: return
        if (isNotificationPolicyAccessGranted()) {
            savedRingerMode?.let { mode ->
                runCatching { mgr.ringerMode = mode }
            }
        }
        PROTECTED_STREAMS.forEach { stream ->
            runCatching {
                mgr.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
                savedStreamVolumes[stream]?.let { prevVol ->
                    if (prevVol > 0) mgr.setStreamVolume(stream, prevVol, 0)
                }
            }
        }
        savedRingerMode = null
        savedStreamVolumes.clear()
    }

    private fun findConnectedBluetoothHeadset(): AudioDeviceInfo? {
        val mgr = audioManager ?: return null
        return runCatching {
            mgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { isBluetoothAudioDevice(it) }
        }.getOrNull()
    }

    private fun isBluetoothAudioDevice(info: AudioDeviceInfo): Boolean {
        return info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
    }

    private fun sendHeadphoneDisconnectedAlert() {
        onSendPacket(
            ControlPacket.SystemAlertPacket(
                deviceId = localDeviceId,
                category = AlertCategory.HEADPHONE_DISCONNECTED,
                severity = AlertSeverity.CRITICAL,
                title = "Backpack Firewall: Headset Disconnected",
                message = "Bluetooth headphones disconnected while in Backpack Mode. All device streams forced silent.",
                batteryPct = _state.value.batteryThermal.batteryPct,
                tempCelsius = _state.value.batteryThermal.tempCelsius,
                timestampMs = System.currentTimeMillis()
            )
        )
    }

    private fun readBatterySnapshot() {
        runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()?.let { processBatteryIntent(it) }
    }

    private fun processBatteryIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val batteryPct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 100
        val rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 280)
        val tempCelsius = rawTemp / 10f
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val isCharging = plugged != 0
        val prev = _state.value.batteryThermal
        val isOverheating = when {
            tempCelsius >= OVERHEAT_THRESHOLD_CELSIUS -> true
            tempCelsius <= OVERHEAT_RECOVERY_CELSIUS -> false
            else -> prev.isOverheating
        }
        val now = System.currentTimeMillis()
        var lastAlertMs = prev.lastOverheatAlertMs

        if (isOverheating && (!prev.isOverheating || now - prev.lastOverheatAlertMs >= OVERHEAT_ALERT_COOLDOWN_MS)) {
            lastAlertMs = now
            onSendPacket(
                ControlPacket.SystemAlertPacket(
                    deviceId = localDeviceId,
                    category = AlertCategory.THERMAL_OVERHEAT,
                    severity = AlertSeverity.CRITICAL,
                    title = "Backpack Thermal Warning",
                    message = "Host device temperature reached ${String.format("%.1f", tempCelsius)}°C inside backpack.",
                    tempCelsius = tempCelsius,
                    batteryPct = batteryPct,
                    timestampMs = now
                )
            )
        }

        _state.value = _state.value.copy(
            batteryThermal = BatteryThermalState(
                batteryPct = batteryPct,
                tempCelsius = tempCelsius,
                isCharging = isCharging,
                isOverheating = isOverheating,
                lastOverheatAlertMs = lastAlertMs
            )
        )
        if (prev.batteryPct != batteryPct || prev.isOverheating != isOverheating) {
            onPowerConstraintsChanged()
        }
    }

    private fun refreshPowerGovernanceFlags() {
        val isDoze = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { powerManager?.isDeviceIdleMode == true }.getOrDefault(false)
        } else {
            false
        }
        val isPowerSave = runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false)
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { powerManager?.currentThermalStatus ?: 0 }.getOrDefault(0)
        } else {
            0
        }
        val isThermalThrottled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        } else {
            false
        }
        _state.value = _state.value.copy(
            isDozeModeActive = isDoze,
            isBatterySaverActive = isPowerSave,
            isThermalStatusThrottled = isThermalThrottled,
            thermalStatus = thermalStatus
        )
    }

    private fun registerAudioDeviceCallbackIfNeeded() {
        if (audioCallbackRegistered) return
        runCatching {
            audioManager?.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            audioCallbackRegistered = true
        }
    }

    private fun unregisterAudioDeviceCallback() {
        if (!audioCallbackRegistered) return
        runCatching { audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback) }
        audioCallbackRegistered = false
    }

    private fun registerBatteryReceiver() {
        if (batteryReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(batteryReceiver, filter)
            }
            batteryReceiverRegistered = true
        }
    }

    private fun unregisterBatteryReceiver() {
        if (!batteryReceiverRegistered) return
        runCatching { context.unregisterReceiver(batteryReceiver) }
        batteryReceiverRegistered = false
    }

    private fun registerPowerModeReceiver() {
        if (powerModeReceiverRegistered) return
        val filter = IntentFilter().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(powerModeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(powerModeReceiver, filter)
            }
            powerModeReceiverRegistered = true
        }
    }

    private fun unregisterPowerModeReceiver() {
        if (!powerModeReceiverRegistered) return
        runCatching { context.unregisterReceiver(powerModeReceiver) }
        powerModeReceiverRegistered = false
    }

    private fun registerThermalStatusListener() {
        if (thermalListenerRegistered || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = powerManager ?: return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            val throttled = status >= PowerManager.THERMAL_STATUS_SEVERE
            _state.value = _state.value.copy(
                thermalStatus = status,
                isThermalStatusThrottled = throttled
            )
            onPowerConstraintsChanged()
        }
        runCatching {
            pm.addThermalStatusListener(context.mainExecutor, listener)
            thermalStatusListener = listener
            thermalListenerRegistered = true
        }
    }

    private fun unregisterThermalStatusListener() {
        if (!thermalListenerRegistered || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalStatusListener as? PowerManager.OnThermalStatusChangedListener
        if (listener != null) {
            runCatching { powerManager?.removeThermalStatusListener(listener) }
        }
        thermalStatusListener = null
        thermalListenerRegistered = false
    }

    companion object {
        private const val TAG = "BackpackPowerManager"
        const val OVERHEAT_THRESHOLD_CELSIUS = 42.0f
        const val OVERHEAT_RECOVERY_CELSIUS = 38.0f
        private const val OVERHEAT_ALERT_COOLDOWN_MS = 60_000L

        val PROTECTED_STREAMS = intArrayOf(
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_RING,
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_ALARM
        )
    }
}
