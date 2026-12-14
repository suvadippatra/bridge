package com.omni.bridge.audioaccessory

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Parcelable
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Strict Bluetooth-Only Audio Accessory Detector.
 *
 * Detects ONLY Bluetooth headphones, neckbands, and TWS earbuds by validating:
 * - `BluetoothClass.Device.Major.AUDIO_VIDEO` (Headphones, Wearable Headset, Handsfree, Portable Audio)
 * - OR A2DP Sink (`0000110B`), Handsfree (`0000111E`), Headset (`00001108`), or known vendor audio UUIDs.
 *
 * Phones, tablets, computers, wearables without audio class, and Wi-Fi/LAN devices are strictly ignored.
 */
@SuppressLint("MissingPermission")
class BluetoothAudioDetector(
    private val context: Context,
    private val registry: AudioAccessoryAdapterRegistry,
    private val savedMacsProvider: () -> Set<String>,
    private val onAudioConnectionChanged: (macAddress: String, isConnected: Boolean) -> Unit = { _, _ -> }
) {
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val audioManager: android.media.AudioManager? =
        context.getSystemService(android.media.AudioManager::class.java)

    private var a2dpProxy: BluetoothA2dp? = null
    private var headsetProxy: BluetoothHeadset? = null
    private var receiverRegistered = false

    private val discoveredMap = ConcurrentHashMap<String, BluetoothAudioCandidate>()
    private val liveSightingEpochMsByMac = ConcurrentHashMap<String, Long>()

    private val _candidates = MutableStateFlow<List<BluetoothAudioCandidate>>(emptyList())
    val candidates: StateFlow<List<BluetoothAudioCandidate>> = _candidates.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dpProxy = proxy as? BluetoothA2dp
                BluetoothProfile.HEADSET -> headsetProxy = proxy as? BluetoothHeadset
            }
            refreshBondedCandidates()
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dpProxy = null
                BluetoothProfile.HEADSET -> headsetProxy = null
            }
            refreshBondedCandidates()
        }
    }

    private val discoveryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device = extractBluetoothDevice(intent) ?: return
                    val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                        .takeIf { it != Short.MIN_VALUE }?.toInt()
                    val mac = runCatching { device.address }.getOrNull()?.uppercase()
                    if (!mac.isNullOrBlank()) {
                        liveSightingEpochMsByMac[mac] = System.currentTimeMillis()
                    }
                    evaluateAndRecordDevice(device, rssi, isLiveFoundEvent = true)
                }

                BluetoothDevice.ACTION_UUID -> {
                    val device = extractBluetoothDevice(intent) ?: return
                    val mac = runCatching { device.address }.getOrNull()?.uppercase()
                    val now = System.currentTimeMillis()
                    val isLive = !mac.isNullOrBlank() && (
                        isDeviceAudioConnected(mac) ||
                            ((liveSightingEpochMsByMac[mac]?.let { now - it <= LIVE_SCAN_TTL_MS }) == true)
                        )
                    if (isLive) {
                        evaluateAndRecordDevice(device, rssi = null, isLiveFoundEvent = false)
                    }
                }

                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    _isScanning.value = false
                    refreshBondedCandidates()
                }

                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    refreshBondedCandidates()
                    val device = extractBluetoothDevice(intent)
                    val mac = device?.address?.uppercase()
                    if (!mac.isNullOrBlank() && isDeviceAudioConnected(mac)) {
                        onAudioConnectionChanged(mac, true)
                    }
                }

                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val device = extractBluetoothDevice(intent)
                    val mac = device?.address?.uppercase()
                    if (!mac.isNullOrBlank()) {
                        liveSightingEpochMsByMac.remove(mac)
                    }
                    refreshBondedCandidates()
                    if (!mac.isNullOrBlank()) {
                        onAudioConnectionChanged(mac, false)
                    }
                }

                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    val device = extractBluetoothDevice(intent)
                    val mac = device?.address?.uppercase()
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                    if (!mac.isNullOrBlank() && state == BluetoothProfile.STATE_DISCONNECTED) {
                        liveSightingEpochMsByMac.remove(mac)
                    }
                    refreshBondedCandidates()
                    if (!mac.isNullOrBlank()) {
                        if (state == BluetoothProfile.STATE_CONNECTED) {
                            onAudioConnectionChanged(mac, true)
                        } else if (state == BluetoothProfile.STATE_DISCONNECTED && !isDeviceAudioConnected(mac)) {
                            onAudioConnectionChanged(mac, false)
                        }
                    }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    refreshBondedCandidates()
                }
            }
        }
    }

    fun start() {
        val adapter = bluetoothAdapter ?: return
        runCatching {
            adapter.getProfileProxy(context, profileListener, BluetoothProfile.A2DP)
            adapter.getProfileProxy(context, profileListener, BluetoothProfile.HEADSET)
        }
        registerReceiverIfNeeded()
        refreshBondedCandidates()
    }

    fun stop() {
        stopScan()
        unregisterReceiverIfNeeded()
        val adapter = bluetoothAdapter ?: return
        runCatching {
            a2dpProxy?.let { adapter.closeProfileProxy(BluetoothProfile.A2DP, it) }
            headsetProxy?.let { adapter.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        }
        a2dpProxy = null
        headsetProxy = null
    }

    fun startScan(): Boolean {
        liveSightingEpochMsByMac.clear()
        refreshBondedCandidates()
        val adapter = bluetoothAdapter ?: return false
        if (!adapter.isEnabled || !hasScanPermission()) return false
        registerReceiverIfNeeded()
        return runCatching {
            if (adapter.isDiscovering) {
                adapter.cancelDiscovery()
            }
            val started = adapter.startDiscovery()
            _isScanning.value = started
            started
        }.getOrDefault(false)
    }

    fun stopScan() {
        val adapter = bluetoothAdapter ?: return
        if (hasScanPermission()) {
            runCatching {
                if (adapter.isDiscovering) adapter.cancelDiscovery()
            }
        }
        _isScanning.value = false
    }

    fun refreshBondedCandidates() {
        if (!hasConnectPermission()) {
            publishSortedCandidates()
            return
        }
        val adapter = bluetoothAdapter ?: return
        val bonded = runCatching { adapter.bondedDevices ?: emptySet() }.getOrDefault(emptySet())
        val savedMacs = savedMacsProvider().map { it.uppercase() }.toSet()
        val now = System.currentTimeMillis()

        // Only evaluate bonded headsets that are actively connected OR freshly seen in live scan
        bonded.forEach { device ->
            val mac = runCatching { device.address }.getOrNull()?.uppercase().orEmpty()
            if (mac.isBlank()) return@forEach
            val isLiveConnected = isDeviceAudioConnected(mac)
            val seenAt = liveSightingEpochMsByMac[mac] ?: 0L
            val isFreshScanHit = seenAt > 0L && (now - seenAt) <= LIVE_SCAN_TTL_MS
            if (isLiveConnected || isFreshScanHit) {
                evaluateAndRecordDevice(device, rssi = null, savedMacsOverride = savedMacs, isLiveFoundEvent = false)
            }
        }
        val currentKeys = discoveredMap.keys.toList()
        for (mac in currentKeys) {
            val candidate = discoveredMap[mac] ?: continue
            val liveConnected = isDeviceAudioConnected(mac)
            val seenAt = liveSightingEpochMsByMac[mac] ?: 0L
            val isFreshScan = seenAt > 0L && (now - seenAt) <= LIVE_SCAN_TTL_MS
            if (!liveConnected && !isFreshScan) {
                discoveredMap.remove(mac)
                liveSightingEpochMsByMac.remove(mac)
            } else {
                discoveredMap[mac] = candidate.copy(
                    isAlreadyAdded = savedMacs.contains(mac.uppercase()),
                    isAudioConnected = liveConnected
                )
            }
        }
        publishSortedCandidates()
    }

    fun resolveRemoteDevice(macAddress: String): BluetoothDevice? {
        if (!hasConnectPermission()) return null
        val cleaned = macAddress.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(cleaned)) return null
        return runCatching { bluetoothAdapter?.getRemoteDevice(cleaned) }.getOrNull()
    }

    private fun evaluateAndRecordDevice(
        device: BluetoothDevice,
        rssi: Int?,
        savedMacsOverride: Set<String>? = null,
        isLiveFoundEvent: Boolean = false
    ) {
        if (!hasConnectPermission()) return
        val mac = runCatching { device.address }.getOrNull()?.uppercase() ?: return
        val isAudioConnected = isDeviceAudioConnected(mac)
        val seenAt = liveSightingEpochMsByMac[mac] ?: 0L
        val isFreshLiveHit = isLiveFoundEvent || (seenAt > 0L && (System.currentTimeMillis() - seenAt) <= LIVE_SCAN_TTL_MS)
        if (!isAudioConnected && !isFreshLiveHit) {
            return
        }

        val name = runCatching { device.name }.getOrNull()?.trim().orEmpty()
        val btClass = runCatching { device.bluetoothClass }.getOrNull()
        val uuids = runCatching {
            device.uuids?.mapNotNull { it?.uuid?.toString()?.uppercase() }?.toSet().orEmpty()
        }.getOrDefault(emptySet())

        if (!isBluetoothAudioAccessory(btClass, uuids, name)) {
            return
        }

        val formFactor = inferFormFactor(btClass, name)
        val match = registry.resolveMatch(name = name, macAddress = mac, advertisedUuids = uuids)
        val isBonded = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val savedMacs = savedMacsOverride ?: savedMacsProvider().map { it.uppercase() }.toSet()

        val existing = discoveredMap[mac]
        discoveredMap[mac] = BluetoothAudioCandidate(
            macAddress = mac,
            name = name.ifBlank { existing?.name.orEmpty().ifBlank { mac } },
            formFactor = if (formFactor != AudioFormFactor.UNKNOWN_AUDIO) formFactor else existing?.formFactor ?: AudioFormFactor.UNKNOWN_AUDIO,
            brand = match.brand,
            matchedAdapterId = match.adapterId,
            adapterBadgeLabel = match.badgeLabel,
            isBonded = isBonded,
            isAudioConnected = isAudioConnected,
            rssi = rssi ?: existing?.rssi,
            advertisedUuids = existing?.advertisedUuids.orEmpty() + uuids,
            isAlreadyAdded = savedMacs.contains(mac)
        )
        publishSortedCandidates()
    }

    fun isDeviceAudioConnected(mac: String): Boolean {
        val target = mac.trim().uppercase()
        if (target.isBlank()) return false
        val a2dpHit = runCatching {
            a2dpProxy?.connectedDevices?.any { it.address.equals(target, ignoreCase = true) } == true
        }.getOrDefault(false)
        if (a2dpHit) return true
        val hfpHit = runCatching {
            headsetProxy?.connectedDevices?.any { it.address.equals(target, ignoreCase = true) } == true
        }.getOrDefault(false)
        if (hfpHit) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val audioRouteHit = runCatching {
                audioManager?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)?.any { info ->
                    val isBtAudioType = info.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        info.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            info.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
                    isBtAudioType && info.address.equals(target, ignoreCase = true)
                } == true
            }.getOrDefault(false)
            if (audioRouteHit) return true
        }
        return false
    }

    private fun publishSortedCandidates() {
        val sorted = discoveredMap.values.sortedWith(
            compareByDescending<BluetoothAudioCandidate> { it.isAudioConnected }
                .thenByDescending { it.isBonded }
                .thenByDescending { it.isAlreadyAdded }
                .thenByDescending { !it.name.startsWith("LE-", ignoreCase = true) && !it.name.startsWith("BLE-", ignoreCase = true) }
                .thenByDescending { it.matchedAdapterId != AdapterIds.GENERIC_BT }
                .thenBy { it.name.lowercase() }
        )
        // Deduplicate dual-mode (Classic BR/EDR + BLE GATT) entries for the same headset
        val seenNormalizedNames = HashSet<String>()
        val deduped = ArrayList<BluetoothAudioCandidate>(sorted.size)
        for (candidate in sorted) {
            val normName = normalizeAudioAccessoryName(candidate.name)
            val isMacLike = normName.matches(Regex("^([0-9a-f]{2}[:\\-]){5}[0-9a-f]{2}$"))
            if (normName.isBlank() || isMacLike || seenNormalizedNames.add(normName)) {
                deduped.add(candidate)
            }
        }
        val activeConnected = deduped.filter { it.isAudioConnected }
        _candidates.value = if (activeConnected.isNotEmpty()) {
            listOf(activeConnected.first()) + deduped.filterNot { it.isAudioConnected }
        } else {
            deduped
        }
    }

    private fun normalizeAudioAccessoryName(raw: String): String {
        return raw.trim()
            .removePrefix("LE-").removePrefix("le-")
            .removePrefix("BLE-").removePrefix("ble-")
            .removePrefix("LE_").removePrefix("le_")
            .replace(Regex("\\s*\\((ble|le|audio)\\)\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*[\\-_ ]+(ble|le|audio|gatt)\\s*$", RegexOption.IGNORE_CASE), "")
            .trim()
            .lowercase()
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_UUID)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(discoveryReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(discoveryReceiver, filter)
            }
            receiverRegistered = true
        }
    }

    private fun unregisterReceiverIfNeeded() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(discoveryReceiver) }
        receiverRegistered = false
    }

    private fun extractBluetoothDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Parcelable>(BluetoothDevice.EXTRA_DEVICE) as? BluetoothDevice
        }
    }

    private fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_ADMIN
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    companion object {
        private val AUDIO_PROFILE_UUID_PREFIXES = setOf(
            "0000110B", // A2DP Audio Sink
            "00001108", // Headset
            "0000111E", // Handsfree
            "0000079A", // realme VENDOR_TL RFCOMM
            "96CC203E", // Sony MDR
            "956C7B26", // Sony MDR v2
            "AEAC4A03"  // Nothing / CMF
        )

        private val EXCLUDED_MAJOR_CLASSES = setOf(
            BluetoothClass.Device.Major.PHONE,
            BluetoothClass.Device.Major.COMPUTER,
            BluetoothClass.Device.Major.IMAGING,
            BluetoothClass.Device.Major.NETWORKING,
            BluetoothClass.Device.Major.PERIPHERAL
        )

        private val AUDIO_DEVICE_SUBCLASSES = setOf(
            BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
            BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES,
            BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE,
            BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER
        )

        private val AUDIO_NAME_HINTS = listOf(
            "buds", "earbud", "neckband", "wireless", "headphone", "headset",
            "airpods", "pods", "wh-1000", "wf-1000", "ear (", "bullets", "rockerz",
            "airdopes", "enco", "nord buds", "freebuds", "soundcore", "jbl", "bose"
        )

        /**
         * Pure-logic filter verifiable in JVM unit tests: accepts strictly Bluetooth audio
         * accessories (headphones, neckbands, earbuds) and rejects phones/tablets/PCs.
         */
        fun isBluetoothAudioAccessory(
            btClass: BluetoothClass?,
            advertisedUuids: Set<String>,
            deviceName: String
        ): Boolean {
            if (btClass != null) {
                val major = btClass.majorDeviceClass
                if (major in EXCLUDED_MAJOR_CLASSES) {
                    return false
                }
                if (major == BluetoothClass.Device.Major.AUDIO_VIDEO) {
                    return btClass.deviceClass in AUDIO_DEVICE_SUBCLASSES ||
                        btClass.hasService(BluetoothClass.Service.AUDIO) ||
                        btClass.hasService(BluetoothClass.Service.RENDER)
                }
            }

            val hasAudioUuid = advertisedUuids.any { uuid ->
                val upper = uuid.uppercase()
                AUDIO_PROFILE_UUID_PREFIXES.any { upper.startsWith(it) }
            }
            if (hasAudioUuid) return true

            val lowerName = deviceName.lowercase()
            return lowerName.isNotBlank() && AUDIO_NAME_HINTS.any { lowerName.contains(it) }
        }

        fun inferFormFactor(btClass: BluetoothClass?, deviceName: String): AudioFormFactor {
            val lower = deviceName.lowercase()
            if (lower.contains("neckband") ||
                lower.contains("wireless 5") ||
                lower.contains("wireless 3") ||
                lower.contains("wireless 2") ||
                lower.contains("bullets") ||
                lower.contains("rockerz 255") ||
                lower.contains("cmf neckband")
            ) {
                return AudioFormFactor.NECKBAND
            }
            if (lower.contains("buds") ||
                lower.contains("earbud") ||
                lower.contains("tws") ||
                lower.contains("airpods") ||
                lower.contains("airdopes") ||
                lower.contains("wf-") ||
                lower.contains("ear (")
            ) {
                return AudioFormFactor.TWS_EARBUDS
            }
            if (lower.contains("headphone") ||
                lower.contains("wh-") ||
                lower.contains("quietcomfort") ||
                lower.contains("studio") ||
                btClass?.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES
            ) {
                return AudioFormFactor.OVER_EAR_HEADPHONE
            }
            if (btClass?.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET ||
                btClass?.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE
            ) {
                return AudioFormFactor.TWS_EARBUDS
            }
            return AudioFormFactor.UNKNOWN_AUDIO
        }

        const val LIVE_SCAN_TTL_MS = 30_000L

        fun filterLiveAudioCandidates(
            candidates: List<BluetoothAudioCandidate>,
            liveSightingEpochMsByMac: Map<String, Long>,
            nowMs: Long = System.currentTimeMillis(),
            ttlMs: Long = LIVE_SCAN_TTL_MS
        ): List<BluetoothAudioCandidate> {
            return candidates.filter { candidate ->
                val seenAt = liveSightingEpochMsByMac[candidate.macAddress.uppercase()] ?: 0L
                candidate.isAudioConnected || (seenAt > 0L && (nowMs - seenAt) <= ttlMs)
            }
        }
    }
}
