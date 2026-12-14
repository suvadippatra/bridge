package com.omni.bridge.audioaccessory

import kotlinx.serialization.Serializable

/**
 * Physical form factor for Bluetooth-only audio accessories.
 */
@Serializable
enum class AudioFormFactor(val label: String) {
    NECKBAND("Neckband"),
    TWS_EARBUDS("Earbuds"),
    OVER_EAR_HEADPHONE("Headphones"),
    UNKNOWN_AUDIO("Audio Device")
}

/**
 * Recognized vendor ecosystems including reserved adapter slots for future protocol modules.
 */
@Serializable
enum class AudioAccessoryBrand(val label: String) {
    REALME("realme"),
    SONY("Sony"),
    SAMSUNG("Samsung"),
    NOTHING("Nothing / CMF"),
    GENERIC("Bluetooth Audio")
}

enum class AudioAccessoryConnectionState(val label: String) {
    DISCONNECTED("Disconnected"),
    CONNECTING("Connecting"),
    HANDSHAKING("Handshaking"),
    CONNECTED("Connected"),
    RECONNECTING("Reconnecting")
}

/**
 * Explicit hardware capability matrix driving dynamic UI visibility so unsupported controls
 * are never rendered for models lacking that hardware (e.g., ANC on Buds T200 Lite).
 */
@Serializable
data class AudioAccessoryCapabilities(
    val supportsAnc: Boolean = false,
    val supportsWindNoiseReduction: Boolean = false,
    val supportsVocalBoost: Boolean = false,
    val supportsEqPresets: Boolean = false,
    val supportsCustom10BandEq: Boolean = false,
    val supportsMultipointTable: Boolean = false,
    val supportsButtonRemap: Boolean = false,
    val supportsTouchRemap: Boolean = false,
    val supportsDualTouchHold: Boolean = false,
    val supportsSpatialAudio: Boolean = false,
    val supportsDynamicBass: Boolean = false,
    val supportsVolumeEnhancer: Boolean = false,
    val supportsGameMode: Boolean = false,
    val supportsFitTest: Boolean = false,
    val supportsAutoAnswer: Boolean = false,
    val supportsFindEarbuds: Boolean = false,
    val supportsFindMyPhone: Boolean = false,
    val supportsInEarDetection: Boolean = false,
    val isTriUnitBattery: Boolean = false
) {
    companion object {
        val REALME_WIRELESS_5_ANC = AudioAccessoryCapabilities(
            supportsAnc = true,
            supportsWindNoiseReduction = true,
            supportsVocalBoost = true,
            supportsEqPresets = true,
            supportsCustom10BandEq = true,
            supportsMultipointTable = true,
            supportsButtonRemap = true,
            supportsTouchRemap = false,
            supportsDualTouchHold = false,
            supportsSpatialAudio = true,
            supportsDynamicBass = true,
            supportsVolumeEnhancer = true,
            supportsGameMode = true,
            supportsFitTest = true,
            supportsAutoAnswer = true,
            supportsFindEarbuds = true,
            supportsFindMyPhone = true,
            supportsInEarDetection = true,
            isTriUnitBattery = false
        )

        val REALME_T200_LITE = AudioAccessoryCapabilities(
            supportsAnc = false,
            supportsWindNoiseReduction = false,
            supportsVocalBoost = false,
            supportsEqPresets = true,
            supportsCustom10BandEq = true,
            supportsMultipointTable = true,
            supportsButtonRemap = false,
            supportsTouchRemap = true,
            supportsDualTouchHold = true,
            supportsSpatialAudio = false,
            supportsDynamicBass = false,
            supportsVolumeEnhancer = true,
            supportsGameMode = true,
            supportsFitTest = false,
            supportsAutoAnswer = false,
            supportsFindEarbuds = true,
            supportsFindMyPhone = false,
            isTriUnitBattery = true
        )

        val REALME_GENERIC = AudioAccessoryCapabilities(
            supportsAnc = true,
            supportsEqPresets = true,
            supportsCustom10BandEq = true,
            supportsMultipointTable = true,
            supportsVolumeEnhancer = true,
            supportsGameMode = true,
            supportsFindEarbuds = true
        )

        val SYSTEM_DSP_FALLBACK = AudioAccessoryCapabilities(
            supportsEqPresets = true,
            supportsCustom10BandEq = true,
            supportsDynamicBass = true,
            supportsVolumeEnhancer = true
        )

        val GENERIC_BLUETOOTH = AudioAccessoryCapabilities()
    }
}

sealed interface BatteryTelemetry {
    data object Unknown : BatteryTelemetry

    data class SingleUnit(
        val levelPercent: Int,
        val isCharging: Boolean = false
    ) : BatteryTelemetry

    data class TriUnit(
        val leftPercent: Int? = null,
        val leftCharging: Boolean = false,
        val rightPercent: Int? = null,
        val rightCharging: Boolean = false,
        val casePercent: Int? = null,
        val caseCharging: Boolean = false
    ) : BatteryTelemetry
}

enum class AncMode(val wireCode: Int, val label: String) {
    OFF(0x01, "Off"),
    TRANSPARENCY(0x02, "Transparency"),
    LIGHT(0x04, "Light"),
    MODERATE(0x10, "Moderate"),
    DEEP(0x08, "Deep"),
    SMART(0x20, "Smart");

    companion object {
        fun fromWireCode(code: Int): AncMode = entries.firstOrNull { it.wireCode == code } ?: OFF
    }
}

enum class AccessoryEqPreset(val wireCode: Int, val label: String) {
    ORIGINAL(0x00, "Original"),
    CLEAR_VOCALS(0x01, "Clear Vocals"),
    PURE_BASS(0x02, "Pure Bass"),
    DEEP_BASS(0x03, "Deep Bass"),
    CUSTOM(0x04, "Custom");

    companion object {
        fun fromWireCode(code: Int): AccessoryEqPreset =
            entries.firstOrNull { it.wireCode == code } ?: ORIGINAL
    }
}

enum class MultipointHostStatus(val label: String) {
    THIS_DEVICE("This Device"),
    CONNECTED("Connected"),
    NOT_CONNECTED("Saved")
}

data class PairedHostDevice(
    val macBytes: ByteArray,
    val macFormatted: String,
    val name: String,
    val status: MultipointHostStatus,
    val isPrimaryAudio: Boolean = false,
    val isPlaying: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PairedHostDevice) return false
        return macFormatted.equals(other.macFormatted, ignoreCase = true) &&
            name == other.name &&
            status == other.status &&
            isPrimaryAudio == other.isPrimaryAudio &&
            isPlaying == other.isPlaying
    }

    override fun hashCode(): Int {
        var result = macFormatted.uppercase().hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + isPrimaryAudio.hashCode()
        result = 31 * result + isPlaying.hashCode()
        return result
    }
}

enum class ControlTarget(val wireCode: Int, val label: String) {
    LEFT_EARBUD_TOUCH(0x01, "Left Bud"),
    RIGHT_EARBUD_TOUCH(0x02, "Right Bud"),
    BOTH_TOUCHPADS_HOLD(0x03, "Both Hold"),
    NECKBAND_MFK_BUTTON(0x04, "MFK Button")
}

enum class GestureType(val wireCode: Int, val label: String) {
    SINGLE_CLICK(0x01, "1x Tap"),
    DOUBLE_CLICK(0x02, "2x Tap"),
    TRIPLE_CLICK(0x03, "3x Tap"),
    LONG_PRESS_1S(0x04, "1s Hold")
}

enum class ActionFunction(val wireCode: Int, val label: String) {
    OFF(0x00, "Off"),
    PLAY_PAUSE(0x01, "Play / Pause"),
    VOICE_ASSISTANT(0x03, "Assistant"),
    PREVIOUS_SONG(0x05, "Previous"),
    NEXT_SONG(0x06, "Next"),
    ANC_CYCLE(0x08, "Cycle ANC"),
    VOLUME_UP(0x0B, "Vol +"),
    VOLUME_DOWN(0x0C, "Vol -"),
    SWITCH_DEVICES(0x0D, "Switch Device"),
    GAME_MODE(0x11, "Game Mode");

    companion object {
        fun fromWireCode(code: Int): ActionFunction =
            entries.firstOrNull { it.wireCode == code } ?: OFF
    }
}

data class ButtonConfigEntry(
    val target: ControlTarget,
    val gesture: GestureType,
    val function: ActionFunction
)

data class FitTestResult(
    val leftGoodSeal: Boolean,
    val rightGoodSeal: Boolean,
    val completedAtMs: Long = System.currentTimeMillis()
)

/**
 * Candidate discovered exclusively via Bluetooth Classic/BLE audio device class & profile filtering.
 */
data class BluetoothAudioCandidate(
    val macAddress: String,
    val name: String,
    val formFactor: AudioFormFactor,
    val brand: AudioAccessoryBrand,
    val matchedAdapterId: String,
    val adapterBadgeLabel: String,
    val isBonded: Boolean,
    val isAudioConnected: Boolean,
    val rssi: Int? = null,
    val advertisedUuids: Set<String> = emptySet(),
    val isAlreadyAdded: Boolean = false
)

/**
 * Persisted Bluetooth-only audio accessory record saved in local settings.
 */
@Serializable
data class SavedAudioAccessory(
    val macAddress: String,
    val displayName: String,
    val customAlias: String = "",
    val formFactor: AudioFormFactor = AudioFormFactor.UNKNOWN_AUDIO,
    val brand: AudioAccessoryBrand = AudioAccessoryBrand.GENERIC,
    val adapterId: String = AdapterIds.GENERIC_BT,
    val modelCode: String = "",
    val addedAtMs: Long = System.currentTimeMillis(),
    val autoReconnect: Boolean = true
) {
    val effectiveName: String
        get() = customAlias.trim().ifBlank { displayName.ifBlank { macAddress } }
}

/**
 * Real-time telemetry & control state for a connected or saved Bluetooth audio accessory.
 */
data class AudioAccessoryLiveState(
    val macAddress: String,
    val displayName: String,
    val adapterId: String = AdapterIds.GENERIC_BT,
    val adapterLabel: String = "Bluetooth Audio",
    val brand: AudioAccessoryBrand = AudioAccessoryBrand.GENERIC,
    val formFactor: AudioFormFactor = AudioFormFactor.UNKNOWN_AUDIO,
    val modelCode: String = "",
    val modelDisplayName: String = "",
    val connectionState: AudioAccessoryConnectionState = AudioAccessoryConnectionState.DISCONNECTED,
    val capabilities: AudioAccessoryCapabilities = AudioAccessoryCapabilities.GENERIC_BLUETOOTH,
    val battery: BatteryTelemetry = BatteryTelemetry.Unknown,
    val ancMode: AncMode = AncMode.OFF,
    val isAncSwitchPending: Boolean = false,
    val windNoiseReduction: Boolean = false,
    val vocalBoost: Boolean = false,
    val eqPreset: AccessoryEqPreset = AccessoryEqPreset.ORIGINAL,
    val customEqBands: List<Int> = List(10) { 0 },
    val dualConnectionEnabled: Boolean = true,
    val pairedHostDevices: List<PairedHostDevice> = emptyList(),
    val buttonMappings: List<ButtonConfigEntry> = emptyList(),
    val dualTouchGameModeEnabled: Boolean = true,
    val gameModeEnabled: Boolean = false,
    val spatialAudioEnabled: Boolean = false,
    val dynamicBassEnabled: Boolean = false,
    val dynamicBassLevel: Int = 3,
    val volumeEnhancerEnabled: Boolean = false,
    val autoAnswerEnabled: Boolean = false,
    val findMyPhoneEnabled: Boolean = true,
    val inEarDetectionEnabled: Boolean = true,
    val isWornInEar: Boolean = true,
    val isFitTestRunning: Boolean = false,
    val fitTestResult: FitTestResult? = null,
    val isFindBudsActive: Boolean = false,
    val isFindPhoneRinging: Boolean = false,
    val isVendorControlSupported: Boolean = true,
    val vendorUnsupportedNotice: String? = null,
    val statusNotice: String = "",
    val lastError: String? = null
)

data class AudioAccessoryHubUiState(
    val isScanning: Boolean = false,
    val detectedCandidates: List<BluetoothAudioCandidate> = emptyList(),
    val savedAccessories: List<SavedAudioAccessory> = emptyList(),
    val liveStatesByMac: Map<String, AudioAccessoryLiveState> = emptyMap(),
    val selectedAccessoryMac: String? = null,
    val reservedFutureAdapters: List<ReservedBrandSlot> = emptyList()
)

object AdapterIds {
    const val REALME_RFCOMM = "realme_rfcomm_ch15"
    const val SONY_MDR = "sony_mdr_reserved"
    const val SAMSUNG_BUDS = "samsung_buds_reserved"
    const val NOTHING_CMF = "nothing_cmf_reserved"
    const val GENERIC_BT = "generic_bt_audio"
}

data class ReservedBrandSlot(
    val adapterId: String,
    val brand: AudioAccessoryBrand,
    val protocolSummary: String,
    val knownUuidPrefixes: Set<String>,
    val nameKeywords: Set<String>
)
