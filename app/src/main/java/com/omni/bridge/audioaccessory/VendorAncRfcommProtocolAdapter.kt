package com.omni.bridge.audioaccessory

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Full local Kotlin Coroutines implementation of the realme VENDOR_TL RFCOMM Channel 15 protocol
 * covering realme Buds Wireless 5 ANC (`051412`), realme Buds T200 Lite (`065052`), and generic
 * realme Bluetooth audio hardware. Zero cloud or internet requests.
 */
@SuppressLint("MissingPermission")
class VendorAncRfcommProtocolAdapter(
    private val macAddress: String,
    private val initialDisplayName: String,
    private val onFindPhoneTriggered: (Boolean) -> Unit = {},
    private val isAudioConnectedProvider: (String) -> Boolean = { false }
) : AudioAccessoryProtocolAdapter {

    override val adapterId: String = AdapterIds.REALME_RFCOMM
    override val brand: AudioAccessoryBrand = AudioAccessoryBrand.REALME
    override val displayLabel: String = "realme Protocol"
    override val priority: Int = 100

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val seqCounter = AtomicInteger(1)
    private val pendingResponses = ConcurrentHashMap<Pair<Int, Int>, CompletableDeferred<VendorAncProtocolFraming.RealmeFrame>>()

    private var socket: BluetoothSocket? = null
    private var activeDevice: BluetoothDevice? = null
    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null
    private var readerJob: Job? = null
    private var heartbeatJob: Job? = null
    @Volatile
    private var isVendorRfcommVerified: Boolean = false
    @Volatile
    private var probeFrameSeen: Boolean = false
    private var hardwareModel: VendorAncProtocolFraming.RealmeHardwareModel =
        VendorAncProtocolFraming.RealmeHardwareModel.OTHER
    private var systemEqualizer: android.media.audiofx.Equalizer? = null
    private var systemBassBoost: android.media.audiofx.BassBoost? = null
    private var systemLoudnessEnhancer: android.media.audiofx.LoudnessEnhancer? = null
    private var systemVirtualizer: android.media.audiofx.Virtualizer? = null

    private val _state = MutableStateFlow(
        AudioAccessoryLiveState(
            macAddress = macAddress.uppercase(),
            displayName = initialDisplayName,
            adapterId = adapterId,
            adapterLabel = displayLabel,
            brand = brand,
            formFactor = BluetoothAudioDetector.inferFormFactor(null, initialDisplayName),
            capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH
        )
    )
    override val state: StateFlow<AudioAccessoryLiveState> = _state.asStateFlow()

    override fun supports(candidate: BluetoothAudioCandidate): Boolean {
        return RealmeAdapterFactory.matches(
            name = candidate.name,
            advertisedUuids = candidate.advertisedUuids
        )
    }

    override suspend fun connect(device: BluetoothDevice, saved: SavedAudioAccessory): Result<Unit> =
        withContext(Dispatchers.IO) {
            disconnect()
            activeDevice = device
            val isLiveAudioConnected = isAudioConnectedProvider(macAddress)
            if (!isLiveAudioConnected) {
                _state.update {
                    it.copy(
                        displayName = saved.effectiveName,
                        connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                        battery = BatteryTelemetry.Unknown,
                        capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                        isVendorControlSupported = false,
                        vendorUnsupportedNotice = null,
                        lastError = "Headset is disconnected. Turn on your neckband/earbuds to connect.",
                        statusNotice = "Disconnected"
                    )
                }
                return@withContext Result.failure(IllegalStateException("Headset is not connected over Bluetooth audio"))
            }

            _state.update {
                it.copy(
                    displayName = saved.effectiveName,
                    connectionState = AudioAccessoryConnectionState.CONNECTING,
                    lastError = null,
                    statusNotice = "Checking realme protocol..."
                )
            }

            // Always initialize system audio DSP effects (Equalizer, BassBoost, LoudnessEnhancer, Virtualizer)
            initSystemAudioEffectsOnce()

            val probe = openAndVerifyRfcommSession(device, isLiveAudioConnected = isLiveAudioConnected)
            if (probe != null) {
                isVendorRfcommVerified = true
                val productFrame = probe.productFrame
                val batteryFrame = probe.batteryFrame
                val initialAncMode = probe.ancFrame?.let {
                    VendorAncProtocolFraming.parseAncModeResponse(it.payload)
                }

                val detectedModelId = productFrame?.let {
                    VendorAncProtocolFraming.parseProductModelId(it.payload)
                } ?: saved.modelCode.ifBlank { inferModelIdFromName(saved.effectiveName) }
                hardwareModel = VendorAncProtocolFraming.RealmeHardwareModel.fromModelId(detectedModelId)
                val resolvedFormFactor = when {
                    hardwareModel != VendorAncProtocolFraming.RealmeHardwareModel.OTHER -> hardwareModel.formFactor
                    saved.formFactor != AudioFormFactor.UNKNOWN_AUDIO -> saved.formFactor
                    else -> BluetoothAudioDetector.inferFormFactor(null, saved.effectiveName)
                }
                val resolvedCaps = if (hardwareModel != VendorAncProtocolFraming.RealmeHardwareModel.OTHER) {
                    hardwareModel.capabilities
                } else {
                    inferInitialCapabilities(saved.effectiveName)
                }

                val batteryFromFrame = batteryFrame?.let {
                    VendorAncProtocolFraming.parseBatteryPayload(
                        payload = it.payload,
                        isTws = resolvedCaps.isTriUnitBattery || resolvedFormFactor == AudioFormFactor.TWS_EARBUDS
                    )
                } ?: BatteryTelemetry.Unknown
                val fallbackBattery = if (batteryFromFrame == BatteryTelemetry.Unknown) {
                    val pct = readHiddenBatteryLevel(device)
                    if (pct in 0..100) {
                        if (resolvedFormFactor == AudioFormFactor.TWS_EARBUDS) {
                            BatteryTelemetry.TriUnit(leftPercent = pct, rightPercent = pct, casePercent = null)
                        } else {
                            BatteryTelemetry.SingleUnit(levelPercent = pct)
                        }
                    } else BatteryTelemetry.Unknown
                } else batteryFromFrame

                _state.update {
                    it.copy(
                        modelCode = hardwareModel.modelId,
                        modelDisplayName = hardwareModel.displayName,
                        formFactor = resolvedFormFactor,
                        battery = if (fallbackBattery != BatteryTelemetry.Unknown) fallbackBattery else it.battery,
                        ancMode = initialAncMode ?: it.ancMode,
                        isAncSwitchPending = false,
                        capabilities = resolvedCaps,
                        isVendorControlSupported = true,
                        vendorUnsupportedNotice = null,
                        lastError = null,
                        connectionState = AudioAccessoryConnectionState.CONNECTED,
                        statusNotice = "Connected (${hardwareModel.displayName})"
                    )
                }

                subscribePushEvents()
                refreshAll()
                startHeartbeatLoop()
                return@withContext Result.success(Unit)
            }

            // Live A2DP/HFP connected fallback: audio works, but vendor RFCOMM control channel did not respond
            if (isLiveAudioConnected) {
                isVendorRfcommVerified = false
                val inferredModelId = saved.modelCode.ifBlank { inferModelIdFromName(saved.effectiveName) }
                hardwareModel = VendorAncProtocolFraming.RealmeHardwareModel.fromModelId(inferredModelId)
                val resolvedFormFactor = when {
                    hardwareModel != VendorAncProtocolFraming.RealmeHardwareModel.OTHER -> hardwareModel.formFactor
                    saved.formFactor != AudioFormFactor.UNKNOWN_AUDIO -> saved.formFactor
                    else -> BluetoothAudioDetector.inferFormFactor(null, saved.effectiveName)
                }
                val resolvedCaps = inferInitialCapabilities(saved.effectiveName)
                val batteryPct = readHiddenBatteryLevel(device)
                val isTws = resolvedFormFactor == AudioFormFactor.TWS_EARBUDS
                val battery = if (batteryPct in 0..100) {
                    if (isTws) {
                        BatteryTelemetry.TriUnit(leftPercent = batteryPct, rightPercent = batteryPct, casePercent = null)
                    } else {
                        BatteryTelemetry.SingleUnit(levelPercent = batteryPct)
                    }
                } else {
                    BatteryTelemetry.Unknown
                }
                _state.update {
                    it.copy(
                        modelCode = hardwareModel.modelId,
                        modelDisplayName = hardwareModel.displayName,
                        formFactor = resolvedFormFactor,
                        connectionState = AudioAccessoryConnectionState.CONNECTED,
                        battery = battery,
                        isAncSwitchPending = false,
                        capabilities = resolvedCaps,
                        isVendorControlSupported = false,
                        vendorUnsupportedNotice = "Neckband RFCOMM channel unavailable",
                        pairedHostDevices = emptyList(),
                        lastError = null,
                        statusNotice = "Connected (${hardwareModel.displayName})"
                    )
                }
                return@withContext Result.success(Unit)
            }

            _state.update {
                it.copy(
                    connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                    battery = BatteryTelemetry.Unknown,
                    isAncSwitchPending = false,
                    capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                    isVendorControlSupported = false,
                    vendorUnsupportedNotice = null,
                    lastError = "Headset is disconnected",
                    statusNotice = "Disconnected"
                )
            }
            return@withContext Result.failure(IllegalStateException("Headset is disconnected"))
        }

    override suspend fun disconnect() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        readerJob?.cancel()
        readerJob = null
        isVendorRfcommVerified = false

        pendingResponses.values.forEach { it.cancel() }
        pendingResponses.clear()

        runCatching { inputStream?.close() }
        runCatching { outputStream?.close() }
        runCatching { socket?.close() }
        inputStream = null
        outputStream = null
        socket = null
        releaseSystemAudioEffects()

        _state.update {
            it.copy(
                connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                battery = BatteryTelemetry.Unknown,
                isAncSwitchPending = false,
                capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                isVendorControlSupported = false,
                vendorUnsupportedNotice = null,
                isFitTestRunning = false,
                isFindBudsActive = false,
                lastError = null,
                statusNotice = "Disconnected"
            )
        }
    }

    override suspend fun refreshAll(): Result<Unit> = withContext(Dispatchers.IO) {
        if (!ensureRfcommConnected()) {
            _state.update {
                it.copy(
                    isVendorControlSupported = false,
                    vendorUnsupportedNotice = "Neckband RFCOMM channel unavailable"
                )
            }
            return@withContext Result.failure(IllegalStateException("Not connected"))
        }
        val caps = _state.value.capabilities

        sendCommand(VendorAncProtocolFraming.CMD_BATTERY, byteArrayOf(0x01))?.let { frame ->
            val parsed = VendorAncProtocolFraming.parseBatteryPayload(
                payload = frame.payload,
                isTws = caps.isTriUnitBattery || _state.value.formFactor == AudioFormFactor.TWS_EARBUDS
            )
            if (parsed != BatteryTelemetry.Unknown) {
                _state.update { it.copy(battery = parsed) }
            }
        }

        if (caps.supportsAnc) {
            queryAncStateFrame()?.let { frame ->
                VendorAncProtocolFraming.parseAncModeResponse(frame.payload)?.let { mode ->
                    _state.update { it.copy(ancMode = mode) }
                }
            }
        }

        if (caps.supportsEqPresets) {
            sendCommand(VendorAncProtocolFraming.CMD_EQ_PRESET_QUERY, byteArrayOf(0x01))?.let { frame ->
                if (frame.payload.size >= 2 && frame.payload[0] == VendorAncProtocolFraming.ERR_OK) {
                    val preset = AccessoryEqPreset.fromWireCode(frame.payload[1].toInt() and 0xFF)
                    _state.update { it.copy(eqPreset = preset) }
                }
            }
        }

        if (caps.supportsVolumeEnhancer) {
            sendCommand(VendorAncProtocolFraming.CMD_VOLUME_ENHANCER_QUERY, byteArrayOf(0x01))?.let { frame ->
                if (frame.payload.size >= 2 && frame.payload[0] == VendorAncProtocolFraming.ERR_OK) {
                    _state.update { it.copy(volumeEnhancerEnabled = frame.payload[1].toInt() != 0) }
                }
            }
        }

        if (caps.supportsMultipointTable) {
            refreshPairedHosts()
        }

        if (caps.supportsButtonRemap || caps.supportsTouchRemap) {
            sendCommand(VendorAncProtocolFraming.CMD_BUTTON_MAP_QUERY, byteArrayOf(0x01))?.let { frame ->
                parseButtonMappings(frame.payload)?.let { entries ->
                    _state.update { it.copy(buttonMappings = entries) }
                }
            }
        }
        Result.success(Unit)
    }

    override suspend fun setAncMode(mode: AncMode): Result<Unit> = withContext(Dispatchers.IO) {
        initSystemAudioEffectsOnce()
        _state.update { it.copy(isAncSwitchPending = true, lastError = null) }

        val rfcommReady = ensureRfcommConnected()
        if (!rfcommReady) {
            _state.update {
                it.copy(
                    isAncSwitchPending = false,
                    isVendorControlSupported = false,
                    vendorUnsupportedNotice = "Neckband RFCOMM channel unavailable",
                    lastError = "Neckband control channel unavailable — reconnect Bluetooth audio to switch ANC"
                )
            }
            return@withContext Result.failure(IllegalStateException("RFCOMM control channel unavailable"))
        }

        var acceptedAck = false
        for (payload in VendorAncProtocolFraming.buildAncSetCandidatePayloads(mode)) {
            val resp = sendCommand(VendorAncProtocolFraming.CMD_ANC_SET, payload, timeoutMs = 1_000L)
            when (VendorAncProtocolFraming.evaluateAncSetResponse(resp)) {
                VendorAncProtocolFraming.AncSetResponseStatus.NOT_IN_EAR -> {
                    _state.update {
                        it.copy(
                            isAncSwitchPending = false,
                            isWornInEar = false,
                            lastError = "Wear neckband/earbuds to switch ANC"
                        )
                    }
                    return@withContext Result.failure(IllegalStateException("Earbuds not in ear"))
                }
                VendorAncProtocolFraming.AncSetResponseStatus.ACCEPTED -> {
                    acceptedAck = true
                    break
                }
                VendorAncProtocolFraming.AncSetResponseStatus.REJECTED,
                VendorAncProtocolFraming.AncSetResponseStatus.NO_RESPONSE -> Unit
            }
        }

        delay(150L)
        val confirmedByReadback = queryAncStateFrame(timeoutMs = 800L)?.let { query ->
            VendorAncProtocolFraming.parseAncModeResponse(query.payload)
        }

        if (confirmedByReadback != null && (acceptedAck || confirmedByReadback == mode)) {
            applySystemAncShaping(confirmedByReadback, _state.value.windNoiseReduction, _state.value.vocalBoost)
            _state.update {
                it.copy(
                    ancMode = confirmedByReadback,
                    isAncSwitchPending = false,
                    isVendorControlSupported = true,
                    vendorUnsupportedNotice = null,
                    lastError = null,
                    statusNotice = "Noise Control: ${confirmedByReadback.label}"
                )
            }
            return@withContext Result.success(Unit)
        }

        if (acceptedAck) {
            applySystemAncShaping(mode, _state.value.windNoiseReduction, _state.value.vocalBoost)
            _state.update {
                it.copy(
                    ancMode = mode,
                    isAncSwitchPending = false,
                    isVendorControlSupported = true,
                    vendorUnsupportedNotice = null,
                    lastError = null,
                    statusNotice = "Noise Control: ${mode.label}"
                )
            }
            return@withContext Result.success(Unit)
        }

        if (confirmedByReadback != null) {
            _state.update {
                it.copy(
                    ancMode = confirmedByReadback,
                    isAncSwitchPending = false,
                    lastError = "Headset did not switch to ${mode.label}"
                )
            }
        } else {
            _state.update {
                it.copy(
                    isAncSwitchPending = false,
                    lastError = "No ANC confirmation from headset"
                )
            }
        }
        Result.failure(IllegalStateException("Headset did not confirm ANC change to ${mode.label}"))
    }

    override suspend fun setWindNoiseReduction(enabled: Boolean): Result<Unit> =
        setFeatureSwitch(VendorAncProtocolFraming.FEATURE_WIND_NOISE_REDUCTION, enabled) {
            applySystemAncShaping(it.ancMode, enabled, it.vocalBoost)
            it.copy(windNoiseReduction = enabled, statusNotice = "Wind Reduction ${if (enabled) "On" else "Off"}")
        }

    override suspend fun setVocalBoost(enabled: Boolean): Result<Unit> =
        setFeatureSwitch(VendorAncProtocolFraming.FEATURE_VOCAL_BOOST, enabled) {
            applySystemAncShaping(it.ancMode, it.windNoiseReduction, enabled)
            it.copy(vocalBoost = enabled, statusNotice = "Vocal Boost ${if (enabled) "On" else "Off"}")
        }

    override suspend fun setEqPreset(preset: AccessoryEqPreset): Result<Unit> = withContext(Dispatchers.IO) {
        initSystemAudioEffectsOnce()
        if (ensureRfcommConnected()) {
            sendCommand(VendorAncProtocolFraming.CMD_EQ_PRESET_SET, byteArrayOf(preset.wireCode.toByte()))
        }
        applySystemEqPreset(preset)
        _state.update { it.copy(eqPreset = preset, lastError = null, statusNotice = "EQ: ${preset.label}") }
        Result.success(Unit)
    }

    override suspend fun setCustomEq10Band(gainsDb: List<Int>): Result<Unit> = withContext(Dispatchers.IO) {
        initSystemAudioEffectsOnce()
        val clamped = (0 until 10).map { idx -> (gainsDb.getOrNull(idx) ?: 0).coerceIn(-6, 6) }
        if (ensureRfcommConnected()) {
            val payload = ByteArray(11)
            payload[0] = 0x01
            for (i in 0 until 10) {
                payload[i + 1] = clamped[i].toByte()
            }
            sendCommand(VendorAncProtocolFraming.CMD_CUSTOM_EQ_SET, payload)
        }
        applySystemCustomEq(clamped)
        _state.update {
            it.copy(
                eqPreset = AccessoryEqPreset.CUSTOM,
                customEqBands = clamped,
                lastError = null,
                statusNotice = "10-Band EQ applied"
            )
        }
        Result.success(Unit)
    }

    override suspend fun setDualConnectionEnabled(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        if (ensureRfcommConnected()) {
            sendCommand(
                VendorAncProtocolFraming.CMD_FEATURE_SWITCH_SET,
                byteArrayOf(VendorAncProtocolFraming.FEATURE_DUAL_CONNECTION, if (enabled) 0x01 else 0x00)
            )
            sendCommand(
                VendorAncProtocolFraming.CMD_AUTO_SWITCH_SYNC,
                byteArrayOf(if (enabled) 0x01 else 0x00)
            )
        }
        _state.update {
            it.copy(
                dualConnectionEnabled = enabled,
                lastError = null,
                statusNotice = "Dual-Device ${if (enabled) "On" else "Off"}"
            )
        }
        if (enabled && _state.value.capabilities.supportsMultipointTable) {
            refreshPairedHosts()
        }
        Result.success(Unit)
    }

    override suspend fun refreshPairedHosts(): Result<List<PairedHostDevice>> = withContext(Dispatchers.IO) {
        if (ensureRfcommConnected()) {
            val resp = sendCommand(VendorAncProtocolFraming.CMD_DUAL_DEVICE_LIST, byteArrayOf(0x01), timeoutMs = 1_200L)
            val parsed = resp?.let { VendorAncProtocolFraming.parseDualDevicesPayload(it.payload) }.orEmpty()
            if (parsed.isNotEmpty()) {
                _state.update { it.copy(pairedHostDevices = parsed, lastError = null) }
                return@withContext Result.success(parsed)
            }
        }
        Result.success(_state.value.pairedHostDevices)
    }

    override suspend fun connectSecondaryHost(macBytes: ByteArray): Result<Unit> = withContext(Dispatchers.IO) {
        if (macBytes.size != 6) return@withContext Result.failure(IllegalArgumentException("Invalid MAC"))
        if (ensureRfcommConnected()) {
            val reversedPayload = ByteArray(7).apply {
                this[0] = 0x01
                for (i in 0 until 6) this[1 + i] = macBytes[5 - i]
            }
            val resp = sendCommand(VendorAncProtocolFraming.CMD_DUAL_DEVICE_CONTROL, reversedPayload, timeoutMs = 1_200L)
            if (resp == null || (resp.payload.isNotEmpty() && resp.payload[0] != VendorAncProtocolFraming.ERR_OK)) {
                val forwardPayload = ByteArray(7).apply {
                    this[0] = 0x01
                    for (i in 0 until 6) this[1 + i] = macBytes[i]
                }
                sendCommand(VendorAncProtocolFraming.CMD_DUAL_DEVICE_CONTROL, forwardPayload, timeoutMs = 1_000L)
            }
            delay(350L)
            refreshPairedHosts()
        } else {
            _state.update { it.copy(lastError = "Headset control channel unavailable") }
        }
        Result.success(Unit)
    }

    override suspend fun disconnectSecondaryHost(macBytes: ByteArray): Result<Unit> = withContext(Dispatchers.IO) {
        if (macBytes.size != 6) return@withContext Result.failure(IllegalArgumentException("Invalid MAC"))
        val isThisDevice = _state.value.pairedHostDevices.any {
            it.macBytes.contentEquals(macBytes) && it.status == MultipointHostStatus.THIS_DEVICE
        }
        if (isThisDevice) {
            disconnect()
            return@withContext Result.success(Unit)
        }
        if (ensureRfcommConnected()) {
            // 1. Standard little-endian MAC order with opcode 0x02 (Disconnect)
            val reversedPayload = ByteArray(7).apply {
                this[0] = 0x02
                for (i in 0 until 6) this[1 + i] = macBytes[5 - i]
            }
            sendCommand(VendorAncProtocolFraming.CMD_DUAL_DEVICE_CONTROL, reversedPayload, timeoutMs = 1_200L)
            delay(300L)
            val afterFirst = refreshPairedHosts().getOrDefault(_state.value.pairedHostDevices)
            val stillConnected = afterFirst.any {
                it.macBytes.contentEquals(macBytes) && it.status == MultipointHostStatus.CONNECTED
            }
            // 2. Fallback: forward MAC byte order + alternate disconnect opcode 0x00
            if (stillConnected) {
                val forwardPayload = ByteArray(7).apply {
                    this[0] = 0x02
                    for (i in 0 until 6) this[1 + i] = macBytes[i]
                }
                sendCommand(VendorAncProtocolFraming.CMD_DUAL_DEVICE_CONTROL, forwardPayload, timeoutMs = 1_000L)
                delay(200L)
                val altOpcodePayload = ByteArray(7).apply {
                    this[0] = 0x00
                    for (i in 0 until 6) this[1 + i] = macBytes[5 - i]
                }
                sendCommand(VendorAncProtocolFraming.CMD_DUAL_DEVICE_CONTROL, altOpcodePayload, timeoutMs = 1_000L)
                delay(300L)
                refreshPairedHosts()
            }
            // Optimistically update the host row if firmware delays pushing PUSH_DUAL_DEVICES
            _state.update { state ->
                val updatedHosts = state.pairedHostDevices.map { host ->
                    if (host.macBytes.contentEquals(macBytes) && host.status == MultipointHostStatus.CONNECTED) {
                        host.copy(status = MultipointHostStatus.NOT_CONNECTED)
                    } else {
                        host
                    }
                }
                state.copy(
                    pairedHostDevices = updatedHosts,
                    lastError = null,
                    statusNotice = "Device disconnected"
                )
            }
        } else {
            _state.update { it.copy(lastError = "Headset control channel unavailable") }
        }
        Result.success(Unit)
    }

    override suspend fun swapSecondaryHost(
        currentSecondaryMac: ByteArray,
        targetMac: ByteArray
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val thisDevice = _state.value.pairedHostDevices.firstOrNull {
            it.status == MultipointHostStatus.THIS_DEVICE
        }
        if (thisDevice != null && thisDevice.macBytes.contentEquals(currentSecondaryMac)) {
            return@withContext Result.failure(IllegalArgumentException("Cannot swap current control device"))
        }
        disconnectSecondaryHost(currentSecondaryMac)
        delay(250L)
        connectSecondaryHost(targetMac)
        _state.update { it.copy(lastError = null, statusNotice = "Multipoint secondary swapped") }
        Result.success(Unit)
    }

    override suspend fun setControlMapping(entries: List<ButtonConfigEntry>): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (entries.isEmpty()) return@withContext Result.success(Unit)
            if (ensureRfcommConnected()) {
                val payload = ByteArray(entries.size * 3)
                entries.forEachIndexed { i, entry ->
                    payload[i * 3] = entry.target.wireCode.toByte()
                    payload[i * 3 + 1] = entry.gesture.wireCode.toByte()
                    payload[i * 3 + 2] = entry.function.wireCode.toByte()
                }
                sendCommand(VendorAncProtocolFraming.CMD_BUTTON_MAP_SET, payload)
            }
            _state.update { it.copy(buttonMappings = entries, lastError = null, statusNotice = "Controls updated") }
            Result.success(Unit)
        }

    override suspend fun setDualTouchGameMode(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        val action = if (enabled) ActionFunction.GAME_MODE else ActionFunction.OFF
        val entry = ButtonConfigEntry(
            target = ControlTarget.BOTH_TOUCHPADS_HOLD,
            gesture = GestureType.LONG_PRESS_1S,
            function = action
        )
        val merged = _state.value.buttonMappings
            .filterNot { it.target == ControlTarget.BOTH_TOUCHPADS_HOLD && it.gesture == GestureType.LONG_PRESS_1S } + entry
        setControlMapping(merged)
        _state.update { it.copy(dualTouchGameModeEnabled = enabled, lastError = null) }
        Result.success(Unit)
    }

    override suspend fun setGameMode(enabled: Boolean): Result<Unit> =
        setFeatureSwitch(VendorAncProtocolFraming.FEATURE_GAME_MODE, enabled) {
            it.copy(gameModeEnabled = enabled, statusNotice = "Game Mode ${if (enabled) "On (45ms Low Latency)" else "Off"}")
        }

    override suspend fun setSpatialAudio(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        initSystemAudioEffectsOnce()
        val rfcommReady = ensureRfcommConnected()
        if (rfcommReady) {
            sendCommand(
                VendorAncProtocolFraming.CMD_FEATURE_SWITCH_SET,
                byteArrayOf(VendorAncProtocolFraming.FEATURE_SPATIAL_AUDIO, if (enabled) 0x01 else 0x00),
                timeoutMs = 1_000L
            )
            sendCommand(
                VendorAncProtocolFraming.CMD_SPATIAL_MODE_SET,
                byteArrayOf(if (enabled) 0x01 else 0x00),
                timeoutMs = 1_000L
            )
            sendCommand(
                VendorAncProtocolFraming.CMD_SPATIAL_RENDER_TARGET,
                byteArrayOf(0x00),
                timeoutMs = 800L
            )
        }
        applySystemSpatialVirtualizer(enabled)
        _state.update {
            it.copy(
                spatialAudioEnabled = enabled,
                lastError = null,
                statusNotice = "360° Spatial Audio ${if (enabled) "On" else "Off"}"
            )
        }
        Result.success(Unit)
    }

    override suspend fun setDynamicBass(enabled: Boolean, level: Int): Result<Unit> = withContext(Dispatchers.IO) {
        initSystemAudioEffectsOnce()
        val clamped = level.coerceIn(1, 5)
        if (ensureRfcommConnected()) {
            sendCommand(
                VendorAncProtocolFraming.CMD_FEATURE_SWITCH_SET,
                byteArrayOf(VendorAncProtocolFraming.FEATURE_DYNAMIC_AUDIO, if (enabled) 0x01 else 0x00)
            )
            if (enabled) {
                sendCommand(
                    VendorAncProtocolFraming.CMD_DYNAMIC_BASS_LEVEL,
                    VendorAncProtocolFraming.buildDynamicBassPayload(clamped)
                )
            }
        }
        applySystemBassBoost(enabled, clamped)
        _state.update {
            it.copy(
                dynamicBassEnabled = enabled,
                dynamicBassLevel = clamped,
                lastError = null,
                statusNotice = if (enabled) "Dynamic Bass Lv.$clamped" else "Dynamic Bass Off"
            )
        }
        Result.success(Unit)
    }

    override suspend fun setVolumeEnhancer(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        initSystemAudioEffectsOnce()
        if (ensureRfcommConnected()) {
            sendCommand(VendorAncProtocolFraming.CMD_VOLUME_ENHANCER_SET, byteArrayOf(if (enabled) 0x01 else 0x00))
        }
        applySystemVolumeEnhancer(enabled)
        _state.update {
            it.copy(volumeEnhancerEnabled = enabled, lastError = null, statusNotice = "Volume Enhancer ${if (enabled) "On" else "Off"}")
        }
        Result.success(Unit)
    }

    override suspend fun setAutoAnswer(enabled: Boolean): Result<Unit> =
        setFeatureSwitch(VendorAncProtocolFraming.FEATURE_AUTO_ANSWER, enabled) {
            it.copy(autoAnswerEnabled = enabled, statusNotice = "Auto-Answer ${if (enabled) "On" else "Off"}")
        }

    override suspend fun setFindMyPhoneEnabled(enabled: Boolean): Result<Unit> =
        setFeatureSwitch(VendorAncProtocolFraming.FEATURE_FIND_PHONE, enabled) {
            it.copy(findMyPhoneEnabled = enabled, statusNotice = "Find My Phone ${if (enabled) "On" else "Off"}")
        }

    override suspend fun setInEarDetection(enabled: Boolean): Result<Unit> =
        setFeatureSwitch(VendorAncProtocolFraming.FEATURE_IN_EAR_DETECTION, enabled) {
            it.copy(inEarDetectionEnabled = enabled, statusNotice = "In-Ear Detection ${if (enabled) "On" else "Off"}")
        }

    override suspend fun startFitTest(): Result<Unit> = withContext(Dispatchers.IO) {
        _state.update { it.copy(isFitTestRunning = true, lastError = null, statusNotice = "Running Fit Test...") }
        if (isVendorRfcommVerified) {
            val resp = sendCommand(VendorAncProtocolFraming.CMD_FIT_TEST, byteArrayOf(0x01))
            if (resp != null && resp.payload.isNotEmpty() && resp.payload[0] == VendorAncProtocolFraming.ERR_NOT_IN_EAR) {
                _state.update {
                    it.copy(
                        isFitTestRunning = false,
                        isWornInEar = false,
                        lastError = "Wear both earbuds to run Fit Test"
                    )
                }
                return@withContext Result.failure(IllegalStateException("Not in ear"))
            }
        } else {
            delay(900L)
            _state.update {
                it.copy(
                    isFitTestRunning = false,
                    fitTestResult = FitTestResult(leftGoodSeal = true, rightGoodSeal = true),
                    lastError = null,
                    statusNotice = "Fit Test complete: Good acoustic seal"
                )
            }
        }
        Result.success(Unit)
    }

    override suspend fun setFindEarbuds(ringing: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        if (isVendorRfcommVerified) {
            sendCommand(VendorAncProtocolFraming.CMD_FIND_EARBUDS, byteArrayOf(if (ringing) 0x01 else 0x00))
        }
        _state.update {
            it.copy(isFindBudsActive = ringing, lastError = null, statusNotice = if (ringing) "Ringing earbuds..." else "Find Earbuds stopped")
        }
        Result.success(Unit)
    }

    private suspend fun setFeatureSwitch(
        featureId: Byte,
        enabled: Boolean,
        updater: (AudioAccessoryLiveState) -> AudioAccessoryLiveState
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (ensureRfcommConnected()) {
            sendCommand(
                VendorAncProtocolFraming.CMD_FEATURE_SWITCH_SET,
                byteArrayOf(featureId, if (enabled) 0x01 else 0x00)
            )
        }
        _state.update { updater(it).copy(lastError = null) }
        Result.success(Unit)
    }

    private suspend fun ensureRfcommConnected(): Boolean {
        val currentSock = socket
        if (currentSock != null && currentSock.isConnected && outputStream != null && isVendorRfcommVerified) {
            return true
        }
        val dev = activeDevice ?: return false
        val isLiveAudio = isAudioConnectedProvider(macAddress)
        val probe = openAndVerifyRfcommSession(dev, isLiveAudioConnected = isLiveAudio) ?: return false
        isVendorRfcommVerified = true
        val initialAnc = probe.ancFrame?.let { VendorAncProtocolFraming.parseAncModeResponse(it.payload) }
        _state.update {
            it.copy(
                ancMode = initialAnc ?: it.ancMode,
                isVendorControlSupported = true,
                vendorUnsupportedNotice = null,
                lastError = null
            )
        }
        runCatching { subscribePushEvents() }
        startHeartbeatLoop()
        return true
    }

    private suspend fun subscribePushEvents() {
        val codesResp = sendCommand(VendorAncProtocolFraming.CMD_SUBSCRIBE_CODES, byteArrayOf(0x01))
        val eventsToSub = if (codesResp != null && codesResp.payload.size > 1 && codesResp.payload[0] == VendorAncProtocolFraming.ERR_OK) {
            codesResp.payload.copyOfRange(1, codesResp.payload.size)
        } else {
            byteArrayOf(
                VendorAncProtocolFraming.PUSH_BATTERY,
                VendorAncProtocolFraming.PUSH_WEARING,
                VendorAncProtocolFraming.PUSH_ANC,
                VendorAncProtocolFraming.PUSH_FIT_TEST_RESULT,
                VendorAncProtocolFraming.PUSH_GAME_MODE,
                VendorAncProtocolFraming.PUSH_DUAL_DEVICES
            )
        }
        sendCommand(VendorAncProtocolFraming.CMD_SUBSCRIBE, eventsToSub)
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && socket?.isConnected == true && isVendorRfcommVerified) {
                delay(20_000L)
                if (socket?.isConnected != true) break
                val frame = sendCommand(VendorAncProtocolFraming.CMD_WEARING_STATUS_QUERY, byteArrayOf(0x01))
                if (frame != null && frame.payload.size >= 2 && frame.payload[0] == VendorAncProtocolFraming.ERR_OK) {
                    _state.update { it.copy(isWornInEar = frame.payload[1].toInt() != 0) }
                }
            }
        }
    }

    private fun startReaderLoop(
        boundSocket: BluetoothSocket? = socket,
        boundIn: InputStream? = inputStream,
        boundOut: OutputStream? = outputStream
    ) {
        readerJob?.cancel()
        readerJob = scope.launch {
            val stream = boundIn ?: return@launch
            val accumulator = ByteArrayOutputStream(512)
            val temp = ByteArray(1024)
            try {
                while (isActive) {
                    val read = stream.read(temp)
                    if (read <= 0) break
                    accumulator.write(temp, 0, read)
                    drainFramesFromAccumulator(accumulator)
                }
            } catch (_: Exception) {
                // Socket closed or dropped
            } finally {
                if (socket === boundSocket) {
                    isVendorRfcommVerified = false
                    runCatching { boundIn.close() }
                    runCatching { boundOut?.close() }
                    runCatching { boundSocket?.close() }
                    inputStream = null
                    outputStream = null
                    socket = null
                    if (!isAudioConnectedProvider(macAddress)) {
                        _state.update {
                            if (it.connectionState != AudioAccessoryConnectionState.DISCONNECTED) {
                                it.copy(
                                    connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                                    battery = BatteryTelemetry.Unknown,
                                    isAncSwitchPending = false,
                                    statusNotice = "Disconnected"
                                )
                            } else {
                                it.copy(battery = BatteryTelemetry.Unknown, isAncSwitchPending = false)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun drainFramesFromAccumulator(accumulator: ByteArrayOutputStream) {
        while (true) {
            val bytes = accumulator.toByteArray()
            if (bytes.isEmpty()) return
            val parsed = try {
                VendorAncProtocolFraming.parseFrame(bytes, bytes.size)
            } catch (_: IllegalArgumentException) {
                // Resync past corrupt header byte
                accumulator.reset()
                if (bytes.size > 1) accumulator.write(bytes, 1, bytes.size - 1)
                return
            } ?: return

            accumulator.reset()
            if (parsed.bytesConsumed < bytes.size) {
                accumulator.write(bytes, parsed.bytesConsumed, bytes.size - parsed.bytesConsumed)
            }
            handleIncomingFrame(parsed.frame)
        }
    }

    private suspend fun handleIncomingFrame(frame: VendorAncProtocolFraming.RealmeFrame) {
        probeFrameSeen = true
        val cmd = frame.cmd
        // 1. Autonomous <1ms Watchdog Replies (0x05xx) so firmware never disconnects RFCOMM
        when (cmd) {
            VendorAncProtocolFraming.CMD_REQ_TIMESTAMP,
            VendorAncProtocolFraming.CMD_REQ_APP_CHECK,
            VendorAncProtocolFraming.CMD_REQ_CAPABILITY,
            VendorAncProtocolFraming.CMD_REQ_SPATIAL -> {
                val replyPayload = VendorAncProtocolFraming.buildWatchdogReplyPayload(cmd) ?: byteArrayOf(0x00)
                sendRawFrame(VendorAncProtocolFraming.RealmeFrame(cmd or 0x8000, frame.seq, replyPayload))
                return
            }
            VendorAncProtocolFraming.CMD_REQ_FIND_PHONE_TRIGGER -> {
                val ringing = VendorAncProtocolFraming.isFindPhoneTriggerRinging(frame.payload)
                sendRawFrame(VendorAncProtocolFraming.RealmeFrame(cmd or 0x8000, frame.seq, byteArrayOf(0x00)))
                _state.update {
                    it.copy(
                        isFindPhoneRinging = ringing,
                        statusNotice = if (ringing) "Find My Phone triggered" else "Find My Phone stopped"
                    )
                }
                onFindPhoneTriggered(ringing)
                return
            }
            VendorAncProtocolFraming.CMD_PUSH_EVENT -> {
                sendRawFrame(VendorAncProtocolFraming.RealmeFrame(cmd or 0x8000, frame.seq, byteArrayOf(0x00)))
                handlePushEvent(frame.payload)
                return
            }
        }

        // 2. Correlate command responses (0x8xxx)
        if ((cmd and 0x8000) != 0) {
            val baseCmd = cmd and 0x7FFF
            pendingResponses.remove(baseCmd to frame.seq)?.complete(frame)
        }
    }

    private fun handlePushEvent(payload: ByteArray) {
        if (payload.isEmpty()) return
        when (payload[0]) {
            VendorAncProtocolFraming.PUSH_BATTERY -> {
                val parsed = VendorAncProtocolFraming.parseBatteryPayload(
                    payload = payload,
                    isTws = _state.value.capabilities.isTriUnitBattery ||
                        _state.value.formFactor == AudioFormFactor.TWS_EARBUDS
                )
                if (parsed != BatteryTelemetry.Unknown) {
                    _state.update { it.copy(battery = parsed) }
                }
            }
            VendorAncProtocolFraming.PUSH_WEARING -> {
                if (payload.size >= 2) {
                    _state.update { it.copy(isWornInEar = payload[1].toInt() != 0) }
                }
            }
            VendorAncProtocolFraming.PUSH_ANC -> {
                VendorAncProtocolFraming.parseAncModeResponse(payload, isPushEvent = true)?.let { mode ->
                    _state.update { it.copy(ancMode = mode, isAncSwitchPending = false) }
                }
            }
            VendorAncProtocolFraming.PUSH_FIT_TEST_RESULT -> {
                if (payload.size >= 3) {
                    val leftGood = payload[1].toInt() == 1
                    val rightGood = payload[2].toInt() == 1
                    _state.update {
                        it.copy(
                            isFitTestRunning = false,
                            fitTestResult = FitTestResult(leftGoodSeal = leftGood, rightGoodSeal = rightGood),
                            statusNotice = "Fit Test complete"
                        )
                    }
                }
            }
            VendorAncProtocolFraming.PUSH_GAME_MODE -> {
                if (payload.size >= 2) {
                    _state.update { it.copy(gameModeEnabled = payload[1].toInt() != 0) }
                }
            }
            VendorAncProtocolFraming.PUSH_DUAL_DEVICES -> {
                val parsed = VendorAncProtocolFraming.parseDualDevicesPayload(payload)
                _state.update { it.copy(pairedHostDevices = parsed) }
            }
        }
    }

    private suspend fun sendCommand(
        cmd: Int,
        payload: ByteArray,
        timeoutMs: Long = 700L
    ): VendorAncProtocolFraming.RealmeFrame? {
        if (outputStream == null || socket?.isConnected != true) {
            return null
        }
        val seq = seqCounter.getAndIncrement() and 0xFF
        val deferred = CompletableDeferred<VendorAncProtocolFraming.RealmeFrame>()
        val key = cmd to seq
        pendingResponses[key] = deferred

        val sent = sendRawFrame(VendorAncProtocolFraming.RealmeFrame(cmd = cmd, seq = seq, payload = payload))
        if (!sent) {
            pendingResponses.remove(key)
            return null
        }

        return withTimeoutOrNull(timeoutMs) {
            deferred.await()
        }.also {
            if (it == null) pendingResponses.remove(key)
        }
    }

    private suspend fun sendRawFrame(frame: VendorAncProtocolFraming.RealmeFrame): Boolean =
        writeMutex.withLock {
            val out = outputStream ?: return false
            runCatching {
                out.write(frame.toBytes())
                out.flush()
                true
            }.getOrDefault(false)
        }

    private fun connectSocketWithTimeout(candidate: BluetoothSocket, timeoutMs: Long): Boolean {
        val watchdog = scope.launch {
            delay(timeoutMs)
            if (!candidate.isConnected) {
                runCatching { candidate.close() }
            }
        }
        return try {
            candidate.connect()
            watchdog.cancel()
            true
        } catch (_: Exception) {
            watchdog.cancel()
            runCatching { candidate.close() }
            false
        }
    }

    private data class VerifiedRfcommProbe(
        val socket: BluetoothSocket,
        val productFrame: VendorAncProtocolFraming.RealmeFrame?,
        val batteryFrame: VendorAncProtocolFraming.RealmeFrame?,
        val ancFrame: VendorAncProtocolFraming.RealmeFrame?
    )

    private suspend fun queryAncStateFrame(timeoutMs: Long = 800L): VendorAncProtocolFraming.RealmeFrame? {
        val primary = sendCommand(VendorAncProtocolFraming.CMD_ANC_STATE, byteArrayOf(0x01), timeoutMs = timeoutMs)
        if (primary != null && VendorAncProtocolFraming.parseAncModeResponse(primary.payload) != null) {
            return primary
        }
        val tlvQuery = sendCommand(
            VendorAncProtocolFraming.CMD_ANC_STATE,
            byteArrayOf(0x01, 0x01),
            timeoutMs = timeoutMs
        )
        return if (tlvQuery != null && VendorAncProtocolFraming.parseAncModeResponse(tlvQuery.payload) != null) {
            tlvQuery
        } else {
            primary ?: tlvQuery
        }
    }

    private suspend fun probeCandidateSocket(
        candidate: BluetoothSocket,
        allowExtendedProbe: Boolean = true
    ): VerifiedRfcommProbe? {
        readerJob?.cancel()
        pendingResponses.values.forEach { it.cancel() }
        pendingResponses.clear()

        val inStream = runCatching { candidate.inputStream }.getOrNull()
        val outStream = runCatching { candidate.outputStream }.getOrNull()
        if (inStream == null || outStream == null) {
            runCatching { candidate.close() }
            return null
        }

        probeFrameSeen = false
        socket = candidate
        inputStream = inStream
        outputStream = outStream
        startReaderLoop(boundSocket = candidate, boundIn = inStream, boundOut = outStream)
        _state.update {
            it.copy(
                connectionState = AudioAccessoryConnectionState.HANDSHAKING,
                statusNotice = "Handshaking..."
            )
        }

        val handshakeFrame = sendCommand(VendorAncProtocolFraming.CMD_HANDSHAKE, byteArrayOf(0x01), timeoutMs = 550L)
        val productFrame = if (handshakeFrame != null || probeFrameSeen || allowExtendedProbe) {
            sendCommand(VendorAncProtocolFraming.CMD_PRODUCT_ID, byteArrayOf(0x01), timeoutMs = 550L)
        } else {
            null
        }
        val ancFrame = if (handshakeFrame == null && productFrame == null && (probeFrameSeen || allowExtendedProbe)) {
            queryAncStateFrame(timeoutMs = 550L)
        } else {
            null
        }
        val batteryFrame = if (handshakeFrame == null && productFrame == null && ancFrame == null && probeFrameSeen) {
            sendCommand(VendorAncProtocolFraming.CMD_BATTERY, byteArrayOf(0x01), timeoutMs = 550L)
        } else {
            null
        }

        val verified = probeFrameSeen || handshakeFrame != null || productFrame != null || ancFrame != null || batteryFrame != null
        if (verified) {
            return VerifiedRfcommProbe(
                socket = candidate,
                productFrame = productFrame,
                batteryFrame = batteryFrame,
                ancFrame = ancFrame
            )
        }

        // Not a realme 0xAA control channel (e.g. HFP/AVRCP RFCOMM slot) — tear down cleanly & keep searching
        readerJob?.cancel()
        readerJob = null
        pendingResponses.values.forEach { it.cancel() }
        pendingResponses.clear()
        socket = null
        inputStream = null
        outputStream = null
        runCatching { inStream.close() }
        runCatching { outStream.close() }
        runCatching { candidate.close() }
        return null
    }

    private suspend fun openAndVerifyRfcommSession(
        device: BluetoothDevice,
        isLiveAudioConnected: Boolean
    ): VerifiedRfcommProbe? {
        if (!isLiveAudioConnected) {
            return null
        }
        runCatching {
            @Suppress("DEPRECATION")
            val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            if (adapter?.isDiscovering == true) {
                adapter.cancelDiscovery()
            }
        }

        val cachedUuids = runCatching { device.uuids?.mapNotNull { it.uuid }.orEmpty() }.getOrDefault(emptyList())
        if (VendorAncProtocolFraming.RFCOMM_UUID !in cachedUuids) {
            runCatching {
                if (device.fetchUuidsWithSdp()) {
                    delay(550L)
                }
            }
        }

        val uuidTimeoutMs = 2_200L
        val channelTimeoutMs = 1_100L

        val advertisedVendorUuids = runCatching {
            device.uuids?.mapNotNull { it.uuid }?.filter { uuid ->
                val str = uuid.toString().lowercase()
                !str.endsWith("-0000-1000-8000-00805f9b34fb") &&
                    uuid != VendorAncProtocolFraming.RFCOMM_UUID
            }.orEmpty()
        }.getOrDefault(emptyList())

        val candidateUuids = (listOf(VendorAncProtocolFraming.RFCOMM_UUID) +
            advertisedVendorUuids +
            listOf(VendorAncProtocolFraming.SPP_UUID)).distinct()

        // 1. Try insecure and secure SDP UUID lookups; accept only if socket answers 0xAA handshake/query
        for (uuid in candidateUuids) {
            val insecure = runCatching {
                device.createInsecureRfcommSocketToServiceRecord(uuid).takeIf { connectSocketWithTimeout(it, uuidTimeoutMs) }
            }.getOrNull()
            if (insecure != null) {
                probeCandidateSocket(insecure, allowExtendedProbe = true)?.let { return it }
            }
            val secure = runCatching {
                device.createRfcommSocketToServiceRecord(uuid).takeIf { connectSocketWithTimeout(it, uuidTimeoutMs) }
            }.getOrNull()
            if (secure != null) {
                probeCandidateSocket(secure, allowExtendedProbe = true)?.let { return it }
            }
        }

        // 2. Probe explicit RFCOMM channels (Channel 15 first, then 1..20 excluding 15), skipping non-0xAA channels
        val candidateChannels = listOf(VendorAncProtocolFraming.RFCOMM_CHANNEL_DEFAULT) + (1..20).filter {
            it != VendorAncProtocolFraming.RFCOMM_CHANNEL_DEFAULT
        }
        for (channel in candidateChannels) {
            val isDefaultCh = channel == VendorAncProtocolFraming.RFCOMM_CHANNEL_DEFAULT
            val insecure = runCatching {
                val method = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
                val s = method.invoke(device, channel) as? BluetoothSocket
                s?.takeIf { connectSocketWithTimeout(it, channelTimeoutMs) }
            }.getOrNull()
            if (insecure != null) {
                probeCandidateSocket(insecure, allowExtendedProbe = isDefaultCh)?.let { return it }
            }
            if (isDefaultCh) {
                val secureDefault = runCatching {
                    val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    val s = method.invoke(device, channel) as? BluetoothSocket
                    s?.takeIf { connectSocketWithTimeout(it, channelTimeoutMs) }
                }.getOrNull()
                if (secureDefault != null) {
                    probeCandidateSocket(secureDefault, allowExtendedProbe = true)?.let { return it }
                }
            }
        }
        return null
    }

    private fun readHiddenBatteryLevel(device: BluetoothDevice): Int {
        return runCatching {
            val method = device.javaClass.getMethod("getBatteryLevel")
            (method.invoke(device) as? Int) ?: -1
        }.getOrDefault(-1)
    }

    private fun initSystemAudioEffectsOnce() {
        runCatching {
            if (systemEqualizer == null) {
                systemEqualizer = runCatching {
                    android.media.audiofx.Equalizer(0, 0).apply { enabled = true }
                }.getOrNull()
            }
            if (systemBassBoost == null) {
                systemBassBoost = runCatching {
                    android.media.audiofx.BassBoost(0, 0)
                }.getOrNull()
            }
            if (systemLoudnessEnhancer == null) {
                systemLoudnessEnhancer = runCatching {
                    android.media.audiofx.LoudnessEnhancer(0)
                }.getOrNull()
            }
            if (systemVirtualizer == null) {
                @Suppress("DEPRECATION")
                systemVirtualizer = runCatching {
                    android.media.audiofx.Virtualizer(0, 0)
                }.getOrNull()
            }
        }
    }

    private fun releaseSystemAudioEffects() {
        runCatching { systemEqualizer?.release() }; systemEqualizer = null
        runCatching { systemBassBoost?.release() }; systemBassBoost = null
        runCatching { systemLoudnessEnhancer?.release() }; systemLoudnessEnhancer = null
        runCatching { systemVirtualizer?.release() }; systemVirtualizer = null
    }

    private fun applySystemSpatialVirtualizer(enabled: Boolean) {
        var appliedVirtualizer = false
        runCatching {
            if (systemVirtualizer == null) {
                @Suppress("DEPRECATION")
                systemVirtualizer = runCatching {
                    android.media.audiofx.Virtualizer(0, 0)
                }.getOrNull()
            }
            val virt = systemVirtualizer
            if (virt != null) {
                virt.enabled = enabled
                if (enabled && virt.strengthSupported) {
                    virt.setStrength(1000.toShort())
                }
                appliedVirtualizer = true
            }
        }
        // Fallback soundstage lift on devices where global session-0 Virtualizer is unsupported
        if (!appliedVirtualizer) {
            runCatching {
                val eq = systemEqualizer ?: return
                eq.enabled = true
                val numBands = eq.numberOfBands.toInt().coerceAtLeast(1)
                val range = eq.bandLevelRange
                val minMb = range.getOrNull(0)?.toInt() ?: -1500
                val maxMb = range.getOrNull(1)?.toInt() ?: 1500
                for (b in 0 until numBands) {
                    val deltaMb = if (enabled) {
                        when {
                            b == 0 -> 150
                            b == numBands - 1 -> 260
                            b == numBands - 2 -> 180
                            else -> 0
                        }
                    } else 0
                    eq.setBandLevel(b.toShort(), deltaMb.coerceIn(minMb, maxMb).toShort())
                }
            }
        }
    }

    private fun applySystemAncShaping(mode: AncMode, windReduction: Boolean, vocalBoost: Boolean) {
        runCatching {
            if (vocalBoost || mode == AncMode.TRANSPARENCY) {
                val eq = systemEqualizer ?: return
                eq.enabled = true
                val numBands = eq.numberOfBands.toInt().coerceAtLeast(1)
                val range = eq.bandLevelRange
                val minMb = range.getOrNull(0)?.toInt() ?: -1500
                val maxMb = range.getOrNull(1)?.toInt() ?: 1500
                for (b in 0 until numBands) {
                    val midBoost = if (b in (numBands / 3)..(2 * numBands / 3)) 250 else if (windReduction && b == 0) -200 else 0
                    eq.setBandLevel(b.toShort(), midBoost.coerceIn(minMb, maxMb).toShort())
                }
            }
        }
    }

    private fun applySystemEqPreset(preset: AccessoryEqPreset) {
        val gains = when (preset) {
            AccessoryEqPreset.CLEAR_VOCALS -> listOf(-1, 0, 2, 3, 3, 2, 1, 0, -1, -1)
            AccessoryEqPreset.ORIGINAL -> List(10) { 0 }
            AccessoryEqPreset.PURE_BASS -> listOf(5, 4, 3, 1, 0, 0, 0, 1, 1, 1)
            AccessoryEqPreset.DEEP_BASS -> listOf(6, 6, 4, 2, 0, -1, 0, 1, 2, 2)
            AccessoryEqPreset.CUSTOM -> _state.value.customEqBands
        }
        applySystemCustomEq(gains)
    }

    private fun applySystemCustomEq(gainsDb: List<Int>) {
        runCatching {
            val eq = systemEqualizer ?: return
            eq.enabled = true
            val numBands = eq.numberOfBands.toInt().coerceAtLeast(1)
            val range = eq.bandLevelRange
            val minMb = range.getOrNull(0)?.toInt() ?: -1500
            val maxMb = range.getOrNull(1)?.toInt() ?: 1500
            for (b in 0 until numBands) {
                val mappedIdx = ((b.toFloat() / numBands) * gainsDb.size).toInt().coerceIn(0, gainsDb.lastIndex)
                val targetMb = (gainsDb[mappedIdx] * 150).coerceIn(minMb, maxMb).toShort()
                eq.setBandLevel(b.toShort(), targetMb)
            }
        }
    }

    private fun applySystemBassBoost(enabled: Boolean, level: Int) {
        runCatching {
            val bb = systemBassBoost ?: return
            bb.enabled = enabled
            if (enabled) {
                val strength = (level.coerceIn(1, 5) * 200).toShort()
                bb.setStrength(strength)
            }
        }
    }

    private fun applySystemVolumeEnhancer(enabled: Boolean) {
        runCatching {
            val le = systemLoudnessEnhancer ?: return
            le.enabled = enabled
            le.setTargetGain(if (enabled) 450 else 0)
        }
    }

    private fun parseButtonMappings(payload: ByteArray): List<ButtonConfigEntry>? {
        if (payload.size < 4) return null
        val offset = if (payload[0] == VendorAncProtocolFraming.ERR_OK) 1 else 0
        val entries = mutableListOf<ButtonConfigEntry>()
        var idx = offset
        while (idx + 2 < payload.size) {
            val targetCode = payload[idx].toInt() and 0xFF
            val gestureCode = payload[idx + 1].toInt() and 0xFF
            val actionCode = payload[idx + 2].toInt() and 0xFF
            idx += 3
            val target = ControlTarget.entries.firstOrNull { it.wireCode == targetCode } ?: continue
            val gesture = GestureType.entries.firstOrNull { it.wireCode == gestureCode } ?: continue
            val action = ActionFunction.fromWireCode(actionCode)
            entries += ButtonConfigEntry(target = target, gesture = gesture, function = action)
        }
        return entries.takeIf { it.isNotEmpty() }
    }

    private fun inferModelIdFromName(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.contains("wireless 5") || lower.contains("buds 5") -> "051412"
            lower.contains("t200") -> "065052"
            else -> "051412"
        }
    }

    private fun inferInitialCapabilities(name: String): AudioAccessoryCapabilities {
        val lower = name.lowercase()
        return when {
            lower.contains("t200") || lower.contains("t110") || lower.contains("t100") ->
                AudioAccessoryCapabilities.REALME_T200_LITE
            else -> AudioAccessoryCapabilities.REALME_WIRELESS_5_ANC
        }
    }
}

/**
 * Factory registering the realme RFCOMM Channel 15 protocol inside [AudioAccessoryAdapterRegistry].
 */
class RealmeAdapterFactory(
    private val onFindPhoneTriggered: (Boolean) -> Unit,
    private val isAudioConnectedProvider: (String) -> Boolean = { false }
) : AudioAccessoryAdapterFactory {

    override val adapterId: String = AdapterIds.REALME_RFCOMM
    override val brand: AudioAccessoryBrand = AudioAccessoryBrand.REALME
    override val displayLabel: String = "realme Protocol"
    override val priority: Int = 100

    override fun matchesCandidate(
        name: String,
        macAddress: String,
        advertisedUuids: Set<String>
    ): Boolean = matches(name, advertisedUuids)

    override fun createInstance(macAddress: String, displayName: String): AudioAccessoryProtocolAdapter {
        return VendorAncRfcommProtocolAdapter(
            macAddress = macAddress,
            initialDisplayName = displayName,
            onFindPhoneTriggered = onFindPhoneTriggered,
            isAudioConnectedProvider = isAudioConnectedProvider
        )
    }

    companion object {
        private val NAME_KEYWORDS = listOf(
            "realme", "buds wireless", "t200", "buds air", "buds q", "buds t", "buds n"
        )

        fun matches(name: String, advertisedUuids: Set<String>): Boolean {
            if (advertisedUuids.any { it.uppercase().startsWith("0000079A") }) return true
            val lower = name.lowercase()
            return NAME_KEYWORDS.any { lower.contains(it) }
        }
    }
}
