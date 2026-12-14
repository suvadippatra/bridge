package com.omni.bridge.audioaccessory

import android.content.Context
import android.media.Ringtone
import android.media.RingtoneManager
import com.omni.bridge.HeadphoneMultipointController
import com.omni.bridge.data.BridgeSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Orchestrates Bluetooth-only audio accessory discovery, persistence, Pluggable Multi-Brand
 * Protocol Adapter lifecycles, Find-My-Phone alert audio, and live StateFlow telemetry.
 */
class AudioAccessoryCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settingsStore: BridgeSettingsStore,
    private val headphoneControllerProvider: () -> HeadphoneMultipointController?
) {
    private var activeFindPhoneRingtone: Ringtone? = null

    val registry: AudioAccessoryAdapterRegistry = AudioAccessoryAdapterRegistry(
        factories = listOf(
            RealmeAdapterFactory(
                onFindPhoneTriggered = { ringing -> handleFindMyPhoneAlert(ringing) },
                isAudioConnectedProvider = { mac -> detector.isDeviceAudioConnected(mac) }
            ),
            GenericBluetoothAdapterFactory(
                context = context.applicationContext,
                headphoneControllerProvider = headphoneControllerProvider
            )
        )
    )

    val detector: BluetoothAudioDetector = BluetoothAudioDetector(
        context = context.applicationContext,
        registry = registry,
        savedMacsProvider = { settingsStore.savedAudioAccessories.value.map { it.macAddress }.toSet() },
        onAudioConnectionChanged = { mac, isConnected ->
            val normalized = mac.uppercase()
            scope.launch(Dispatchers.IO) {
                if (isConnected) {
                    val isSaved = settingsStore.savedAudioAccessories.value.any {
                        it.macAddress.equals(normalized, ignoreCase = true)
                    }
                    if (isSaved) {
                        connectAccessory(normalized)
                    } else {
                        val candidate = detector.candidates.value.firstOrNull {
                            it.macAddress.equals(normalized, ignoreCase = true)
                        }
                        if (candidate != null) {
                            autoRegisterConnectedCandidateIfNeeded(candidate)
                        }
                    }
                } else {
                    val isSaved = settingsStore.savedAudioAccessories.value.any {
                        it.macAddress.equals(normalized, ignoreCase = true)
                    }
                    if (isSaved) {
                        clearDisconnectedAccessoryState(normalized)
                    }
                }
            }
        }
    )

    private val activeAdapters = ConcurrentHashMap<String, AudioAccessoryProtocolAdapter>()
    private val adapterObserverJobs = ConcurrentHashMap<String, Job>()
    private val reconnectJobs = ConcurrentHashMap<String, Job>()
    private val userDisconnectedMacs = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private var collectorsJob: Job? = null

    private val _uiState = MutableStateFlow(
        AudioAccessoryHubUiState(
            savedAccessories = settingsStore.savedAudioAccessories.value,
            reservedFutureAdapters = registry.reservedFutureSlots
        )
    )
    val uiState: StateFlow<AudioAccessoryHubUiState> = _uiState.asStateFlow()

    fun start() {
        detector.start()
        collectorsJob?.cancel()
        collectorsJob = scope.launch {
            launch {
                detector.isScanning.collect { scanning ->
                    _uiState.update { it.copy(isScanning = scanning) }
                }
            }
            launch {
                detector.candidates.collect { candidates ->
                    _uiState.update { it.copy(detectedCandidates = candidates) }
                    val candidateByMac = candidates.associateBy { it.macAddress.uppercase() }
                    // Automatically detect & register currently connected Bluetooth audio headsets
                    candidates.filter { it.isAudioConnected }.forEach { connectedCandidate ->
                        autoRegisterConnectedCandidateIfNeeded(connectedCandidate)
                    }
                    settingsStore.savedAudioAccessories.value.forEach { saved ->
                        val mac = saved.macAddress.uppercase()
                        val cand = candidateByMac[mac]
                        val liveConn = _uiState.value.liveStatesByMac[mac]?.connectionState
                        if (cand != null && !cand.isAudioConnected &&
                            (liveConn == AudioAccessoryConnectionState.CONNECTED || liveConn == AudioAccessoryConnectionState.CONNECTING)
                        ) {
                            scope.launch(Dispatchers.IO) { clearDisconnectedAccessoryState(mac) }
                        } else if (cand != null && cand.isAudioConnected &&
                            saved.autoReconnect &&
                            !userDisconnectedMacs.contains(mac) &&
                            (liveConn == null || liveConn == AudioAccessoryConnectionState.DISCONNECTED) &&
                            !activeAdapters.containsKey(mac)
                        ) {
                            scope.launch(Dispatchers.IO) { connectAccessory(mac) }
                        }
                    }
                }
            }
            launch {
                settingsStore.savedAudioAccessories.collect { saved ->
                    syncInitialLiveStates(saved)
                    _uiState.update { it.copy(savedAccessories = saved) }
                    detector.refreshBondedCandidates()
                }
            }
        }

        // Auto-connect any saved accessory already linked over A2DP/HFP
        scope.launch(Dispatchers.IO) {
            settingsStore.savedAudioAccessories.value
                .filter { it.autoReconnect }
                .forEach { saved ->
                    val candidate = detector.candidates.value.firstOrNull {
                        it.macAddress.equals(saved.macAddress, ignoreCase = true)
                    }
                    if (candidate?.isAudioConnected == true) {
                        connectAccessory(saved.macAddress)
                    }
                }
        }
    }

    fun stop() {
        stopFindMyPhoneAlert()
        collectorsJob?.cancel()
        collectorsJob = null
        detector.stop()
        reconnectJobs.values.forEach { it.cancel() }
        reconnectJobs.clear()
        adapterObserverJobs.values.forEach { it.cancel() }
        adapterObserverJobs.clear()
        val adapters = activeAdapters.values.toList()
        activeAdapters.clear()
        scope.launch(Dispatchers.IO) {
            adapters.forEach { runCatching { it.disconnect() } }
        }
    }

    fun startBluetoothAudioScan(): Boolean = detector.startScan()

    fun stopBluetoothAudioScan() = detector.stopScan()

    fun refreshDetectedAccessories() = detector.refreshBondedCandidates()

    fun addBluetoothAudioAccessory(candidate: BluetoothAudioCandidate): SavedAudioAccessory {
        val saved = SavedAudioAccessory(
            macAddress = candidate.macAddress.uppercase(),
            displayName = candidate.name,
            formFactor = candidate.formFactor,
            brand = candidate.brand,
            adapterId = candidate.matchedAdapterId
        )
        settingsStore.saveAudioAccessory(saved)
        detector.refreshBondedCandidates()
        scope.launch(Dispatchers.IO) {
            connectAccessory(saved.macAddress)
        }
        return saved
    }

    private fun autoRegisterConnectedCandidateIfNeeded(candidate: BluetoothAudioCandidate) {
        val mac = candidate.macAddress.uppercase()
        if (userDisconnectedMacs.contains(mac)) return
        val normalizedNewName = candidate.name.trim()
            .removePrefix("LE-").removePrefix("le-")
            .removePrefix("BLE-").removePrefix("ble-")
            .trim()
            .lowercase()
        val alreadyExists = settingsStore.savedAudioAccessories.value.any { existing ->
            existing.macAddress.equals(mac, ignoreCase = true) ||
                (normalizedNewName.isNotBlank() && existing.displayName.trim()
                    .removePrefix("LE-").removePrefix("le-")
                    .removePrefix("BLE-").removePrefix("ble-")
                    .trim()
                    .lowercase() == normalizedNewName)
        }
        if (!alreadyExists) {
            addBluetoothAudioAccessory(candidate)
        }
    }

    fun removeAudioAccessory(macAddress: String) {
        val normalized = macAddress.uppercase()
        scope.launch(Dispatchers.IO) {
            disconnectAccessory(normalized)
        }
        settingsStore.removeAudioAccessory(normalized)
        _uiState.update { state ->
            state.copy(
                liveStatesByMac = state.liveStatesByMac - normalized,
                selectedAccessoryMac = if (state.selectedAccessoryMac.equals(normalized, ignoreCase = true)) {
                    null
                } else {
                    state.selectedAccessoryMac
                }
            )
        }
        detector.refreshBondedCandidates()
    }

    fun renameAudioAccessory(macAddress: String, newAlias: String) {
        val normalized = macAddress.uppercase()
        settingsStore.renameAudioAccessory(normalized, newAlias)
        _uiState.update { state ->
            val current = state.liveStatesByMac[normalized] ?: return@update state
            val clean = newAlias.trim()
            state.copy(
                liveStatesByMac = state.liveStatesByMac + (normalized to current.copy(
                    displayName = clean.ifBlank { current.displayName }
                ))
            )
        }
    }

    fun selectAccessory(macAddress: String?) {
        val normalized = macAddress?.uppercase()
        _uiState.update { it.copy(selectedAccessoryMac = normalized) }
        if (normalized != null) {
            val isLiveConnected = detector.isDeviceAudioConnected(normalized)
            if (!isLiveConnected) {
                reconnectJobs.remove(normalized)?.cancel()
                _uiState.update { state ->
                    val prev = state.liveStatesByMac[normalized] ?: return@update state
                    state.copy(
                        liveStatesByMac = state.liveStatesByMac + (normalized to prev.copy(
                            connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                            battery = BatteryTelemetry.Unknown,
                            isAncSwitchPending = false,
                            capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                            isVendorControlSupported = false,
                            vendorUnsupportedNotice = null,
                            lastError = null,
                            statusNotice = "Disconnected"
                        ))
                    )
                }
                return
            }
            val currentState = _uiState.value.liveStatesByMac[normalized]?.connectionState
            if (currentState == null || currentState == AudioAccessoryConnectionState.DISCONNECTED) {
                scope.launch(Dispatchers.IO) {
                    connectAccessory(normalized)
                }
            }
        }
    }

    suspend fun connectAccessory(macAddress: String): Result<Unit> =
        connectAccessoryInternal(macAddress, cancelExistingReconnect = true)

    private suspend fun connectAccessoryInternal(
        macAddress: String,
        cancelExistingReconnect: Boolean
    ): Result<Unit> {
        val normalized = macAddress.uppercase()
        userDisconnectedMacs.remove(normalized)
        if (cancelExistingReconnect) {
            reconnectJobs.remove(normalized)?.cancel()
        }
        val saved = settingsStore.savedAudioAccessories.value.firstOrNull {
            it.macAddress.equals(normalized, ignoreCase = true)
        } ?: return Result.failure(IllegalArgumentException("Accessory not saved"))

        val btDevice = detector.resolveRemoteDevice(normalized)
            ?: return Result.failure(IllegalStateException("Bluetooth device unavailable"))

        if (!detector.isDeviceAudioConnected(normalized)) {
            _uiState.update { state ->
                val prev = state.liveStatesByMac[normalized] ?: return@update state
                state.copy(
                    liveStatesByMac = state.liveStatesByMac + (normalized to prev.copy(
                        connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                        battery = BatteryTelemetry.Unknown,
                        isAncSwitchPending = false,
                        capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                        isVendorControlSupported = false,
                        vendorUnsupportedNotice = null,
                        lastError = "Headset is disconnected. Connect it via Bluetooth first.",
                        statusNotice = "Disconnected"
                    ))
                )
            }
            return Result.failure(IllegalStateException("Headset is not connected over Bluetooth audio"))
        }

        val adapter = activeAdapters.getOrPut(normalized) {
            registry.createAdapter(
                adapterId = saved.adapterId,
                macAddress = normalized,
                displayName = saved.effectiveName
            )
        }
        observeAdapter(normalized, adapter)

        headphoneControllerProvider()?.selectTargetHeadphone(btDevice.address, saved.effectiveName)

        val result = adapter.connect(btDevice, saved)
        if (result.isFailure && saved.adapterId != AdapterIds.GENERIC_BT) {
            // Automatic seamless fallback to Basic Bluetooth Audio controls whenever vendor protocol is unavailable
            adapterObserverJobs.remove(normalized)?.cancel()
            runCatching { adapter.disconnect() }
            val fallback = registry.createFallbackGenericAdapter(normalized, saved.effectiveName)
            activeAdapters[normalized] = fallback
            observeAdapter(normalized, fallback)
            return fallback.connect(btDevice, saved)
        }
        return result
    }

    suspend fun disconnectAccessory(macAddress: String) {
        val normalized = macAddress.uppercase()
        userDisconnectedMacs.add(normalized)
        reconnectJobs.remove(normalized)?.cancel()
        val adapter = activeAdapters.remove(normalized)
        adapterObserverJobs.remove(normalized)?.cancel()
        adapter?.disconnect()
        _uiState.update { state ->
            val prev = state.liveStatesByMac[normalized] ?: return@update state
            state.copy(
                liveStatesByMac = state.liveStatesByMac + (normalized to prev.copy(
                    connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                    battery = BatteryTelemetry.Unknown,
                    isAncSwitchPending = false,
                    capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                    isVendorControlSupported = false,
                    vendorUnsupportedNotice = null,
                    statusNotice = "Disconnected"
                ))
            )
        }
    }

    fun executeControl(
        macAddress: String,
        action: suspend (AudioAccessoryProtocolAdapter) -> Result<Unit>
    ) {
        val normalized = macAddress.uppercase()
        scope.launch(Dispatchers.IO) {
            var adapter = activeAdapters[normalized]
            if (adapter == null) {
                connectAccessory(normalized)
                adapter = activeAdapters[normalized]
            }
            if (adapter != null) {
                action(adapter)
            }
        }
    }

    /**
     * Disconnects ANY connected device from Dual-Device Control:
     * - If the target is THIS_DEVICE (or empty MAC), disconnects this device's Bluetooth A2DP/HFP
     *   audio profiles and closes the accessory control session.
     * - Otherwise sends the vendor multipoint disconnect command for the secondary host.
     */
    fun disconnectMultipointHost(accessoryMac: String, hostMacBytes: ByteArray) {
        val normalized = accessoryMac.uppercase()
        scope.launch(Dispatchers.IO) {
            var adapter = activeAdapters[normalized]
            if (adapter == null) {
                connectAccessory(normalized)
                adapter = activeAdapters[normalized]
            }
            val matchingHost = adapter?.state?.value?.pairedHostDevices?.firstOrNull {
                it.macBytes.contentEquals(hostMacBytes)
            }
            if (hostMacBytes.isEmpty() || matchingHost?.status == MultipointHostStatus.THIS_DEVICE) {
                runCatching {
                    headphoneControllerProvider()?.disconnectHeadphoneProfilesByMac(normalized)
                }
                disconnectAccessory(normalized)
            } else if (adapter != null) {
                adapter.disconnectSecondaryHost(hostMacBytes)
            }
        }
    }

    /**
     * Coordinates proprietary hardware multipoint host switching (e.g., Realme `0x0429` Dual-Device
     * Control) with [HeadphoneMultipointController] during call handoff. Returns `true` if a
     * vendor-specific hardware multipoint command was dispatched cleanly.
     */
    suspend fun coordinateHardwareMultipointSwitch(
        headphoneMac: String,
        isClaimingForCall: Boolean
    ): Boolean {
        val normalized = headphoneMac.trim().uppercase()
        if (normalized.isBlank()) return false
        val adapter = activeAdapters[normalized] ?: run {
            connectAccessory(normalized)
            activeAdapters[normalized]
        } ?: return false
        val live = adapter.state.value
        if (!live.capabilities.supportsMultipointTable) return false

        val pairedHosts = live.pairedHostDevices
        val targetHost = if (isClaimingForCall) {
            pairedHosts.firstOrNull { it.status == MultipointHostStatus.NOT_CONNECTED }
                ?: pairedHosts.firstOrNull { it.status != MultipointHostStatus.THIS_DEVICE }
        } else {
            pairedHosts.firstOrNull { it.status == MultipointHostStatus.CONNECTED }
                ?: pairedHosts.firstOrNull { it.status != MultipointHostStatus.THIS_DEVICE }
        } ?: return false

        val macBytes = targetHost.macBytes
        if (macBytes.size != 6) return false
        val result = if (isClaimingForCall) {
            adapter.connectSecondaryHost(macBytes)
        } else {
            adapter.disconnectSecondaryHost(macBytes)
        }
        return result.isSuccess
    }

    fun dismissFindMyPhoneAlert() {
        stopFindMyPhoneAlert()
        _uiState.update { state ->
            val updated = state.liveStatesByMac.mapValues { (_, live) ->
                if (live.isFindPhoneRinging) live.copy(isFindPhoneRinging = false) else live
            }
            state.copy(liveStatesByMac = updated)
        }
    }

    private fun observeAdapter(mac: String, adapter: AudioAccessoryProtocolAdapter) {
        adapterObserverJobs.remove(mac)?.cancel()
        adapterObserverJobs[mac] = scope.launch {
            var wasConnected = false
            adapter.state.collect { rawLive ->
                val live = if (rawLive.connectionState == AudioAccessoryConnectionState.DISCONNECTED) {
                    rawLive.copy(
                        battery = BatteryTelemetry.Unknown,
                        isAncSwitchPending = false,
                        capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                        isVendorControlSupported = false,
                        vendorUnsupportedNotice = null,
                        isFitTestRunning = false,
                        isFindBudsActive = false
                    )
                } else {
                    rawLive
                }
                val justDroppedUnexpectedly = wasConnected &&
                    live.connectionState == AudioAccessoryConnectionState.DISCONNECTED &&
                    !userDisconnectedMacs.contains(mac)
                if (live.connectionState == AudioAccessoryConnectionState.CONNECTED) {
                    wasConnected = true
                    reconnectJobs.remove(mac)?.cancel()
                }
                _uiState.update { state ->
                    state.copy(liveStatesByMac = state.liveStatesByMac + (mac to live))
                }
                if (live.modelCode.isNotBlank() && live.modelCode != "GENERIC") {
                    val saved = settingsStore.savedAudioAccessories.value.firstOrNull {
                        it.macAddress.equals(mac, ignoreCase = true)
                    }
                    if (saved != null && saved.modelCode != live.modelCode) {
                        settingsStore.saveAudioAccessory(
                            saved.copy(
                                modelCode = live.modelCode,
                                formFactor = live.formFactor
                            )
                        )
                    }
                }
                if (justDroppedUnexpectedly) {
                    wasConnected = false
                    scheduleReconnectBackoff(mac)
                }
            }
        }
    }

    private fun scheduleReconnectBackoff(mac: String) {
        // Only retry when the headset is still connected over live Bluetooth audio (A2DP/HFP).
        // When powered off / out of range, stay cleanly DISCONNECTED until Android broadcasts reconnect.
        if (!detector.isDeviceAudioConnected(mac)) return
        if (reconnectJobs[mac]?.isActive == true) return
        val saved = settingsStore.savedAudioAccessories.value.firstOrNull {
            it.macAddress.equals(mac, ignoreCase = true)
        } ?: return
        if (!saved.autoReconnect || userDisconnectedMacs.contains(mac)) return

        reconnectJobs[mac] = scope.launch(Dispatchers.IO) {
            delay(2_500L)
            if (isActive && !userDisconnectedMacs.contains(mac) && detector.isDeviceAudioConnected(mac)) {
                val currentConn = _uiState.value.liveStatesByMac[mac]?.connectionState
                if (currentConn != AudioAccessoryConnectionState.CONNECTED) {
                    connectAccessoryInternal(mac, cancelExistingReconnect = false)
                }
            }
            reconnectJobs.remove(mac)
        }
    }

    private fun syncInitialLiveStates(savedList: List<SavedAudioAccessory>) {
        _uiState.update { state ->
            val next = state.liveStatesByMac.toMutableMap()
            savedList.forEach { saved ->
                val mac = saved.macAddress.uppercase()
                if (!next.containsKey(mac)) {
                    next[mac] = AudioAccessoryLiveState(
                        macAddress = mac,
                        displayName = saved.effectiveName,
                        adapterId = saved.adapterId,
                        adapterLabel = if (saved.adapterId == AdapterIds.REALME_RFCOMM) "realme Protocol" else "Generic Bluetooth",
                        brand = saved.brand,
                        formFactor = saved.formFactor,
                        modelCode = saved.modelCode
                    )
                }
            }
            state.copy(liveStatesByMac = next)
        }
    }

    private fun handleFindMyPhoneAlert(ringing: Boolean) {
        if (ringing) {
            runCatching {
                stopFindMyPhoneAlert()
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                val ringtone = RingtoneManager.getRingtone(context, uri)
                activeFindPhoneRingtone = ringtone
                ringtone?.play()
            }
        } else {
            stopFindMyPhoneAlert()
        }
    }

    private suspend fun clearDisconnectedAccessoryState(normalizedMac: String) {
        reconnectJobs.remove(normalizedMac)?.cancel()
        adapterObserverJobs.remove(normalizedMac)?.cancel()
        activeAdapters.remove(normalizedMac)?.let { runCatching { it.disconnect() } }
        _uiState.update { state ->
            val prev = state.liveStatesByMac[normalizedMac] ?: return@update state
            state.copy(
                liveStatesByMac = state.liveStatesByMac + (normalizedMac to prev.copy(
                    connectionState = AudioAccessoryConnectionState.DISCONNECTED,
                    battery = BatteryTelemetry.Unknown,
                    isAncSwitchPending = false,
                    capabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
                    isVendorControlSupported = false,
                    vendorUnsupportedNotice = null,
                    isFitTestRunning = false,
                    isFindBudsActive = false,
                    statusNotice = "Disconnected"
                ))
            )
        }
    }

    private fun stopFindMyPhoneAlert() {
        runCatching { activeFindPhoneRingtone?.stop() }
        activeFindPhoneRingtone = null
    }
}
