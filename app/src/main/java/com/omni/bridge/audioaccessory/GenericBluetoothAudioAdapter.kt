package com.omni.bridge.audioaccessory

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import com.omni.bridge.HeadphoneMultipointController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Universal fallback adapter for any Bluetooth headphone, neckband, or TWS earbud without
 * a vendor-specific protocol module yet (including Sony, Samsung, Nothing/CMF reserved slots).
 * Uses standard Android A2DP/HFP profile proxies and BluetoothDevice battery reflection.
 */
@SuppressLint("MissingPermission")
class GenericBluetoothAudioAdapter(
    private val context: Context,
    private val macAddress: String,
    private val initialDisplayName: String,
    private val headphoneControllerProvider: () -> HeadphoneMultipointController?
) : AudioAccessoryProtocolAdapter {

    override val adapterId: String = AdapterIds.GENERIC_BT
    override val brand: AudioAccessoryBrand = AudioAccessoryBrand.GENERIC
    override val displayLabel: String = "Generic Bluetooth Audio"
    override val priority: Int = 10

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bluetoothAdapter: BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter
    private val audioManager: android.media.AudioManager? =
        context.getSystemService(android.media.AudioManager::class.java)

    private var a2dpProxy: BluetoothA2dp? = null
    private var headsetProxy: BluetoothHeadset? = null
    private var targetDevice: BluetoothDevice? = null
    private var pollJob: Job? = null
    private var systemEqualizer: android.media.audiofx.Equalizer? = null
    private var systemBassBoost: android.media.audiofx.BassBoost? = null
    private var systemLoudnessEnhancer: android.media.audiofx.LoudnessEnhancer? = null
    @Suppress("DEPRECATION")
    private var systemVirtualizer: android.media.audiofx.Virtualizer? = null

    private val _state = MutableStateFlow(
        AudioAccessoryLiveState(
            macAddress = macAddress.uppercase(),
            displayName = initialDisplayName,
            adapterId = adapterId,
            adapterLabel = displayLabel,
            brand = AudioAccessoryBrand.GENERIC,
            formFactor = BluetoothAudioDetector.inferFormFactor(null, initialDisplayName),
            capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH
        )
    )
    override val state: StateFlow<AudioAccessoryLiveState> = _state.asStateFlow()

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dpProxy = proxy as? BluetoothA2dp
                BluetoothProfile.HEADSET -> headsetProxy = proxy as? BluetoothHeadset
            }
            updateTelemetrySnapshot()
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dpProxy = null
                BluetoothProfile.HEADSET -> headsetProxy = null
            }
            updateTelemetrySnapshot()
        }
    }

    override fun supports(candidate: BluetoothAudioCandidate): Boolean = true

    override suspend fun connect(device: BluetoothDevice, saved: SavedAudioAccessory): Result<Unit> =
        withContext(Dispatchers.IO) {
            targetDevice = device
            _state.update {
                it.copy(
                    displayName = saved.effectiveName,
                    brand = saved.brand,
                    formFactor = saved.formFactor,
                    connectionState = AudioAccessoryConnectionState.CONNECTING,
                    statusNotice = "Connecting Bluetooth audio..."
                )
            }

            bluetoothAdapter?.let { adapter ->
                runCatching {
                    adapter.getProfileProxy(context, profileListener, BluetoothProfile.A2DP)
                    adapter.getProfileProxy(context, profileListener, BluetoothProfile.HEADSET)
                }
            }

            headphoneControllerProvider()?.selectTargetHeadphone(device.address, saved.effectiveName)

            delay(250L)
            updateTelemetrySnapshot()
            if (_state.value.connectionState == AudioAccessoryConnectionState.CONNECTED) {
                initSystemAudioEffectsOnce()
                startBatteryPollLoop()
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException("Bluetooth audio disconnected"))
            }
        }

    override suspend fun setEqPreset(preset: AccessoryEqPreset): Result<Unit> = withContext(Dispatchers.IO) {
        if (systemEqualizer == null) {
            _state.update { it.copy(lastError = "System Equalizer unsupported on this device") }
            return@withContext Result.failure(UnsupportedOperationException("EQ unsupported"))
        }
        val gains = when (preset) {
            AccessoryEqPreset.CLEAR_VOCALS -> listOf(-1, 0, 2, 3, 3, 2, 1, 0, -1, -1)
            AccessoryEqPreset.ORIGINAL -> List(10) { 0 }
            AccessoryEqPreset.PURE_BASS -> listOf(5, 4, 3, 1, 0, 0, 0, 1, 1, 1)
            AccessoryEqPreset.DEEP_BASS -> listOf(6, 6, 4, 2, 0, -1, 0, 1, 2, 2)
            AccessoryEqPreset.CUSTOM -> _state.value.customEqBands
        }
        setCustomEq10Band(gains)
        _state.update { it.copy(eqPreset = preset, lastError = null, statusNotice = "EQ: ${preset.label}") }
        Result.success(Unit)
    }

    override suspend fun setCustomEq10Band(gainsDb: List<Int>): Result<Unit> = withContext(Dispatchers.IO) {
        val eq = systemEqualizer ?: run {
            _state.update { it.copy(lastError = "10-Band EQ unsupported on this device") }
            return@withContext Result.failure(UnsupportedOperationException("EQ unsupported"))
        }
        val clamped = (0 until 10).map { idx -> (gainsDb.getOrNull(idx) ?: 0).coerceIn(-6, 6) }
        runCatching {
            eq.enabled = true
            val numBands = eq.numberOfBands.toInt().coerceAtLeast(1)
            val range = eq.bandLevelRange
            val minMb = range.getOrNull(0)?.toInt() ?: -1500
            val maxMb = range.getOrNull(1)?.toInt() ?: 1500
            for (b in 0 until numBands) {
                val mappedIdx = ((b.toFloat() / numBands) * clamped.size).toInt().coerceIn(0, clamped.lastIndex)
                val targetMb = (clamped[mappedIdx] * 150).coerceIn(minMb, maxMb).toShort()
                eq.setBandLevel(b.toShort(), targetMb)
            }
        }
        _state.update { it.copy(eqPreset = AccessoryEqPreset.CUSTOM, customEqBands = clamped, lastError = null, statusNotice = "10-Band EQ applied") }
        Result.success(Unit)
    }

    override suspend fun setDynamicBass(enabled: Boolean, level: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val bb = systemBassBoost ?: run {
            _state.update { it.copy(lastError = "Bass Boost unsupported on this device") }
            return@withContext Result.failure(UnsupportedOperationException("Bass Boost unsupported"))
        }
        val clamped = level.coerceIn(1, 5)
        runCatching {
            bb.enabled = enabled
            if (enabled) bb.setStrength((clamped * 200).toShort())
        }
        _state.update { it.copy(dynamicBassEnabled = enabled, dynamicBassLevel = clamped, lastError = null, statusNotice = if (enabled) "Dynamic Bass Lv.$clamped" else "Dynamic Bass Off") }
        Result.success(Unit)
    }

    override suspend fun setVolumeEnhancer(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        val le = systemLoudnessEnhancer ?: run {
            _state.update { it.copy(lastError = "Volume Enhancer unsupported on this device") }
            return@withContext Result.failure(UnsupportedOperationException("Volume Enhancer unsupported"))
        }
        runCatching {
            le.enabled = enabled
            le.setTargetGain(if (enabled) 450 else 0)
        }
        _state.update { it.copy(volumeEnhancerEnabled = enabled, lastError = null, statusNotice = "Volume Enhancer ${if (enabled) "On" else "Off"}") }
        Result.success(Unit)
    }

    override suspend fun setSpatialAudio(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        initSystemAudioEffectsOnce()
        var applied = false
        runCatching {
            val virt = systemVirtualizer
            if (virt != null) {
                virt.enabled = enabled
                if (enabled && virt.strengthSupported) {
                    virt.setStrength(1000.toShort())
                }
                applied = true
            }
        }
        val android13SpatialReady = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val sp = audioManager?.spatializer
                sp != null && sp.isAvailable && sp.isEnabled
            }.getOrDefault(false)
        } else false
        _state.update {
            it.copy(
                spatialAudioEnabled = enabled,
                lastError = if (!applied && !android13SpatialReady && enabled) {
                    "System Spatializer unavailable on this device"
                } else null,
                statusNotice = "360° Spatial Audio ${if (enabled) "On" else "Off"}"
            )
        }
        Result.success(Unit)
    }

    private fun initSystemAudioEffectsOnce() {
        if (systemEqualizer == null) {
            systemEqualizer = runCatching { android.media.audiofx.Equalizer(0, 0).apply { enabled = true } }.getOrNull()
        }
        if (systemBassBoost == null) {
            systemBassBoost = runCatching { android.media.audiofx.BassBoost(0, 0) }.getOrNull()
        }
        if (systemLoudnessEnhancer == null) {
            systemLoudnessEnhancer = runCatching { android.media.audiofx.LoudnessEnhancer(0) }.getOrNull()
        }
        if (systemVirtualizer == null) {
            @Suppress("DEPRECATION")
            systemVirtualizer = runCatching { android.media.audiofx.Virtualizer(0, 0) }.getOrNull()
        }
    }

    override suspend fun disconnect() {
        pollJob?.cancel()
        pollJob = null
        runCatching { systemEqualizer?.release() }; systemEqualizer = null
        runCatching { systemBassBoost?.release() }; systemBassBoost = null
        runCatching { systemLoudnessEnhancer?.release() }; systemLoudnessEnhancer = null
        runCatching { systemVirtualizer?.release() }; systemVirtualizer = null
        bluetoothAdapter?.let { adapter ->
            runCatching {
                a2dpProxy?.let { adapter.closeProfileProxy(BluetoothProfile.A2DP, it) }
                headsetProxy?.let { adapter.closeProfileProxy(BluetoothProfile.HEADSET, it) }
            }
        }
        a2dpProxy = null
        headsetProxy = null
        _state.update {
            it.copy(
                connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                battery = BatteryTelemetry.Unknown,
                capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                isVendorControlSupported = false,
                vendorUnsupportedNotice = null,
                statusNotice = "Disconnected"
            )
        }
    }

    override suspend fun refreshAll(): Result<Unit> = withContext(Dispatchers.IO) {
        updateTelemetrySnapshot()
        Result.success(Unit)
    }

    private fun startBatteryPollLoop() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                updateTelemetrySnapshot()
                delay(15_000L)
            }
        }
    }

    private fun updateTelemetrySnapshot() {
        val dev = targetDevice ?: return
        val a2dpConnected = runCatching {
            a2dpProxy?.getConnectionState(dev) == BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
        val hfpConnected = runCatching {
            headsetProxy?.getConnectionState(dev) == BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
        val isConnected = a2dpConnected || hfpConnected

        if (!isConnected) {
            _state.update {
                it.copy(
                    connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                    battery = BatteryTelemetry.Unknown,
                    capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                    isVendorControlSupported = false,
                    vendorUnsupportedNotice = null,
                    statusNotice = "Disconnected"
                )
            }
            return
        }

        val batteryPct = readHiddenBatteryLevel(dev)
        val telemetry = if (batteryPct in 0..100) {
            BatteryTelemetry.SingleUnit(levelPercent = batteryPct)
        } else {
            BatteryTelemetry.Unknown
        }

        val volumeFraction = readMediaVolumePercentage()
        val volumeLabel = if (volumeFraction >= 0) " · Vol $volumeFraction%" else ""

        _state.update {
            it.copy(
                connectionState = AudioAccessoryConnectionState.CONNECTED,
                battery = telemetry,
                capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                isVendorControlSupported = false,
                vendorUnsupportedNotice = null,
                lastError = null,
                statusNotice = when {
                    a2dpConnected && hfpConnected -> "Basic Audio Controls$volumeLabel"
                    a2dpConnected -> "Media Audio Active$volumeLabel"
                    hfpConnected -> "Call Audio Active$volumeLabel"
                    else -> "Connected"
                }
            )
        }
    }

    fun readMediaVolumePercentage(): Int {
        val am = audioManager ?: return -1
        return runCatching {
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).coerceIn(0, max)
            ((cur * 100f) / max).toInt()
        }.getOrDefault(-1)
    }

    fun setMediaVolumePercentage(targetPercent: Int): Boolean {
        val am = audioManager ?: return false
        return runCatching {
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val index = ((targetPercent.coerceIn(0, 100) / 100f) * max).toInt().coerceIn(0, max)
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, index, 0)
            updateTelemetrySnapshot()
            true
        }.getOrDefault(false)
    }

    private fun readHiddenBatteryLevel(device: BluetoothDevice): Int {
        return runCatching {
            val method = device.javaClass.getMethod("getBatteryLevel")
            (method.invoke(device) as? Int) ?: -1
        }.getOrDefault(-1)
    }
}

class GenericBluetoothAdapterFactory(
    private val context: Context,
    private val headphoneControllerProvider: () -> HeadphoneMultipointController?
) : AudioAccessoryAdapterFactory {

    override val adapterId: String = AdapterIds.GENERIC_BT
    override val brand: AudioAccessoryBrand = AudioAccessoryBrand.GENERIC
    override val displayLabel: String = "Generic Bluetooth"
    override val priority: Int = 10

    override fun matchesCandidate(
        name: String,
        macAddress: String,
        advertisedUuids: Set<String>
    ): Boolean = true

    override fun createInstance(macAddress: String, displayName: String): AudioAccessoryProtocolAdapter {
        return GenericBluetoothAudioAdapter(
            context = context,
            macAddress = macAddress,
            initialDisplayName = displayName,
            headphoneControllerProvider = headphoneControllerProvider
        )
    }
}
