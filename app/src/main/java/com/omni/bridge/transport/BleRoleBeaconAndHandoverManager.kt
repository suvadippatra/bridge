package com.omni.bridge.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.omni.bridge.BluetoothRfcommTransport
import com.omni.bridge.TopologyMode
import com.omni.bridge.security.BlindTagGenerator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Decoded BLE Role Beacon payload emitted by a nearby device running Bridge.
 */
data class BleBeaconPeerInfo(
    val macAddress: String,
    val peerDeviceId: String,
    val deviceName: String,
    val role: TopologyMode,
    val isTablet: Boolean,
    val rssi: Int,
    val l2capPsm: Int = 0,
    val blindTagHex: String = "",
    val isBlindTagVerified: Boolean = false,
    val isPeerStopped: Boolean = false,
    val isPeerSleep: Boolean = false,
    val bluetoothDevice: BluetoothDevice? = null
)

/**
 * Broadcasts and scans lightweight BLE Role Beacons (`BluetoothLeAdvertiser` + `BluetoothLeScanner`)
 * with dynamic BLE L2CAP CoC PSM + rotating 8-byte [BlindTagGenerator] privacy tags so nearby
 * Bridge devices discover opposite roles and auto-establish offline mesh L2CAP sessions without
 * waiting 12 seconds for Classic Bluetooth SDP queries.
 */
@SuppressLint("MissingPermission")
class BleRoleBeaconAndHandoverManager(
    private val context: Context,
    private val onBeaconPeerDiscovered: (BleBeaconPeerInfo) -> Unit,
    private val l2capPsmProvider: (() -> Int)? = null,
    private val blindTagSecretProvider: (() -> ByteArray?)? = null,
    private val ownerFinderSecretProvider: (() -> ByteArray?)? = null,
    private val groupFinderSecretProvider: (() -> ByteArray?)? = null,
    private val discoveryArbiter: UnifiedDiscoveryArbiter? = null
) {
    private val appContext = context.applicationContext
    private val bluetoothManager: BluetoothManager? =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    @Volatile
    private var isAdvertising = false

    @Volatile
    private var isScanning = false

    private var activeAdvertiser: BluetoothLeAdvertiser? = null
    private var activeScanner: BluetoothLeScanner? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var tombstoneStopRunnable: Runnable? = null

    private data class AdvertiseRequest(
        val localDeviceId: String,
        val localDeviceName: String,
        val role: TopologyMode,
        val isTablet: Boolean
    )

    @Volatile
    private var lastAdvertiseRequest: AdvertiseRequest? = null

    @Volatile
    private var hasRetriedWithoutScanResponseName: Boolean = false

    @Volatile
    private var lastAdvertisedPsm: Int = -1

    @Volatile
    private var activeAdvertiseCallback: AdvertiseCallback? = null

    @Volatile
    private var ownerFinderSecretOverride: ByteArray? = null

    @Volatile
    private var groupFinderSecretOverride: ByteArray? = null

    private val recentFailedBlindTagAlertsMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun setFinderSecrets(ownerFinderSecret: ByteArray?, groupFinderSecret: ByteArray?) {
        ownerFinderSecretOverride = ownerFinderSecret?.copyOf()
        groupFinderSecretOverride = groupFinderSecret?.copyOf()
        refreshAdvertisingIfActive()
    }

    private fun resolveActiveBlindTagSecret(): ByteArray? {
        return ownerFinderSecretOverride?.takeIf { it.size >= 8 }
            ?: ownerFinderSecretProvider?.invoke()?.takeIf { it.size >= 8 }
            ?: groupFinderSecretOverride?.takeIf { it.size >= 8 }
            ?: groupFinderSecretProvider?.invoke()?.takeIf { it.size >= 8 }
            ?: blindTagSecretProvider?.invoke()?.takeIf { it.size >= 8 }
    }

    private fun computeRotatingBlindTag(): ByteArray? {
        val secret = resolveActiveBlindTagSecret() ?: return null
        return BlindTagGenerator.computeBlindTag(secret)
    }

    private fun createAdvertiseCallback(): AdvertiseCallback {
        return object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                if (activeAdvertiseCallback !== this) return
                isAdvertising = true
                discoveryArbiter?.updateBleAdvertiseHealth(
                    supported = true,
                    permissionGranted = true,
                    error = null
                )
                val currentPsm = (l2capPsmProvider?.invoke() ?: 0).coerceIn(0, 65535)
                if (currentPsm > 0 && currentPsm != lastAdvertisedPsm) {
                    refreshAdvertisingIfActive()
                }
            }

            override fun onStartFailure(errorCode: Int) {
                if (activeAdvertiseCallback !== this) return
                isAdvertising = false
                Log.d(TAG, "BLE Role Beacon advertise failed with code=$errorCode")
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && !hasRetriedWithoutScanResponseName) {
                    val req = lastAdvertiseRequest ?: return
                    hasRetriedWithoutScanResponseName = true
                    Log.d(TAG, "Retrying BLE Role Beacon advertise without scan response device name")
                    startAdvertisingInternal(req, includeScanResponseDeviceName = false)
                    return
                }
                val reason = when (errorCode) {
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "BLE advertiser slot busy"
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "BLE advertising unsupported"
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> "BLE beacon payload too large"
                    ADVERTISE_FAILED_ALREADY_STARTED -> null
                    else -> "BLE advertising failed (code $errorCode)"
                }
                discoveryArbiter?.updateBleAdvertiseHealth(
                    supported = errorCode != ADVERTISE_FAILED_FEATURE_UNSUPPORTED,
                    permissionGranted = hasAdvertisePermission(),
                    error = reason
                )
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            result ?: return
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            results?.forEach { handleScanResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            Log.d(TAG, "BLE Role Beacon scan failed with code=$errorCode")
        }
    }

    fun startAdvertisingRole(
        localDeviceId: String,
        localDeviceName: String,
        role: TopologyMode,
        isTablet: Boolean
    ) {
        if (!hasAdvertisePermission()) {
            discoveryArbiter?.updateBleAdvertiseHealth(
                supported = runCatching { bluetoothAdapter?.bluetoothLeAdvertiser != null }.getOrDefault(false),
                permissionGranted = false,
                error = "Allow Bluetooth advertise so nearby phones see you"
            )
            return
        }
        val adapter = bluetoothAdapter ?: run {
            discoveryArbiter?.updateBleAdvertiseHealth(supported = false, permissionGranted = true, error = "Bluetooth unavailable")
            return
        }
        if (!adapter.isEnabled) return
        val adv = runCatching { adapter.bluetoothLeAdvertiser }.getOrNull()
        if (adv == null) {
            discoveryArbiter?.updateBleAdvertiseHealth(
                supported = false,
                permissionGranted = true,
                error = "Phone lacks BLE advertising — use Wi-Fi or Classic visibility"
            )
            return
        }
        stopAdvertising()

        val request = AdvertiseRequest(
            localDeviceId = localDeviceId,
            localDeviceName = localDeviceName,
            role = role,
            isTablet = isTablet
        )
        lastAdvertiseRequest = request
        hasRetriedWithoutScanResponseName = false
        startAdvertisingInternal(request, includeScanResponseDeviceName = true)
    }

    fun pauseAdvertisingForQuickShare() {
        stopAdvertising()
    }

    fun resumeAdvertisingAfterQuickShare() {
        val req = lastAdvertiseRequest ?: return
        hasRetriedWithoutScanResponseName = false
        startAdvertisingInternal(req, includeScanResponseDeviceName = true)
    }

    fun clearAndRestartScan() {
        stopScanning()
        startRoleFilteredScan()
    }

    fun refreshAdvertisingIfActive() {
        val req = lastAdvertiseRequest ?: return
        stopAdvertising()
        hasRetriedWithoutScanResponseName = false
        startAdvertisingInternal(req, includeScanResponseDeviceName = true)
    }

    private fun startAdvertisingInternal(
        request: AdvertiseRequest,
        includeScanResponseDeviceName: Boolean
    ) {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled || !hasAdvertisePermission()) return
        val advertiser = runCatching { adapter.bluetoothLeAdvertiser }.getOrNull() ?: return
        val dynamicPsm = (l2capPsmProvider?.invoke() ?: 0).coerceIn(0, 65535)
        lastAdvertisedPsm = dynamicPsm
        val rotatingBlindTag = computeRotatingBlindTag()
        val payloadBytes = if (dynamicPsm > 0) {
            encodeServiceDataV2(
                deviceId = request.localDeviceId,
                deviceName = request.localDeviceName,
                role = request.role,
                isTablet = request.isTablet,
                l2capPsm = dynamicPsm,
                blindTag = rotatingBlindTag,
                maxInlineNameBytes = if (rotatingBlindTag != null) 3 else 6
            )
        } else {
            encodeServiceData(
                deviceId = request.localDeviceId,
                deviceName = request.localDeviceName,
                role = request.role,
                isTablet = request.isTablet
            )
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val serviceUuid = ParcelUuid(BEACON_SERVICE_UUID)
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(serviceUuid, payloadBytes)
            .build()

        val callback = createAdvertiseCallback()
        activeAdvertiseCallback = callback
        runCatching {
            if (includeScanResponseDeviceName && request.localDeviceName.isNotBlank()) {
                val fullNameBytes = truncateUtf8Bytes(request.localDeviceName, MAX_SCAN_RESPONSE_NAME_BYTES)
                val scanResponse = AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .setIncludeTxPowerLevel(false)
                    .addServiceData(ParcelUuid(BEACON_NAME_UUID), fullNameBytes)
                    .build()
                advertiser.startAdvertising(settings, data, scanResponse, callback)
            } else {
                advertiser.startAdvertising(settings, data, callback)
            }
            activeAdvertiser = advertiser
        }.onFailure { e ->
            if (activeAdvertiseCallback === callback) {
                activeAdvertiseCallback = null
            }
            Log.d(TAG, "Unable to start BLE Role Beacon advertising: ${e.message}")
        }
    }

    fun stopAdvertising() {
        tombstoneStopRunnable?.let { mainHandler.removeCallbacks(it) }
        tombstoneStopRunnable = null
        val advertiser = activeAdvertiser
        val callback = activeAdvertiseCallback
        activeAdvertiseCallback = null
        if (advertiser != null && callback != null) {
            runCatching {
                if (hasAdvertisePermission()) {
                    advertiser.stopAdvertising(callback)
                }
            }
        }
        activeAdvertiser = null
        isAdvertising = false
    }

    /**
     * Emits a 2-3s low-power BLE tombstone (`HEADER_FLAG_PEER_STOPPED` / `HEADER_FLAG_PEER_SLEEP`)
     * so nearby peers immediately suppress reconnect storms.
     */
    fun emitLifecycleTombstone(
        localDeviceId: String,
        localDeviceName: String,
        role: TopologyMode,
        isTablet: Boolean,
        isStopped: Boolean,
        isSleep: Boolean,
        durationMs: Long = 2_500L
    ) {
        if (!hasAdvertisePermission()) return
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return
        val advertiser = runCatching { adapter.bluetoothLeAdvertiser }.getOrNull() ?: return
        stopAdvertising()

        val flags = (if (isStopped) HEADER_FLAG_PEER_STOPPED else 0) or
            (if (isSleep) HEADER_FLAG_PEER_SLEEP else 0)
        val payloadBytes = encodeServiceData(
            deviceId = localDeviceId,
            deviceName = localDeviceName,
            role = role,
            isTablet = isTablet,
            extraFlags = flags
        )
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
            .setConnectable(false)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(ParcelUuid(BEACON_SERVICE_UUID), payloadBytes)
            .build()
        val callback = createAdvertiseCallback()
        activeAdvertiseCallback = callback
        runCatching {
            advertiser.startAdvertising(settings, data, callback)
            activeAdvertiser = advertiser
            val boundedMs = durationMs.coerceIn(1_500L, 3_500L)
            val stopTask = Runnable { stopAdvertising() }
            tombstoneStopRunnable = stopTask
            mainHandler.postDelayed(stopTask, boundedMs)
        }.onFailure { e ->
            if (activeAdvertiseCallback === callback) activeAdvertiseCallback = null
            Log.d(TAG, "Unable to emit BLE lifecycle tombstone: ${e.message}")
        }
    }

    /**
     * Hardware-filtered passive BLE wake scan (`SCAN_MODE_LOW_POWER` or `SCAN_MODE_OPPORTUNISTIC`)
     * masking out `HEADER_FLAG_PEER_STOPPED` so stopped peers do not wake the scanner.
     */
    fun startPassiveWakeScan(savedPeerMacs: List<String> = emptyList(), useOpportunistic: Boolean = false) {
        if (!hasScanPermission()) return
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return
        stopScanning()

        val scanner = runCatching { adapter.bluetoothLeScanner }.getOrNull() ?: return
        val scanMode = if (useOpportunistic) {
            ScanSettings.SCAN_MODE_OPPORTUNISTIC
        } else {
            ScanSettings.SCAN_MODE_LOW_POWER
        }
        val settings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .setReportDelay(0L)
            .build()

        val serviceUuid = ParcelUuid(BEACON_SERVICE_UUID)
        val serviceData = byteArrayOf(MAGIC_BYTE_0, MAGIC_BYTE_1, 0x00)
        val serviceDataMask = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), HEADER_FLAG_PEER_STOPPED.toByte())
        val validMacs = savedPeerMacs.map { it.trim().uppercase() }.filter { MAC_REGEX.matches(it) }.distinct()
        val filters = if (validMacs.isNotEmpty()) {
            validMacs.map { mac ->
                ScanFilter.Builder()
                    .setDeviceAddress(mac)
                    .setServiceData(serviceUuid, serviceData, serviceDataMask)
                    .build()
            }
        } else {
            listOf(
                ScanFilter.Builder()
                    .setServiceData(serviceUuid, serviceData, serviceDataMask)
                    .build()
            )
        }

        runCatching {
            scanner.startScan(filters, settings, scanCallback)
            activeScanner = scanner
            isScanning = true
        }.onFailure { e ->
            Log.d(TAG, "Unable to start passive BLE wake scan: ${e.message}")
        }
    }

    fun startRoleFilteredScan() {
        if (!hasScanPermission()) return
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return
        stopScanning()

        val scanner = runCatching { adapter.bluetoothLeScanner }.getOrNull() ?: return
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0L)
            .build()

        val filters = listOf(
            ScanFilter.Builder().build()
        )

        runCatching {
            scanner.startScan(filters, settings, scanCallback)
            activeScanner = scanner
            isScanning = true
        }.onFailure { e ->
            Log.d(TAG, "Unable to start BLE Role Beacon scan: ${e.message}")
        }
    }

    fun stopScanning() {
        val scanner = activeScanner ?: return
        runCatching {
            if (hasScanPermission()) {
                scanner.stopScan(scanCallback)
            }
        }
        activeScanner = null
        isScanning = false
    }

    fun stopAll() {
        stopScanning()
        stopAdvertising()
    }

    private fun handleScanResult(result: ScanResult) {
        val record = result.scanRecord ?: return
        val beaconUuid = ParcelUuid(BEACON_SERVICE_UUID)
        val legacyUuid = ParcelUuid(BluetoothRfcommTransport.CONTROL_UUID)
        val rawData = record.getServiceData(beaconUuid)
            ?: record.getServiceData(legacyUuid)
            ?: return
        val mac = result.device?.address?.uppercase() ?: return
        val fullNameFromUuid = record.getServiceData(ParcelUuid(BEACON_NAME_UUID))
            ?.takeIf { it.isNotEmpty() }
            ?.let { String(it, StandardCharsets.UTF_8).trim() }
            ?.takeIf { it.isNotBlank() && !isRawMacAddress(it) }
        val scanResponseName = record.deviceName?.trim()?.takeIf { it.isNotBlank() && !isRawMacAddress(it) }
        val btDeviceName = runCatching { result.device?.name }.getOrNull()
            ?.trim()
            ?.takeIf { it.isNotBlank() && !isRawMacAddress(it) }
        val fallbackName = fullNameFromUuid ?: scanResponseName ?: btDeviceName ?: ""
        val decoded = decodeServiceData(
            raw = rawData,
            macAddress = mac,
            fallbackName = fallbackName,
            rssi = result.rssi
        ) ?: return
        val candidateSecrets = resolveCandidateBlindTagSecrets()
        val verified = verifyBlindTagHex(decoded.blindTagHex, candidateSecrets)
        if (decoded.blindTagHex.isNotBlank() && candidateSecrets.isNotEmpty() && !verified) {
            val nowMs = System.currentTimeMillis()
            val lastAlertMs = recentFailedBlindTagAlertsMs[mac] ?: 0L
            if (nowMs - lastAlertMs >= 15_000L) {
                recentFailedBlindTagAlertsMs[mac] = nowMs
                if (recentFailedBlindTagAlertsMs.size > 64) {
                    recentFailedBlindTagAlertsMs.entries.removeIf { nowMs - it.value >= 30_000L }
                }
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                    category = com.omni.bridge.diagnostics.BugReportCategory.PAIRING,
                    feature = "BleRoleBeacon",
                    summary = "BLE beacon failed blind-tag verification",
                    detail = "rssi=${result.rssi} role=${decoded.role.name} hasPsm=${decoded.l2capPsm > 0}"
                )
            }
        }
        onBeaconPeerDiscovered(
            decoded.copy(
                isBlindTagVerified = verified,
                bluetoothDevice = result.device
            )
        )
    }

    private fun resolveCandidateBlindTagSecrets(): List<ByteArray> = listOfNotNull(
        ownerFinderSecretOverride?.takeIf { it.size >= 8 },
        ownerFinderSecretProvider?.invoke()?.takeIf { it.size >= 8 },
        groupFinderSecretOverride?.takeIf { it.size >= 8 },
        groupFinderSecretProvider?.invoke()?.takeIf { it.size >= 8 },
        blindTagSecretProvider?.invoke()?.takeIf { it.size >= 8 }
    )

    private fun verifyBlindTagHex(
        tagHex: String,
        candidateSecrets: List<ByteArray> = resolveCandidateBlindTagSecrets()
    ): Boolean {
        val clean = tagHex.trim()
        if (clean.length != BlindTagGenerator.TAG_BYTE_LENGTH * 2) return false
        if (candidateSecrets.isEmpty()) return false
        val tagBytes = runCatching {
            ByteArray(BlindTagGenerator.TAG_BYTE_LENGTH) { idx ->
                clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull() ?: return false
        return candidateSecrets.any { secret -> BlindTagGenerator.verifyBlindTag(secret, tagBytes) }
    }

    private fun hasAdvertisePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_ADMIN
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    companion object {
        private const val TAG = "BleRoleBeaconManager"
        private const val MAGIC_BYTE_0: Byte = 0x4F // 'O'
        private const val MAGIC_BYTE_1: Byte = 0x53 // 'S'
        val BEACON_SERVICE_UUID: java.util.UUID =
            java.util.UUID.fromString("0000f455-0000-1000-8000-00805f9b34fb")
        val BEACON_NAME_UUID: java.util.UUID =
            java.util.UUID.fromString("0000f456-0000-1000-8000-00805f9b34fb")

        const val MAX_SERVICE_DATA_NAME_BYTES = 10
        const val MAX_SCAN_RESPONSE_NAME_BYTES = 22
        const val MAX_SERVICE_DATA_BYTES = 19
        const val MAX_SERVICE_DATA_V2_BYTES = 22
        private const val HEADER_FLAG_TABLET = 0x80
        private const val HEADER_FLAG_V2_L2CAP_BLIND = 0x40
        private const val HEADER_FLAG_HAS_BLIND_TAG = 0x20
        const val HEADER_FLAG_PEER_STOPPED = 0x10
        const val HEADER_FLAG_PEER_SLEEP = 0x08

        private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        fun isRawMacAddress(value: String): Boolean {
            val trimmed = value.trim()
            return trimmed.isNotEmpty() && MAC_REGEX.matches(trimmed)
        }

        private fun truncateUtf8Bytes(text: String, maxBytes: Int): ByteArray {
            val trimmed = text.trim()
            val full = trimmed.toByteArray(StandardCharsets.UTF_8)
            if (full.size <= maxBytes) return full
            val sb = StringBuilder()
            var byteCount = 0
            for (ch in trimmed) {
                val chBytes = ch.toString().toByteArray(StandardCharsets.UTF_8).size
                if (byteCount + chBytes > maxBytes) break
                sb.append(ch)
                byteCount += chBytes
            }
            return sb.toString().toByteArray(StandardCharsets.UTF_8)
        }

        /**
         * Encodes compact BLE Service Data v1 (max 19 bytes) using 16-bit Service Data UUID (0xF455)
         * so total AD packet stays <= 29 bytes and fits safely inside standard BLE 31-byte packets:
         * - [0..1]: Magic 'O', 'S'
         * - [2]: Role (0 = HOST, 1 = RECEIVER, 2 = SIMULTANEOUS) + bit 7 for isTablet
         * - [3..8]: 6-byte ASCII truncated deviceId
         * - [9..N]: Up to 10-byte UTF-8 short friendly name
         */
        fun encodeServiceData(
            deviceId: String,
            deviceName: String,
            role: TopologyMode,
            isTablet: Boolean,
            extraFlags: Int = 0
        ): ByteArray {
            val roleBits = when (role) {
                TopologyMode.HOST -> 0
                TopologyMode.RECEIVER -> 1
                TopologyMode.SIMULTANEOUS -> 2
            }
            val tabletBit = if (isTablet) HEADER_FLAG_TABLET else 0x00
            val headerByte = (roleBits or tabletBit or (extraFlags and (HEADER_FLAG_PEER_STOPPED or HEADER_FLAG_PEER_SLEEP))).toByte()

            val cleanId = deviceId.removePrefix("node-").padEnd(6, '0').take(6)
            val idBytes = cleanId.toByteArray(StandardCharsets.US_ASCII)
            val cappedName = truncateUtf8Bytes(deviceName, MAX_SERVICE_DATA_NAME_BYTES)

            val buffer = ByteBuffer.allocate(3 + 6 + cappedName.size)
            buffer.put(MAGIC_BYTE_0)
            buffer.put(MAGIC_BYTE_1)
            buffer.put(headerByte)
            buffer.put(idBytes, 0, 6)
            buffer.put(cappedName)
            return buffer.array()
        }

        /**
         * Encodes BLE Service Data v2 (max 22 bytes, total AD <= 29 bytes) embedding dynamic
         * BLE L2CAP CoC PSM + rotating 8-byte BlindTag while full device name rides in Scan Response:
         * - [0..1]: Magic 'O', 'S'
         * - [2]: Role | tabletBit | 0x40 (v2 L2CAP + BlindTag flag)
         * - [3..8]: 6-byte ASCII truncated deviceId
         * - [9..10]: 2-byte big-endian unsigned dynamic L2CAP PSM
         * - [11..18]: 8-byte rotating BlindTag (zero-padded if unavailable)
         * - [19..21]: up to 3-byte UTF-8 short name prefix
         */
        fun encodeServiceDataV2(
            deviceId: String,
            deviceName: String,
            role: TopologyMode,
            isTablet: Boolean,
            l2capPsm: Int,
            blindTag: ByteArray?,
            maxInlineNameBytes: Int = 3
        ): ByteArray {
            val roleBits = when (role) {
                TopologyMode.HOST -> 0
                TopologyMode.RECEIVER -> 1
                TopologyMode.SIMULTANEOUS -> 2
            }
            val tabletBit = if (isTablet) HEADER_FLAG_TABLET else 0x00
            val hasBlindTag = blindTag != null && blindTag.isNotEmpty()
            val blindFlag = if (hasBlindTag) HEADER_FLAG_HAS_BLIND_TAG else 0x00
            val headerByte = (roleBits or tabletBit or HEADER_FLAG_V2_L2CAP_BLIND or blindFlag).toByte()

            val cleanId = deviceId.removePrefix("node-").padEnd(6, '0').take(6)
            val idBytes = cleanId.toByteArray(StandardCharsets.US_ASCII)
            val shortName = truncateUtf8Bytes(deviceName, maxInlineNameBytes.coerceIn(3, MAX_SERVICE_DATA_NAME_BYTES))

            if (hasBlindTag && blindTag != null) {
                val tagBytes = ByteArray(BlindTagGenerator.TAG_BYTE_LENGTH)
                System.arraycopy(blindTag, 0, tagBytes, 0, blindTag.size.coerceAtMost(tagBytes.size))
                val buffer = ByteBuffer.allocate(19 + shortName.size).order(ByteOrder.BIG_ENDIAN)
                buffer.put(MAGIC_BYTE_0)
                buffer.put(MAGIC_BYTE_1)
                buffer.put(headerByte)
                buffer.put(idBytes, 0, 6)
                buffer.putShort((l2capPsm.coerceIn(0, 65535)).toShort())
                buffer.put(tagBytes)
                buffer.put(shortName)
                return buffer.array()
            } else {
                val buffer = ByteBuffer.allocate(11 + shortName.size).order(ByteOrder.BIG_ENDIAN)
                buffer.put(MAGIC_BYTE_0)
                buffer.put(MAGIC_BYTE_1)
                buffer.put(headerByte)
                buffer.put(idBytes, 0, 6)
                buffer.putShort((l2capPsm.coerceIn(0, 65535)).toShort())
                buffer.put(shortName)
                return buffer.array()
            }
        }

        fun decodeServiceData(
            raw: ByteArray,
            macAddress: String,
            fallbackName: String,
            rssi: Int
        ): BleBeaconPeerInfo? {
            if (raw.size < 9) return null
            if (raw[0] != MAGIC_BYTE_0 || raw[1] != MAGIC_BYTE_1) return null

            val header = raw[2].toInt() and 0xFF
            val isTablet = (header and HEADER_FLAG_TABLET) != 0
            val isV2 = (header and HEADER_FLAG_V2_L2CAP_BLIND) != 0
            val hasBlindTag = (header and HEADER_FLAG_HAS_BLIND_TAG) != 0
            val isPeerStopped = (header and HEADER_FLAG_PEER_STOPPED) != 0
            val isPeerSleep = (header and HEADER_FLAG_PEER_SLEEP) != 0
            val role = when (header and 0x03) {
                0 -> TopologyMode.HOST
                1 -> TopologyMode.RECEIVER
                else -> TopologyMode.SIMULTANEOUS
            }
            val shortId = String(raw, 3, 6, StandardCharsets.US_ASCII).trim()

            var l2capPsm = 0
            var blindTagHex = ""
            val namePart: String
            if (isV2 && raw.size >= 11) {
                l2capPsm = ((raw[9].toInt() and 0xFF) shl 8) or (raw[10].toInt() and 0xFF)
                if (hasBlindTag && raw.size >= 19) {
                    val tagSlice = raw.copyOfRange(11, 19)
                    if (tagSlice.any { it.toInt() != 0 }) {
                        blindTagHex = tagSlice.joinToString("") { "%02x".format(it) }
                    }
                    namePart = if (raw.size > 19) {
                        String(raw, 19, raw.size - 19, StandardCharsets.UTF_8).trim()
                    } else {
                        ""
                    }
                } else {
                    namePart = if (raw.size > 11) {
                        String(raw, 11, raw.size - 11, StandardCharsets.UTF_8).trim()
                    } else {
                        ""
                    }
                }
            } else {
                namePart = if (raw.size > 9) {
                    String(raw, 9, raw.size - 9, StandardCharsets.UTF_8).trim()
                } else {
                    ""
                }
            }

            val cleanFallback = fallbackName.trim().takeIf {
                it.isNotBlank() && !isRawMacAddress(it) && !it.equals(macAddress, ignoreCase = true)
            }
            val cleanServiceName = namePart.takeIf {
                it.isNotBlank() && !isRawMacAddress(it) && !it.equals(macAddress, ignoreCase = true)
            }
            val resolvedName = when {
                isV2 && cleanFallback != null -> cleanFallback
                cleanFallback != null && cleanServiceName != null &&
                    cleanFallback.length > cleanServiceName.length &&
                    cleanFallback.startsWith(cleanServiceName, ignoreCase = true) -> cleanFallback
                cleanServiceName != null -> cleanServiceName
                cleanFallback != null -> cleanFallback
                else -> "Bridge ${role.label}"
            }
            return BleBeaconPeerInfo(
                macAddress = macAddress.uppercase(),
                peerDeviceId = if (shortId.isNotBlank()) "node-$shortId" else "",
                deviceName = resolvedName,
                role = role,
                isTablet = isTablet,
                rssi = rssi,
                l2capPsm = l2capPsm,
                blindTagHex = blindTagHex,
                isPeerStopped = isPeerStopped,
                isPeerSleep = isPeerSleep
            )
        }
    }
}
