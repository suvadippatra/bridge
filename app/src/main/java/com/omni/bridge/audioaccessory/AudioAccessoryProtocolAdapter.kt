package com.omni.bridge.audioaccessory

import android.bluetooth.BluetoothDevice
import kotlinx.coroutines.flow.StateFlow

/**
 * Pluggable Service Provider Interface (SPI) for Bluetooth audio accessory hardware protocols.
 *
 * Adding future support for Sony MDR, Samsung Galaxy Buds, or Nothing/CMF requires only:
 * 1. Implementing [AudioAccessoryProtocolAdapter] in a dedicated protocol file.
 * 2. Registering the new instance inside [AudioAccessoryAdapterRegistry].
 * Zero changes are needed in the detector, settings store, ViewModel, or Compose workspace UI.
 */
interface AudioAccessoryProtocolAdapter {
    val adapterId: String
    val brand: AudioAccessoryBrand
    val displayLabel: String
    val priority: Int
    val state: StateFlow<AudioAccessoryLiveState>

    /**
     * Returns true when this adapter should handle the given Bluetooth audio candidate.
     */
    fun supports(candidate: BluetoothAudioCandidate): Boolean

    /**
     * Opens the local Bluetooth link and begins streaming telemetry updates into [state].
     */
    suspend fun connect(device: BluetoothDevice, saved: SavedAudioAccessory): Result<Unit>

    /**
     * Gracefully closes the Bluetooth link and cancels background watchdogs.
     */
    suspend fun disconnect()

    suspend fun refreshAll(): Result<Unit> = Result.success(Unit)
    suspend fun setAncMode(mode: AncMode): Result<Unit> = unsupported("ANC")
    suspend fun setWindNoiseReduction(enabled: Boolean): Result<Unit> = unsupported("Wind Noise Reduction")
    suspend fun setVocalBoost(enabled: Boolean): Result<Unit> = unsupported("Vocal Boost")
    suspend fun setEqPreset(preset: AccessoryEqPreset): Result<Unit> = unsupported("EQ Presets")
    suspend fun setCustomEq10Band(gainsDb: List<Int>): Result<Unit> = unsupported("10-Band EQ")
    suspend fun setDualConnectionEnabled(enabled: Boolean): Result<Unit> = unsupported("Dual Connection")
    suspend fun refreshPairedHosts(): Result<List<PairedHostDevice>> = Result.success(emptyList())
    suspend fun connectSecondaryHost(macBytes: ByteArray): Result<Unit> = unsupported("Multipoint Connect")
    suspend fun disconnectSecondaryHost(macBytes: ByteArray): Result<Unit> = unsupported("Multipoint Disconnect")
    suspend fun swapSecondaryHost(currentSecondaryMac: ByteArray, targetMac: ByteArray): Result<Unit> =
        unsupported("Multipoint Swap")
    suspend fun setControlMapping(entries: List<ButtonConfigEntry>): Result<Unit> = unsupported("Gesture Remap")
    suspend fun setDualTouchGameMode(enabled: Boolean): Result<Unit> = unsupported("Dual-Touch Hold")
    suspend fun setGameMode(enabled: Boolean): Result<Unit> = unsupported("Game Mode")
    suspend fun setSpatialAudio(enabled: Boolean): Result<Unit> = unsupported("Spatial Audio")
    suspend fun setDynamicBass(enabled: Boolean, level: Int): Result<Unit> = unsupported("Dynamic Bass")
    suspend fun setVolumeEnhancer(enabled: Boolean): Result<Unit> = unsupported("Volume Enhancer")
    suspend fun setAutoAnswer(enabled: Boolean): Result<Unit> = unsupported("Auto-Answer")
    suspend fun setFindMyPhoneEnabled(enabled: Boolean): Result<Unit> = unsupported("Find My Phone")
    suspend fun setInEarDetection(enabled: Boolean): Result<Unit> = unsupported("In-Ear Detection")
    suspend fun startFitTest(): Result<Unit> = unsupported("Fit Test")
    suspend fun setFindEarbuds(ringing: Boolean): Result<Unit> = unsupported("Find Earbuds")

    private fun unsupported(feature: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("$feature is not supported by $displayLabel"))
}

/**
 * Factory creating isolated per-device adapter instances while exposing matcher metadata for discovery.
 */
interface AudioAccessoryAdapterFactory {
    val adapterId: String
    val brand: AudioAccessoryBrand
    val displayLabel: String
    val priority: Int
    fun matchesCandidate(name: String, macAddress: String, advertisedUuids: Set<String>): Boolean
    fun createInstance(macAddress: String, displayName: String): AudioAccessoryProtocolAdapter
}

/**
 * Central Pluggable Adapter Registry resolving the highest-priority protocol adapter for any
 * detected Bluetooth headphone, neckband, or earbud, while keeping explicit reserved slots for
 * upcoming Sony MDR, Samsung Galaxy Buds, and Nothing/CMF protocol implementations.
 */
class AudioAccessoryAdapterRegistry(
    factories: List<AudioAccessoryAdapterFactory>,
    val reservedFutureSlots: List<ReservedBrandSlot> = DEFAULT_RESERVED_SLOTS
) {
    private val sortedFactories: List<AudioAccessoryAdapterFactory> =
        factories.sortedByDescending { it.priority }

    data class AdapterMatchResult(
        val adapterId: String,
        val brand: AudioAccessoryBrand,
        val badgeLabel: String,
        val reservedSlot: ReservedBrandSlot? = null
    )

    /**
     * Resolves the best active protocol factory and detects if a device matches a reserved future brand slot.
     */
    fun resolveMatch(
        name: String,
        macAddress: String,
        advertisedUuids: Set<String>
    ): AdapterMatchResult {
        val activeMatch = sortedFactories.firstOrNull {
            it.adapterId != AdapterIds.GENERIC_BT &&
                it.matchesCandidate(name, macAddress, advertisedUuids)
        }
        if (activeMatch != null) {
            return AdapterMatchResult(
                adapterId = activeMatch.adapterId,
                brand = activeMatch.brand,
                badgeLabel = activeMatch.displayLabel
            )
        }

        val lowerName = name.lowercase()
        val upperUuids = advertisedUuids.map { it.uppercase() }
        val reserved = reservedFutureSlots.firstOrNull { slot ->
            slot.nameKeywords.any { lowerName.contains(it) } ||
                slot.knownUuidPrefixes.any { prefix ->
                    upperUuids.any { it.startsWith(prefix.uppercase()) }
                }
        }
        if (reserved != null) {
            return AdapterMatchResult(
                adapterId = AdapterIds.GENERIC_BT,
                brand = reserved.brand,
                badgeLabel = "${reserved.brand.label} · Generic BT",
                reservedSlot = reserved
            )
        }

        val fallback = sortedFactories.first { it.adapterId == AdapterIds.GENERIC_BT }
        return AdapterMatchResult(
            adapterId = fallback.adapterId,
            brand = AudioAccessoryBrand.GENERIC,
            badgeLabel = fallback.displayLabel
        )
    }

    fun createAdapter(
        adapterId: String,
        macAddress: String,
        displayName: String
    ): AudioAccessoryProtocolAdapter {
        val factory = sortedFactories.firstOrNull { it.adapterId == adapterId }
            ?: sortedFactories.first { it.adapterId == AdapterIds.GENERIC_BT }
        return factory.createInstance(macAddress = macAddress, displayName = displayName)
    }

    fun createFallbackGenericAdapter(
        macAddress: String,
        displayName: String
    ): AudioAccessoryProtocolAdapter {
        val fallback = sortedFactories.first { it.adapterId == AdapterIds.GENERIC_BT }
        return fallback.createInstance(macAddress = macAddress, displayName = displayName)
    }

    companion object {
        /**
         * Reserved vendor fingerprints prepared for plug-and-play future adapters:
         * Sony MDR, Samsung Galaxy Buds, and Nothing / CMF.
         */
        val DEFAULT_RESERVED_SLOTS: List<ReservedBrandSlot> = listOf(
            ReservedBrandSlot(
                adapterId = AdapterIds.SONY_MDR,
                brand = AudioAccessoryBrand.SONY,
                protocolSummary = "Sony MDR v1/v2 RFCOMM (WH/WF-1000XM)",
                knownUuidPrefixes = setOf("96CC203E", "956C7B26"),
                nameKeywords = setOf("wh-1000", "wf-1000", "wh-ch", "wf-c", "linkbuds", "sony")
            ),
            ReservedBrandSlot(
                adapterId = AdapterIds.SAMSUNG_BUDS,
                brand = AudioAccessoryBrand.SAMSUNG,
                protocolSummary = "Samsung Galaxy Buds SPP Framed Protocol",
                knownUuidPrefixes = setOf("2E73A4AD", "00001101-0000-1000-8000-00805F9B34FD"),
                nameKeywords = setOf("galaxy buds", "buds2", "buds3", "buds fe", "galaxy buds pro", "buds live", "sm-r")
            ),
            ReservedBrandSlot(
                adapterId = AdapterIds.NOTHING_CMF,
                brand = AudioAccessoryBrand.NOTHING,
                protocolSummary = "Nothing Ear / CMF Buds RFCOMM Protocol",
                knownUuidPrefixes = setOf("AEAC4A03"),
                nameKeywords = setOf("nothing ear", "ear (a)", "ear (2)", "cmf buds", "cmf neckband")
            )
        )
    }
}
