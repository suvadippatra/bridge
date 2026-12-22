package com.omni.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Parcelable
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.omni.bridge.transport.RfcommFrameMux
import com.omni.bridge.transport.RfcommSessionChannel
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class BtDeviceClassIcon {
    PHONE,
    TABLET,
    AUDIO
}

enum class BtConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED
}

data class DiscoveredBtDevice(
    val name: String,
    val macAddress: String,
    val rssi: Int = 0,
    val hasLiveRssi: Boolean = false,
    val deviceClass: BtDeviceClassIcon = BtDeviceClassIcon.PHONE,
    val connectionStatus: BtConnectionStatus = BtConnectionStatus.DISCONNECTED,
    val isPaired: Boolean = false,
    val supportsBridgeUuid: Boolean = false,
    val peerDeviceId: String = "",
    val advertisedRole: TopologyMode? = null,
    val isBleVerifiedBridge: Boolean = false,
    val l2capPsm: Int = 0,
    val lastSeenEpochMs: Long = System.currentTimeMillis(),
    val classicMacAddress: String = "",
    val bleMacAddress: String = ""
) {
    val btSignalPercent: Int
        get() = if (hasLiveRssi) computeBtSignalPercent(rssi) else 0

    val isBleRpaOnly: Boolean
        get() = isBleVerifiedBridge && classicMacAddress.isBlank()
}

/**
 * Layer 3 Transport: Dedicated Bluetooth Classic RFCOMM + BLE L2CAP CoC Management Module.
 *
 * - Strictly explicit 1-tap connect style: NEVER auto-connects on discovery, SDP, or startup;
 *   connections happen only on explicit single-tap user selection or incoming peer accept.
 * - Negotiates 16-byte Channel UUID multiplexed framing with directional `LinkSeal` AEAD encryption
 *   via [RfcommFrameMux], falling back cleanly to legacy newline JSON when talking to older peers.
 * - Eliminates connection flickering by guarding [removeControlSession] with identity checks
 *   (`controlSessions[peerKey] === expectedSession`) and deduplicating concurrent connect attempts
 *   per MAC address via [connectingMacs].
 */
@SuppressLint("MissingPermission")
class BluetoothRfcommTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localHandshakeProvider: (() -> ControlPacket.HandshakeHelloPacket)? = null,
    private val signalMonitor: HeartbeatAndSignalMonitor? = null,
    private val linkKeyProvider: (() -> ByteArray?)? = null,
    private val savedAppPeerMacsProvider: () -> Set<String> = { emptySet() },
    private val onControlL2capPsmChanged: (Int) -> Unit = {},
    private val onMultiplexedChannelPayload: ((peerKey: String, channelUuid: UUID, payload: ByteArray) -> Unit)? = null,
    private val onPacketReceived: (peerKey: String, btAddress: String, btName: String?, packet: ControlPacket) -> Unit,
    private val onAudioStreamConnected: (peerKey: String, input: InputStream, output: OutputStream) -> Unit,
    private val onPeerDisconnected: (peerKey: String) -> Unit,
    private val onBluetoothStateChanged: (enabled: Boolean) -> Unit,
    private val onSocketConnected: (peerKey: String, macAddress: String) -> Unit = { _, _ -> },
    private val onSocketConnectFailed: (macAddress: String, reason: String) -> Unit = { _, _ -> },
    private val onClassicPeerDiscovered: (DiscoveredBtDevice) -> Unit = {},
    private val onConnectStageChanged: (macAddress: String, detail: String) -> Unit = { _, _ -> }
) {
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private var controlAcceptJob: Job? = null
    private var secureControlAcceptJob: Job? = null
    private var l2capControlAcceptJob: Job? = null
    private var audioAcceptJob: Job? = null
    private var stalePruneJob: Job? = null
    private var classicRediscoveryJob: Job? = null

    private var controlServerSocket: BluetoothServerSocket? = null
    private var secureControlServerSocket: BluetoothServerSocket? = null
    private var l2capControlServerSocket: BluetoothServerSocket? = null
    private var audioServerSocket: BluetoothServerSocket? = null

    @Volatile
    var listeningControlL2capPsm: Int = 0
        private set

    private val controlSessions = ConcurrentHashMap<String, BtControlSession>()
    private val audioSockets = ConcurrentHashMap<String, BluetoothSocket>()
    private val sessionRekeyLock = Any()
    private val macToPeerKey = ConcurrentHashMap<String, String>()
    private val peerKeyToMac = ConcurrentHashMap<String, String>()
    private val manuallySelectedMacs = ConcurrentHashMap.newKeySet<String>()
    private val connectingMacs = ConcurrentHashMap.newKeySet<String>()
    private val connectingMacStartedAt = ConcurrentHashMap<String, Long>()
    private val activeConnectJobs = ConcurrentHashMap<String, Job>()
    private val activeDialSockets = ConcurrentHashMap<String, BluetoothSocket>()
    private val liveDeviceHandles = ConcurrentHashMap<String, BluetoothDevice>()
    private val lastSdpFetchMsByMac = ConcurrentHashMap<String, Long>()
    private val liveClassicHitTimestampsMs = ConcurrentHashMap<String, Long>()

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredBtDevice>()
    private val _discoveredDevices = MutableStateFlow<List<DiscoveredBtDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredBtDevice>> = _discoveredDevices.asStateFlow()

    @Volatile
    private var isDiscoveryScanLoopActive = false

    @Volatile
    private var receiverRegistered = false

    @Volatile
    var isRunning: Boolean = false
        private set

    private data class BtControlSession(
        @Volatile var peerKey: String,
        val macAddress: String,
        val deviceName: String?,
        val socket: BluetoothSocket,
        val isInitiator: Boolean = false,
        val muxChannel: RfcommSessionChannel.MultiplexedEncrypted,
        @Volatile var readerJob: Job? = null,
        @Volatile var lastRxAtMs: Long = System.currentTimeMillis(),
        @Volatile var isAuthenticated: Boolean = false,
        val connectedAtMs: Long = System.currentTimeMillis()
    ) {
        private val writeLock = Any()

        val isLinkSealed: Boolean get() = true

        fun sendChannelBytes(channelUuid: UUID, bytes: ByteArray): Boolean {
            return runCatching {
                synchronized(writeLock) {
                    RfcommFrameMux.writeFrame(muxChannel.output, channelUuid, bytes, muxChannel.seal)
                }
                true
            }.getOrDefault(false)
        }

        fun sendLine(line: String): Boolean =
            sendChannelBytes(CONTROL_UUID, line.toByteArray(StandardCharsets.UTF_8))

        fun close() {
            runCatching { readerJob?.cancel() }
            runCatching { socket.close() }
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    when (state) {
                        BluetoothAdapter.STATE_ON -> {
                            onBluetoothStateChanged(true)
                            if (isRunning) {
                                refreshPairedDevicesInList()
                                startAcceptLoops()
                            }
                        }
                        BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                            onBluetoothStateChanged(false)
                            closeAllServers()
                        }
                    }
                }

                BluetoothDevice.ACTION_FOUND -> {
                    if (!hasConnectPermission()) return
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val rssiShort = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                    val rssiInt = rssiShort.toInt()
                    val hasValidLiveRssi = intent.hasExtra(BluetoothDevice.EXTRA_RSSI) &&
                        rssiShort != Short.MIN_VALUE &&
                        rssiInt in -120..-1
                    val extraName = intent.getStringExtra(BluetoothDevice.EXTRA_NAME)
                    val mac = device?.address?.uppercase()
                    if (device != null && !mac.isNullOrBlank() && hasValidLiveRssi) {
                        liveClassicHitTimestampsMs[mac] = System.currentTimeMillis()
                        upsertDiscoveredBtDevice(
                            device = device,
                            rssi = rssiInt,
                            hasLiveRssi = true,
                            isClassicDiscoveryHit = true,
                            nameOverride = extraName
                        )
                    }
                }

                BluetoothDevice.ACTION_NAME_CHANGED -> {
                    if (!hasConnectPermission()) return
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val extraName = intent.getStringExtra(BluetoothDevice.EXTRA_NAME)
                    val mac = device?.address?.uppercase()
                    if (device != null && !mac.isNullOrBlank()) {
                        val now = System.currentTimeMillis()
                        val existing = discoveredMap[mac]
                        val recentClassicHitMs = liveClassicHitTimestampsMs[mac] ?: 0L
                        val hasMatchingBleRpa = !extraName.isNullOrBlank() && discoveredMap.values.any { candidate ->
                            candidate.isBleRpaOnly && namesLikelySameDevice(candidate.name, extraName)
                        }
                        if ((existing != null && existing.hasLiveRssi) ||
                            (now - recentClassicHitMs) <= 15_000L ||
                            hasMatchingBleRpa
                        ) {
                            upsertDiscoveredBtDevice(
                                device = device,
                                rssi = existing?.rssi ?: 0,
                                hasLiveRssi = existing?.hasLiveRssi == true,
                                isClassicDiscoveryHit = true,
                                nameOverride = extraName
                            )
                        }
                    }
                }

                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    if (!hasConnectPermission()) return
                    val now = System.currentTimeMillis()
                    discoveredMap.values.forEach { entry ->
                        val cMac = entry.classicMacAddress
                        if (cMac.isNotBlank() &&
                            !entry.supportsBridgeUuid &&
                            entry.deviceClass != BtDeviceClassIcon.AUDIO &&
                            (now - entry.lastSeenEpochMs) <= CLASSIC_DISCOVERY_STALE_MS
                        ) {
                            val lastFetch = lastSdpFetchMsByMac[cMac] ?: 0L
                            if (now - lastFetch > 20_000L) {
                                val handle = liveDeviceHandles[cMac]
                                    ?: runCatching { bluetoothAdapter?.getRemoteDevice(cMac) }.getOrNull()
                                if (handle != null) {
                                    lastSdpFetchMsByMac[cMac] = now
                                    runCatching { handle.fetchUuidsWithSdp() }
                                }
                            }
                        }
                    }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    if (!hasConnectPermission()) return
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                    if (device != null) {
                        val mac = device.address?.uppercase() ?: return
                        val existing = discoveredMap[mac]
                        upsertDiscoveredBtDevice(
                            device = device,
                            rssi = existing?.rssi ?: 0,
                            hasLiveRssi = existing?.hasLiveRssi == true
                        )
                        if (bondState == BluetoothDevice.BOND_BONDED &&
                            manuallySelectedMacs.contains(mac) &&
                            !hasMacConnected(mac) &&
                            !connectingMacs.contains(mac)
                        ) {
                            openRfcommSocketsToDevice(device, manualSelection = true)
                        }
                    }
                }

                BluetoothDevice.ACTION_UUID -> {
                    if (!hasConnectPermission()) return
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val parcelUuids: Array<out Parcelable>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID, Parcelable::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
                    }
                    if (device != null) {
                        val hasBridgeUuid = parcelUuids?.any {
                            val str = it.toString()
                            str.equals(CONTROL_UUID.toString(), ignoreCase = true) ||
                                str.equals(AUDIO_UUID.toString(), ignoreCase = true)
                        } == true
                        val existing = discoveredMap[device.address?.uppercase().orEmpty()]
                        upsertDiscoveredBtDevice(
                            device = device,
                            rssi = existing?.rssi ?: 0,
                            forceSupportsUuid = hasBridgeUuid,
                            hasLiveRssi = existing?.hasLiveRssi == true
                        )
                    }
                }
            }
        }
    }

    fun start() {
        isRunning = true
        registerStateReceiver()
        startStalePeerPruner()
        refreshPairedDevicesInList()
        if (isBluetoothEnabled() && hasConnectPermission()) {
            startAcceptLoops()
        }
    }

    fun stop() {
        isRunning = false
        stopDiscoveryScan()
        stalePruneJob?.cancel()
        stalePruneJob = null
        unregisterStateReceiver()
        closeAllServers()
        connectingMacs.clear()
        controlSessions.values.forEach { it.close() }
        controlSessions.clear()
        audioSockets.values.forEach { runCatching { it.close() } }
        audioSockets.clear()
        shutdownConnectWatchdog()
        RfcommFrameMux.shutdown()
        macToPeerKey.clear()
        peerKeyToMac.clear()
        liveDeviceHandles.clear()
        discoveredMap.clear()
        publishDiscoveredList()
    }

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    fun isClassicDiscoverable(): Boolean {
        if (!hasConnectPermission()) return false
        return runCatching {
            bluetoothAdapter?.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
        }.getOrDefault(false)
    }

    fun getLocalAdapterNameOrNull(): String? {
        if (!hasConnectPermission()) return null
        return runCatching { bluetoothAdapter?.name }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotBlank() && !isRawMacAddress(it) }
    }

    fun getLocalMacAddressOrFallback(): String {
        val raw = runCatching { bluetoothAdapter?.address }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
            ?: runCatching {
                android.provider.Settings.Secure.getString(context.contentResolver, "bluetooth_address")
            }.getOrNull()?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
        return raw?.uppercase().orEmpty()
    }

    fun getPeerBtSignalPercent(peerKeyOrMac: String): Int {
        val normalized = peerKeyOrMac.trim()
        val directPct = signalMonitor?.getPeerBtSignalPercent(normalized) ?: 0
        if (directPct > 0) return directPct
        val mac = peerKeyToMac[normalized] ?: controlSessions[normalized]?.macAddress
        return signalMonitor?.getPeerBtSignalPercent(mac) ?: 0
    }

    fun getPeerMacAddress(peerKey: String): String? {
        return peerKeyToMac[peerKey] ?: controlSessions[peerKey]?.macAddress
    }

    fun getPeerDeviceName(peerKey: String): String? {
        val mac = getPeerMacAddress(peerKey)
        return controlSessions[peerKey]?.deviceName ?: mac?.let { discoveredMap[it]?.name }
    }

    fun hasConnectPermission(): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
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
        }.getOrDefault(false)
    }

    fun hasScanPermission(): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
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
        }.getOrDefault(false)
    }

    fun startDiscoveryScan(): Boolean {
        val adapter = bluetoothAdapter ?: return false
        if (!adapter.isEnabled || !hasConnectPermission()) return false
        isRunning = true
        isDiscoveryScanLoopActive = true
        registerStateReceiver()
        startStalePeerPruner()
        startAcceptLoops()
        pruneStaleDiscoveredDevices()
        refreshPairedDevicesInList()
        if (!hasScanPermission()) return false
        val started = runCatching {
            if (adapter.isDiscovering) {
                adapter.cancelDiscovery()
            }
            adapter.startDiscovery()
        }.getOrDefault(false)
        startClassicRediscoveryLoop()
        return started
    }

    /**
     * Clears disconnected stale Bluetooth entries and restarts fresh discovery immediately.
     */
    fun clearAndRescanDiscovery(forceClassicInquiry: Boolean = true): Boolean {
        val iter = discoveredMap.entries.iterator()
        while (iter.hasNext()) {
            val (key, entry) = iter.next()
            val isConnectedOrBusy = hasMacConnected(key) ||
                (entry.classicMacAddress.isNotBlank() && hasMacConnected(entry.classicMacAddress)) ||
                (entry.bleMacAddress.isNotBlank() && hasMacConnected(entry.bleMacAddress)) ||
                connectingMacs.contains(key) ||
                entry.connectionStatus == BtConnectionStatus.CONNECTED ||
                entry.connectionStatus == BtConnectionStatus.CONNECTING
            if (!isConnectedOrBusy) {
                iter.remove()
            }
        }
        liveClassicHitTimestampsMs.clear()
        publishDiscoveredList()
        val adapter = bluetoothAdapter ?: return false
        if (!adapter.isEnabled || !hasConnectPermission()) return false
        isRunning = true
        isDiscoveryScanLoopActive = true
        registerStateReceiver()
        startStalePeerPruner()
        startAcceptLoops()
        refreshPairedDevicesInList()
        if (!forceClassicInquiry || !hasScanPermission()) return false
        val started = runCatching {
            if (adapter.isDiscovering) adapter.cancelDiscovery()
            adapter.startDiscovery()
        }.getOrDefault(false)
        classicRediscoveryJob?.cancel()
        classicRediscoveryJob = null
        startClassicRediscoveryLoop()
        return started
    }

    fun cancelConnectAttempt(macAddress: String? = null) {
        val target = macAddress?.trim()?.uppercase().orEmpty()
        if (target.isEmpty()) {
            activeDialSockets.values.forEach { runCatching { it.close() } }
            activeDialSockets.clear()
            activeConnectJobs.values.forEach { it.cancel() }
            activeConnectJobs.clear()
            connectingMacs.clear()
            connectingMacStartedAt.clear()
            return
        }
        activeDialSockets.remove(target)?.let { runCatching { it.close() } }
        activeConnectJobs.remove(target)?.cancel()
        connectingMacs.remove(target)
        connectingMacStartedAt.remove(target)
        updateDeviceConnectionStatus(target, BtConnectionStatus.DISCONNECTED)
    }

    fun stopDiscoveryScan(): Boolean {
        isDiscoveryScanLoopActive = false
        classicRediscoveryJob?.cancel()
        classicRediscoveryJob = null
        val adapter = bluetoothAdapter ?: return false
        if (!hasScanPermission()) return false
        return runCatching {
            if (adapter.isDiscovering) {
                adapter.cancelDiscovery()
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    private fun startStalePeerPruner() {
        if (stalePruneJob?.isActive == true) return
        stalePruneJob = scope.launch {
            while (isActive && isRunning) {
                kotlinx.coroutines.delay(STALE_PRUNE_INTERVAL_MS)
                pruneStaleDiscoveredDevices()
            }
        }
    }

    private fun startClassicRediscoveryLoop() {
        if (classicRediscoveryJob?.isActive == true) return
        val startedAtMs = System.currentTimeMillis()
        classicRediscoveryJob = scope.launch {
            while (isActive && isRunning && isDiscoveryScanLoopActive) {
                kotlinx.coroutines.delay(CLASSIC_REDISCOVERY_INTERVAL_MS)
                if (!isDiscoveryScanLoopActive || connectingMacs.isNotEmpty()) continue
                if (System.currentTimeMillis() - startedAtMs >= 45_000L) {
                    stopDiscoveryScan()
                    break
                }
                val adapter = bluetoothAdapter ?: break
                if (!adapter.isEnabled || !hasScanPermission()) continue
                runCatching {
                    if (!adapter.isDiscovering) {
                        adapter.startDiscovery()
                    }
                }
            }
        }
    }

    fun pruneStaleDiscoveredDevices(
        nowMs: Long = System.currentTimeMillis(),
        maxBleAgeMs: Long = BLE_DISCOVERY_STALE_MS,
        maxClassicAgeMs: Long = CLASSIC_DISCOVERY_STALE_MS
    ) {
        var changed = false
        val iter = discoveredMap.entries.iterator()
        while (iter.hasNext()) {
            val (key, entry) = iter.next()
            val isConnectedOrBusy = hasMacConnected(key) ||
                (entry.classicMacAddress.isNotBlank() && hasMacConnected(entry.classicMacAddress)) ||
                (entry.bleMacAddress.isNotBlank() && hasMacConnected(entry.bleMacAddress)) ||
                connectingMacs.contains(key) ||
                (entry.classicMacAddress.isNotBlank() && connectingMacs.contains(entry.classicMacAddress)) ||
                entry.connectionStatus == BtConnectionStatus.CONNECTED ||
                entry.connectionStatus == BtConnectionStatus.CONNECTING
            if (isConnectedOrBusy) continue

            val ageMs = nowMs - entry.lastSeenEpochMs
            val ttlMs = if (entry.classicMacAddress.isNotBlank()) maxClassicAgeMs else maxBleAgeMs
            if (!entry.hasLiveRssi || ageMs > ttlMs) {
                iter.remove()
                changed = true
            }
        }
        if (changed) {
            publishDiscoveredList()
        }
    }

    fun connectToDevice(macAddress: String, l2capPsmOverride: Int = 0) {
        val normalizedMac = macAddress.trim().uppercase()
        if (normalizedMac.isBlank()) return
        if (!isBluetoothEnabled() || !hasConnectPermission()) {
            onSocketConnectFailed(normalizedMac, "Bluetooth unavailable or permission missing")
            return
        }
        val adapter = bluetoothAdapter ?: run {
            onSocketConnectFailed(normalizedMac, "Bluetooth adapter unavailable")
            return
        }
        isRunning = true
        registerStateReceiver()
        startAcceptLoops()
        if (l2capPsmOverride > 0) {
            discoveredMap.compute(normalizedMac) { _, existing ->
                (existing ?: DiscoveredBtDevice(
                    name = "Bridge Peer",
                    macAddress = normalizedMac,
                    supportsBridgeUuid = true,
                    isBleVerifiedBridge = true
                )).copy(l2capPsm = l2capPsmOverride)
            }
        }
        val device = liveDeviceHandles[normalizedMac]
            ?: runCatching { adapter.getRemoteDevice(normalizedMac) }.getOrNull()
            ?: run {
                onSocketConnectFailed(normalizedMac, "Invalid Bluetooth address")
                return
            }
        if (hasMacConnected(normalizedMac)) {
            onSocketConnected(macToPeerKey[normalizedMac] ?: "bt-$normalizedMac", normalizedMac)
            return
        }
        manuallySelectedMacs.add(normalizedMac)
        val wasDiscovering = stopDiscoveryScan()
        openRfcommSocketsToDevice(device, manualSelection = true, wasDiscovering = wasDiscovering)
    }

    fun disconnectDevice(macAddress: String) {
        val normalized = macAddress.trim().uppercase()
        connectingMacs.remove(normalized)
        connectingMacStartedAt.remove(normalized)
        val peerKey = macToPeerKey.remove(normalized) ?: peerKeyToMac.entries
            .firstOrNull { it.key.equals(macAddress, ignoreCase = true) || it.value.equals(normalized, ignoreCase = true) }
            ?.key
            ?: "bt-$normalized"

        peerKeyToMac.remove(peerKey)
        manuallySelectedMacs.remove(normalized)

        controlSessions.remove(peerKey)?.close()
        controlSessions.entries.removeIf { (_, session) ->
            if (session.macAddress.equals(normalized, ignoreCase = true)) {
                session.close()
                true
            } else {
                false
            }
        }
        audioSockets.remove(peerKey)?.let { runCatching { it.close() } }
        audioSockets.remove("bt-$normalized")?.let { runCatching { it.close() } }

        updateDeviceConnectionStatus(normalized, BtConnectionStatus.DISCONNECTED)
        onPeerDisconnected(peerKey)
    }

    /**
     * Populates paired Phone/Tablet devices in [discoveredDevices] without auto-connecting.
     */
    fun connectToPairedDevices() {
        refreshPairedDevicesInList()
    }

    fun sendHotspotWake(
        targetPeerKey: String? = null,
        enableHotspot: Boolean = true,
        preferredBand: HotspotBand = HotspotBand.BAND_5GHZ,
        preferredSsid: String? = null,
        preferredPassphrase: String? = null,
        targetIp: String? = null
    ): Boolean {
        val packet = ControlPacket.HotspotWakeCommand(
            enableHotspot = enableHotspot,
            preferredBand = preferredBand,
            preferredSsid = preferredSsid,
            preferredPassphrase = preferredPassphrase,
            targetIp = targetIp
        )
        return sendPacket(targetPeerKey = targetPeerKey, packet = packet)
    }

    fun sendPacket(targetPeerKey: String?, packet: ControlPacket): Boolean {
        val raw = PacketCodec.encodePacket(packet)
        val isAuthExempt = LanDiscoveryAndTcpTransport.isPairingControlPacket(packet) ||
            packet is ControlPacket.HandshakeHelloPacket
        if (targetPeerKey != null) {
            val session = controlSessions[targetPeerKey]
                ?: macToPeerKey[targetPeerKey.uppercase()]?.let { controlSessions[it] }
                ?: return false
            if (!session.isAuthenticated && !isAuthExempt) return false
            val ok = session.sendLine(raw)
            if (!ok) removeControlSession(session.peerKey, session.macAddress, expectedSession = session)
            return ok
        }
        if (controlSessions.isEmpty()) return false
        var sentAny = false
        val isBroadcastEligible = LanDiscoveryAndTcpTransport.isPairingControlPacket(packet) ||
            packet is ControlPacket.HandshakeHelloPacket
        controlSessions.values.toList().forEach { session ->
            if (!session.isAuthenticated && !isBroadcastEligible) return@forEach
            if (session.sendLine(raw)) {
                sentAny = true
            } else {
                removeControlSession(session.peerKey, session.macAddress, expectedSession = session)
            }
        }
        return sentAny
    }

    fun markPeerAuthenticated(peerId: String) {
        val clean = peerId.trim()
        if (clean.isEmpty()) return
        controlSessions[clean]?.isAuthenticated = true
        val mapped = macToPeerKey[clean.uppercase()]
        if (mapped != null) controlSessions[mapped]?.isAuthenticated = true
        controlSessions.values.forEach { session ->
            if (session.peerKey.equals(clean, ignoreCase = true) || session.macAddress.equals(clean, ignoreCase = true)) {
                session.isAuthenticated = true
            }
        }
    }

    @Volatile
    var isPeerForgottenProvider: (String) -> Boolean = { false }

    /**
     * Sends a raw binary payload over a dedicated 16-byte Channel UUID on the multiplexed,
     * LinkSeal-encrypted RFCOMM transport (e.g., [RfcommFrameMux.MESH_CHANNEL_UUID]).
     */
    fun sendMultiplexedPayload(targetPeerKey: String?, channelUuid: UUID, payload: ByteArray): Boolean {
        if (targetPeerKey != null) {
            val session = controlSessions[targetPeerKey]
                ?: macToPeerKey[targetPeerKey.uppercase()]?.let { controlSessions[it] }
                ?: return false
            if (!session.isAuthenticated || !session.isLinkSealed) return false
            val ok = session.sendChannelBytes(channelUuid, payload)
            if (!ok) removeControlSession(session.peerKey, session.macAddress, expectedSession = session)
            return ok
        }
        var sentAny = false
        controlSessions.values.toList().forEach { session ->
            if (session.isAuthenticated && session.isLinkSealed) {
                if (session.sendChannelBytes(channelUuid, payload)) {
                    sentAny = true
                } else {
                    removeControlSession(session.peerKey, session.macAddress, expectedSession = session)
                }
            }
        }
        return sentAny
    }

    fun connectedControlPeers(): Set<String> = controlSessions.keys.toSet()

    fun hasPeer(peerKey: String): Boolean {
        if (controlSessions.containsKey(peerKey)) return true
        val mapped = macToPeerKey[peerKey.uppercase()]
        return mapped != null && controlSessions.containsKey(mapped)
    }

    private fun hasMacConnected(macAddress: String, maxIdleMs: Long = Long.MAX_VALUE): Boolean {
        val normalized = macAddress.uppercase()
        val now = System.currentTimeMillis()
        val peerKey = macToPeerKey[normalized]
        if (peerKey != null) {
            val session = controlSessions[peerKey]
            if (session != null && session.socket.isConnected && (now - session.lastRxAtMs) <= maxIdleMs) return true
        }
        return controlSessions.values.any {
            it.macAddress.equals(normalized, ignoreCase = true) &&
                it.socket.isConnected &&
                (now - it.lastRxAtMs) <= maxIdleMs
        }
    }

    fun findMacByDeviceIdOrName(
        targetDeviceId: String,
        targetName: String,
        preferClassicOnly: Boolean = false
    ): String? {
        val cleanId = targetDeviceId.trim()
        val cleanName = targetName.trim()
        val matchingEntries = discoveredMap.values.filter { entry ->
            deviceIdsMatch(cleanId, entry.peerDeviceId) ||
                namesLikelySameDevice(cleanName, entry.name)
        }
        val classicMatch = matchingEntries.firstOrNull { it.classicMacAddress.isNotBlank() }
        if (classicMatch != null) return classicMatch.classicMacAddress
        if (!preferClassicOnly) {
            val anyLive = matchingEntries.maxByOrNull { it.lastSeenEpochMs }
            if (anyLive != null) return anyLive.macAddress
        }
        if (cleanName.isNotEmpty() && hasConnectPermission()) {
            val bondedMatch = runCatching {
                bluetoothAdapter?.bondedDevices?.firstOrNull { dev ->
                    val n = runCatching { dev.name }.getOrNull()?.trim().orEmpty()
                    namesLikelySameDevice(cleanName, n)
                }
            }.getOrNull()
            if (bondedMatch?.address != null) {
                return bondedMatch.address.uppercase()
            }
        }
        return null
    }

    private fun resolveEntryForMac(mac: String): DiscoveredBtDevice? {
        val normalized = mac.uppercase()
        return discoveredMap[normalized] ?: discoveredMap.values.firstOrNull {
            it.classicMacAddress.equals(normalized, ignoreCase = true) ||
                it.bleMacAddress.equals(normalized, ignoreCase = true)
        }
    }

    private fun findClassicMacForPeer(
        excludeBleMac: String,
        peerDeviceId: String,
        peerFriendlyName: String
    ): String? {
        val fromDiscovered = discoveredMap.values.firstOrNull { other ->
            other.classicMacAddress.isNotBlank() &&
                !other.classicMacAddress.equals(excludeBleMac, ignoreCase = true) &&
                (deviceIdsMatch(peerDeviceId, other.peerDeviceId) ||
                    namesLikelySameDevice(peerFriendlyName, other.name))
        }?.classicMacAddress
        if (!fromDiscovered.isNullOrBlank()) return fromDiscovered

        if (peerFriendlyName.isNotEmpty() && hasConnectPermission()) {
            val bondedMatch = runCatching {
                bluetoothAdapter?.bondedDevices?.firstOrNull { bonded ->
                    val bn = runCatching { bonded.name }.getOrNull()?.trim().orEmpty()
                    !bonded.address.equals(excludeBleMac, ignoreCase = true) &&
                        namesLikelySameDevice(peerFriendlyName, bn)
                }?.address?.uppercase()
            }.getOrNull()
            if (!bondedMatch.isNullOrBlank()) return bondedMatch
        }

        return null
    }

    private fun tryConnectSocketWithTimeout(
        createSocket: () -> BluetoothSocket?,
        timeoutMs: Long = 5_000L,
        trackingMac: String? = null
    ): BluetoothSocket? {
        val sock = runCatching { createSocket() }.getOrNull() ?: return null
        if (!trackingMac.isNullOrBlank()) {
            activeDialSockets[trackingMac] = sock
        }
        val watchdog = runCatching {
            getOrCreateConnectWatchdog().schedule(
                { runCatching { if (!sock.isConnected) sock.close() } },
                timeoutMs,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
        }.getOrNull()
        return try {
            sock.connect()
            if (sock.isConnected) sock else {
                runCatching { sock.close() }
                null
            }
        } catch (_: Exception) {
            runCatching { sock.close() }
            null
        } finally {
            runCatching { watchdog?.cancel(false) }
            if (!trackingMac.isNullOrBlank()) {
                activeDialSockets.remove(trackingMac, sock)
            }
        }
    }

    @Volatile
    private var socketConnectWatchdog: java.util.concurrent.ScheduledExecutorService? = null

    private fun getOrCreateConnectWatchdog(): java.util.concurrent.ScheduledExecutorService {
        val existing = socketConnectWatchdog
        if (existing != null && !existing.isShutdown) return existing
        return synchronized(this) {
            val current = socketConnectWatchdog
            if (current != null && !current.isShutdown) {
                current
            } else {
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                    Thread(r, "BtSocketConnectWatchdog").apply { isDaemon = true }
                }.also { socketConnectWatchdog = it }
            }
        }
    }

    private fun shutdownConnectWatchdog() {
        synchronized(this) {
            runCatching { socketConnectWatchdog?.shutdownNow() }
            socketConnectWatchdog = null
        }
    }

    @SuppressLint("DiscouragedPrivateApi")
    private fun createInsecureRfcommReflectionSocket(
        device: BluetoothDevice,
        channel: Int
    ): BluetoothSocket? {
        return runCatching {
            val method = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            method.invoke(device, channel) as? BluetoothSocket
        }.recoverCatching {
            val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            method.invoke(device, channel) as? BluetoothSocket
        }.getOrNull()
    }

    private fun openRfcommSocketsToDevice(
        device: BluetoothDevice,
        manualSelection: Boolean,
        wasDiscovering: Boolean = false
    ) {
        val mac = device.address.uppercase()
        if (!manualSelection) return
        if (hasMacConnected(mac, maxIdleMs = 10_000L)) return
        val nowMs = System.currentTimeMillis()
        val prevStarted = connectingMacStartedAt[mac]
        if (prevStarted != null && (nowMs - prevStarted) > 28_000L) {
            connectingMacs.remove(mac)
            connectingMacStartedAt.remove(mac)
        }
        if (!connectingMacs.add(mac)) return
        connectingMacStartedAt[mac] = nowMs

        updateDeviceConnectionStatus(mac, BtConnectionStatus.CONNECTING)
        val initialPeerKey = macToPeerKey[mac] ?: "bt-$mac"

        val connectJob = scope.launch {
            var trackedClassicMac: String? = null
            var dialTargetHandle: BluetoothDevice? = null
            var resolvedClassicMac = ""
            var isBleOnlyRpa = false
            var knownL2capPsm = 0
            try {
                if (wasDiscovering || stopDiscoveryScan()) {
                    kotlinx.coroutines.delay(250L)
                }

                val connectedCtrlSocket = kotlinx.coroutines.withTimeoutOrNull(26_000L) {
                    var sock: BluetoothSocket? = null
                    val entry = resolveEntryForMac(mac)
                    knownL2capPsm = entry?.l2capPsm ?: 0
                    val bleMac = entry?.bleMacAddress?.takeIf { it.isNotBlank() } ?: mac
                    val bleHandle = liveDeviceHandles[bleMac] ?: liveDeviceHandles[mac] ?: device
                    isBleOnlyRpa = entry?.isBleRpaOnly == true

                    var connectedViaStage = "none"
                    // Stage 0: BLE Insecure L2CAP CoC (Android 10+ <-> Android 10+) using live ScanResult.device handle
                    if (knownL2capPsm > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        onConnectStageChanged(mac, "Trying BLE L2CAP link")
                        for (attempt in 1..2) {
                            val currentEntry = resolveEntryForMac(mac)
                            val latestBleMac = currentEntry?.bleMacAddress?.takeIf { it.isNotBlank() } ?: bleMac
                            val latestBleHandle = liveDeviceHandles[latestBleMac] ?: bleHandle
                            val latestPsm = currentEntry?.l2capPsm?.takeIf { it > 0 } ?: knownL2capPsm
                            sock = tryConnectSocketWithTimeout(
                                createSocket = { latestBleHandle.createInsecureL2capChannel(latestPsm) },
                                timeoutMs = 4_500L,
                                trackingMac = mac
                            )
                            if (sock != null) {
                                connectedViaStage = "BLE_L2CAP(psm=$latestPsm,try=$attempt)"
                                break
                            }
                            if (attempt == 1) kotlinx.coroutines.delay(350L)
                        }
                    }

                    // Resolve a real Classic BR/EDR MAC (required whenever either device is Android 8/9 or L2CAP fails)
                    val peerFriendlyName = entry?.name?.trim()?.takeIf {
                        it.isNotEmpty() && !it.startsWith("Bridge ", ignoreCase = true) && !isRawMacAddress(it)
                    }.orEmpty()
                    val peerDeviceId = entry?.peerDeviceId?.trim().orEmpty()
                    if (peerFriendlyName.isNotEmpty() || peerDeviceId.isNotEmpty()) {
                        com.omni.bridge.diagnostics.BugReportRedactor.registerSensitiveTerms(
                            listOf(peerFriendlyName, peerDeviceId)
                        )
                    }
                    var classicMac = entry?.classicMacAddress?.takeIf { it.isNotBlank() }
                        ?: if (!isBleOnlyRpa) mac else ""
                    if (classicMac.isBlank()) {
                        classicMac = findClassicMacForPeer(mac, peerDeviceId, peerFriendlyName).orEmpty()
                    }

                    // If we only have a rotating BLE RPA, run a Classic BT lookup to resolve the real BR/EDR MAC
                    if (sock == null && classicMac.isBlank() && isBleOnlyRpa && hasScanPermission()) {
                        onConnectStageChanged(mac, "Resolving Classic BT address")
                        registerStateReceiver()
                        val adapter = bluetoothAdapter
                        if (adapter != null && adapter.isEnabled) {
                            runCatching {
                                if (adapter.isDiscovering) adapter.cancelDiscovery()
                                adapter.startDiscovery()
                            }
                            var waitedMs = 0L
                            val lookupCapMs = minOf(ON_DEMAND_CLASSIC_LOOKUP_MS, 7_500L)
                            while (waitedMs < lookupCapMs && classicMac.isBlank() && isRunning) {
                                kotlinx.coroutines.delay(300L)
                                waitedMs += 300L
                                val refreshedEntry = resolveEntryForMac(mac)
                                classicMac = refreshedEntry?.classicMacAddress?.takeIf { it.isNotBlank() }
                                    ?: findClassicMacForPeer(mac, peerDeviceId, peerFriendlyName).orEmpty()
                            }
                            runCatching {
                                if (adapter.isDiscovering) {
                                    adapter.cancelDiscovery()
                                    kotlinx.coroutines.delay(250L)
                                }
                            }
                        }
                    }

                    resolvedClassicMac = classicMac

                    // Stage 1 -> Stage 2 -> Stage 3: Classic BR/EDR RFCOMM cascade
                    if (sock == null && classicMac.isNotBlank()) {
                        if (!classicMac.equals(mac, ignoreCase = true)) {
                            if (connectingMacs.add(classicMac)) {
                                trackedClassicMac = classicMac
                            }
                        }
                        val classicHandle = liveDeviceHandles[classicMac]
                            ?: runCatching { bluetoothAdapter?.getRemoteDevice(classicMac) }.getOrNull()
                        dialTargetHandle = classicHandle
                        if (classicHandle != null) {
                            if (hasScanPermission() && runCatching { bluetoothAdapter?.isDiscovering == true }.getOrDefault(false)) {
                                runCatching { bluetoothAdapter?.cancelDiscovery() }
                                kotlinx.coroutines.delay(200L)
                            }
                            onConnectStageChanged(mac, "Connecting Classic RFCOMM")
                            sock = tryConnectSocketWithTimeout(
                                createSocket = { classicHandle.createInsecureRfcommSocketToServiceRecord(CONTROL_UUID) },
                                timeoutMs = 4_000L,
                                trackingMac = mac
                            )
                            if (sock != null) connectedViaStage = "ClassicInsecureRFCOMM"

                            if (sock == null && hasConnectPermission()) {
                                onConnectStageChanged(mac, "Refreshing Bluetooth SDP")
                                runCatching { classicHandle.fetchUuidsWithSdp() }
                                kotlinx.coroutines.delay(900L)
                                sock = tryConnectSocketWithTimeout(
                                    createSocket = { classicHandle.createInsecureRfcommSocketToServiceRecord(CONTROL_UUID) },
                                    timeoutMs = 3_500L,
                                    trackingMac = mac
                                )
                                if (sock != null) connectedViaStage = "ClassicRFCOMM_AfterSDP"
                            }

                            if (sock == null) {
                                onConnectStageChanged(mac, "Trying secure RFCOMM")
                                val secSock = tryConnectSocketWithTimeout(
                                    createSocket = { classicHandle.createRfcommSocketToServiceRecord(SECURE_CONTROL_UUID) },
                                    timeoutMs = 3_000L,
                                    trackingMac = mac
                                )
                                if (secSock != null) {
                                    sock = secSock
                                    connectedViaStage = "ClassicSecureUUID"
                                } else {
                                    val secFallbackSock = tryConnectSocketWithTimeout(
                                        createSocket = { classicHandle.createRfcommSocketToServiceRecord(CONTROL_UUID) },
                                        timeoutMs = 2_500L,
                                        trackingMac = mac
                                    )
                                    if (secFallbackSock != null) {
                                        sock = secFallbackSock
                                        connectedViaStage = "ClassicSecureCtrlUUID"
                                    }
                                }
                            }

                            if (sock == null) {
                                onConnectStageChanged(mac, "Trying RFCOMM fallback channels")
                                for (rfcommChannel in 1..5) {
                                    if (!isRunning) break
                                    sock = tryConnectSocketWithTimeout(
                                        createSocket = { createInsecureRfcommReflectionSocket(classicHandle, rfcommChannel) },
                                        timeoutMs = 1_800L,
                                        trackingMac = mac
                                    )
                                    if (sock != null) {
                                        connectedViaStage = "ReflectionRFCOMM(ch=$rfcommChannel)"
                                        break
                                    }
                                }
                            }

                            val bondState = runCatching { classicHandle.bondState }.getOrDefault(BluetoothDevice.BOND_NONE)
                            if (sock == null && bondState == BluetoothDevice.BOND_NONE && hasConnectPermission()) {
                                val initiated = runCatching { classicHandle.createBond() }.getOrDefault(false)
                                if (initiated) {
                                    onConnectStageChanged(mac, "Waiting for Bluetooth bond prompt")
                                    Log.d(TAG, "Initiated Bluetooth bonding for unbonded peer $classicMac")
                                    com.omni.bridge.diagnostics.BugReportRecorder.record(
                                        level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                                        category = com.omni.bridge.diagnostics.BugReportCategory.PAIRING,
                                        feature = "BluetoothRfcommTransport",
                                        summary = "Initiated Classic Bluetooth bond prompt",
                                        detail = "bleRpa=$isBleOnlyRpa"
                                    )
                                }
                            }
                        }
                    }
                    if (sock != null) {
                        com.omni.bridge.diagnostics.BugReportRecorder.record(
                            level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                            category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                            feature = "BluetoothRfcommTransport",
                            summary = "Bluetooth control socket connected via $connectedViaStage",
                            detail = "psm=$knownL2capPsm bleRpa=$isBleOnlyRpa"
                        )
                    }
                    sock
                }

                val ctrlSocket = connectedCtrlSocket
                if (ctrlSocket != null && ctrlSocket.isConnected) {
                    val connectedMac = ctrlSocket.remoteDevice?.address?.uppercase() ?: resolvedClassicMac.ifBlank { mac }
                    updateDeviceConnectionStatus(mac, BtConnectionStatus.CONNECTED)
                    if (!connectedMac.equals(mac, ignoreCase = true)) {
                        updateDeviceConnectionStatus(connectedMac, BtConnectionStatus.CONNECTED)
                    }
                    handleControlSocket(ctrlSocket, fallbackKey = initialPeerKey, isInitiator = true)
                } else {
                    Log.d(TAG, "BT Control connect failed or timed out for $mac (classicMac=$resolvedClassicMac, psm=$knownL2capPsm)")
                    if (!hasMacConnected(mac) && (resolvedClassicMac.isBlank() || !hasMacConnected(resolvedClassicMac))) {
                        updateDeviceConnectionStatus(mac, BtConnectionStatus.DISCONNECTED)
                        val reason = if (resolvedClassicMac.isBlank() && isBleOnlyRpa && knownL2capPsm == 0) {
                            "Host not visible over Classic Bluetooth — tap 'Make Visible' on Host and retry"
                        } else {
                            "Bluetooth connection timed out — ensure Bridge is open and visible on peer"
                        }
                        com.omni.bridge.diagnostics.BugReportRecorder.record(
                            level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                            category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                            feature = "BluetoothRfcommTransport",
                            summary = "Bluetooth control connect failed or timed out",
                            detail = "l2capPsm=$knownL2capPsm classicKnown=${resolvedClassicMac.isNotBlank()} bleRpa=$isBleOnlyRpa reason=${reason.take(90)}"
                        )
                        onSocketConnectFailed(mac, reason)
                    }
                }

                val resolvedPeerKey = macToPeerKey[mac]
                    ?: (if (resolvedClassicMac.isNotBlank()) macToPeerKey[resolvedClassicMac] else null)
                    ?: initialPeerKey
                val audioHandle = dialTargetHandle
                val hasActiveCtrl = hasMacConnected(mac) || (resolvedClassicMac.isNotBlank() && hasMacConnected(resolvedClassicMac))
                if (hasActiveCtrl && audioHandle != null && !audioSockets.containsKey(resolvedPeerKey)) {
                    runCatching {
                        val audioSocket = tryConnectSocketWithTimeout(
                            createSocket = { audioHandle.createInsecureRfcommSocketToServiceRecord(AUDIO_UUID) },
                            timeoutMs = 3_500L
                        ) ?: tryConnectSocketWithTimeout(
                            createSocket = { audioHandle.createRfcommSocketToServiceRecord(AUDIO_UUID) },
                            timeoutMs = 3_500L
                        )
                        if (audioSocket != null) {
                            handleAudioSocket(audioSocket, fallbackKey = resolvedPeerKey, isInitiator = true)
                        }
                    }.onFailure { e ->
                        Log.d(TAG, "BT Audio connect skipped for $mac: ${e.message}")
                        com.omni.bridge.diagnostics.BugReportRecorder.record(
                            level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                            category = com.omni.bridge.diagnostics.BugReportCategory.AUDIO_CAST,
                            feature = "BluetoothRfcommTransport",
                            summary = "Bluetooth audio RFCOMM channel skipped",
                            detail = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
                        )
                    }
                }
            } finally {
                activeConnectJobs.remove(mac)
                activeDialSockets.remove(mac)?.let { runCatching { if (!it.isConnected) it.close() } }
                connectingMacs.remove(mac)
                connectingMacStartedAt.remove(mac)
                trackedClassicMac?.let {
                    connectingMacs.remove(it)
                    connectingMacStartedAt.remove(it)
                }
                if (!hasMacConnected(mac) && (resolvedClassicMac.isBlank() || !hasMacConnected(resolvedClassicMac))) {
                    updateDeviceConnectionStatus(mac, BtConnectionStatus.DISCONNECTED)
                }
            }
        }
        activeConnectJobs[mac] = connectJob
    }

    private fun startAcceptLoops() {
        if (controlAcceptJob?.isActive != true) {
            controlAcceptJob = scope.launch {
                while (isActive && isRunning && isBluetoothEnabled() && hasConnectPermission()) {
                    var server: BluetoothServerSocket? = null
                    try {
                        server = bluetoothAdapter?.listenUsingInsecureRfcommWithServiceRecord(
                            SERVICE_NAME_CONTROL,
                            CONTROL_UUID
                        ) ?: break
                        runCatching { controlServerSocket?.close() }
                        controlServerSocket = server
                        while (isActive && isRunning) {
                            val socket = server.accept() ?: break
                            handleControlSocket(socket, fallbackKey = null, isInitiator = false)
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "BT Insecure Control accept loop interrupted: ${e.message}")
                        kotlinx.coroutines.delay(2_000L)
                    } finally {
                        runCatching { server?.close() }
                    }
                }
            }
        }

        if (secureControlAcceptJob?.isActive != true) {
            secureControlAcceptJob = scope.launch {
                while (isActive && isRunning && isBluetoothEnabled() && hasConnectPermission()) {
                    var server: BluetoothServerSocket? = null
                    try {
                        server = bluetoothAdapter?.listenUsingRfcommWithServiceRecord(
                            "${SERVICE_NAME_CONTROL}Secure",
                            SECURE_CONTROL_UUID
                        ) ?: break
                        runCatching { secureControlServerSocket?.close() }
                        secureControlServerSocket = server
                        while (isActive && isRunning) {
                            val socket = server.accept() ?: break
                            handleControlSocket(socket, fallbackKey = null, isInitiator = false)
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "BT Secure Control accept loop interrupted: ${e.message}")
                        kotlinx.coroutines.delay(2_000L)
                    } finally {
                        runCatching { server?.close() }
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && l2capControlAcceptJob?.isActive != true) {
            l2capControlAcceptJob = scope.launch {
                while (isActive && isRunning && isBluetoothEnabled() && hasConnectPermission()) {
                    var server: BluetoothServerSocket? = null
                    try {
                        server = bluetoothAdapter?.listenUsingInsecureL2capChannel() ?: break
                        runCatching { l2capControlServerSocket?.close() }
                        l2capControlServerSocket = server
                        listeningControlL2capPsm = server.psm
                        onControlL2capPsmChanged(listeningControlL2capPsm)
                        while (isActive && isRunning) {
                            val socket = server.accept() ?: break
                            handleControlSocket(socket, fallbackKey = null, isInitiator = false)
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "BT L2CAP Control accept loop interrupted: ${e.message}")
                        kotlinx.coroutines.delay(2_000L)
                    } finally {
                        runCatching { server?.close() }
                    }
                }
            }
        }

        if (audioAcceptJob?.isActive != true) {
            audioAcceptJob = scope.launch {
                while (isActive && isRunning && isBluetoothEnabled() && hasConnectPermission()) {
                    var server: BluetoothServerSocket? = null
                    try {
                        server = bluetoothAdapter?.listenUsingInsecureRfcommWithServiceRecord(
                            SERVICE_NAME_AUDIO,
                            AUDIO_UUID
                        ) ?: break
                        runCatching { audioServerSocket?.close() }
                        audioServerSocket = server
                        while (isActive && isRunning) {
                            val socket = server.accept() ?: break
                            handleAudioSocket(socket, fallbackKey = null, isInitiator = false)
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "BT Audio accept loop interrupted: ${e.message}")
                        kotlinx.coroutines.delay(2_000L)
                    } finally {
                        runCatching { server?.close() }
                    }
                }
            }
        }
    }

    private fun handleControlSocket(socket: BluetoothSocket, fallbackKey: String?, isInitiator: Boolean) {
        val remoteDevice = socket.remoteDevice
        val mac = (remoteDevice?.address ?: "UNKNOWN").uppercase()

        val btName = runCatching { remoteDevice?.name }.getOrNull()
        val initialKey = if (!isInitiator) {
            "bt-in-$mac-${System.nanoTime() and 0xFFFF}"
        } else {
            macToPeerKey[mac] ?: fallbackKey ?: "bt-$mac"
        }

        if (remoteDevice != null) {
            val prev = discoveredMap[mac]
            upsertDiscoveredBtDevice(
                device = remoteDevice,
                rssi = prev?.rssi ?: 0,
                hasLiveRssi = prev?.hasLiveRssi == true
            )
        }
        updateDeviceConnectionStatus(mac, BtConnectionStatus.CONNECTED)

        scope.launch {
            var session: BtControlSession? = null
            var currentKey = initialKey
            try {
                val isPairedMac = savedAppPeerMacsProvider?.invoke()?.contains(mac) == true
                val negotiated = RfcommFrameMux.negotiate(
                    rawInput = socket.inputStream,
                    rawOutput = socket.outputStream,
                    linkKey = linkKeyProvider?.invoke(),
                    isInitiator = isInitiator,
                    negotiationTimeoutMs = 4_000L,
                    onTimeoutClose = { runCatching { socket.close() } },
                    isPairedPeer = isPairedMac
                )

                val created = BtControlSession(
                    peerKey = initialKey,
                    macAddress = mac,
                    deviceName = btName,
                    socket = socket,
                    isInitiator = isInitiator,
                    muxChannel = negotiated,
                    readerJob = coroutineContext[Job],
                    isAuthenticated = false
                )
                session = created
                if (isInitiator || !macToPeerKey.containsKey(mac)) {
                    macToPeerKey[mac] = initialKey
                }
                peerKeyToMac[initialKey] = mac
                val displaced = controlSessions.put(initialKey, created)
                if (displaced != null && displaced !== created) {
                    displaced.close()
                }

                if (created.isAuthenticated) {
                    localHandshakeProvider?.invoke()?.let { hello ->
                        created.sendLine(PacketCodec.encodePacket(hello))
                    }
                    signalMonitor?.createTimedBurstPing()?.let { initialBurst ->
                        created.sendLine(PacketCodec.encodePacket(initialBurst))
                    }
                } else {
                    localHandshakeProvider?.invoke()?.let { hello ->
                        created.sendLine(
                            PacketCodec.encodePacket(
                                hello.copy(capabilities = hello.capabilities.copy(sessionAuthToken = ""))
                            )
                        )
                    }
                }
                onSocketConnected(initialKey, mac)

                while (isActive && socket.isConnected) {
                    val frame = RfcommFrameMux.readFrame(negotiated.input, negotiated.seal) ?: break
                    created.lastRxAtMs = System.currentTimeMillis()
                    if (frame.channelUuid == CONTROL_UUID) {
                        val line = String(frame.payload, StandardCharsets.UTF_8)
                        if (line.isBlank()) continue
                        currentKey = handleDecodedControlLine(line, currentKey, mac, btName, created)
                        if (!socket.isConnected) break
                    } else {
                        onMultiplexedChannelPayload?.invoke(currentKey, frame.channelUuid, frame.payload)
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "BT Control socket closed for $currentKey ($mac): ${e.message}")
            } finally {
                val active = session
                if (active != null) {
                    removeControlSession(currentKey, mac, expectedSession = active)
                } else {
                    updateDeviceConnectionStatus(mac, BtConnectionStatus.DISCONNECTED)
                    runCatching { socket.close() }
                }
            }
        }
    }

    private fun handleDecodedControlLine(
        line: String,
        currentKey: String,
        mac: String,
        btName: String?,
        session: BtControlSession
    ): String {
        val packet = runCatching { PacketCodec.decodePacket(line) }.getOrNull() ?: return currentKey
        var resolvedKey = currentKey
        val isPairingPacket = LanDiscoveryAndTcpTransport.isPairingControlPacket(packet)
        val isHandshakeHello = packet is ControlPacket.HandshakeHelloPacket
        val canonicalId = when (packet) {
            is ControlPacket.HandshakeHelloPacket -> packet.deviceId
            is ControlPacket.HeartbeatPacket -> packet.state.deviceId
            is ControlPacket.PairRequestPacket -> packet.initiatorDeviceId
            is ControlPacket.PairChallengeResponsePacket -> packet.responderDeviceId
            is ControlPacket.PairConfirmPacket -> packet.senderDeviceId
            else -> null
        }
        val macForgotten = isPeerForgottenProvider(mac)
        val idForgotten = !canonicalId.isNullOrBlank() && isPeerForgottenProvider(canonicalId)
        if ((macForgotten || idForgotten) && packet !is ControlPacket.PairRequestPacket) {
            Log.w(TAG, "Closing BT control socket from forgotten peer ${canonicalId ?: mac}")
            removeControlSession(currentKey, mac, expectedSession = session)
            return currentKey
        }
        if (!session.isAuthenticated) {
            if (!isPairingPacket && !isHandshakeHello) {
                Log.w(TAG, "Closing unauthenticated BT control socket from $mac: blocked ${packet::class.simpleName}")
                removeControlSession(currentKey, mac, expectedSession = session)
                return currentKey
            }
            if ((System.currentTimeMillis() - session.connectedAtMs) > 60_000L) {
                Log.w(TAG, "Closing timed-out unauthenticated BT pairing socket from $mac")
                removeControlSession(currentKey, mac, expectedSession = session)
                return currentKey
            }
        }
        if (!canonicalId.isNullOrBlank() && canonicalId != resolvedKey) {
            val kept = rekeySessionAtomically(oldKey = resolvedKey, newKey = canonicalId, macAddress = mac, session = session)
            resolvedKey = canonicalId
            if (!kept) return resolvedKey
        }
        if (session.isAuthenticated && packet is ControlPacket.HandshakeHelloPacket && packet.deviceName.isNotBlank()) {
            updatePeerFriendlyName(mac, packet.deviceId, packet.deviceName)
        }
        val resolvedName = discoveredMap[mac]?.name
            ?.takeIf { !isRawMacAddress(it) }
            ?: btName?.takeIf { !isRawMacAddress(it) }
        onPacketReceived(resolvedKey, mac, resolvedName, packet)
        return resolvedKey
    }

    private fun rekeySessionAtomically(
        oldKey: String,
        newKey: String,
        macAddress: String,
        session: BtControlSession
    ): Boolean = synchronized(sessionRekeyLock) {
        session.peerKey = newKey
        controlSessions.remove(oldKey, session)
        peerKeyToMac.remove(oldKey, macAddress)

        val existing = controlSessions[newKey]
        if (existing != null && existing !== session && existing.socket.isConnected) {
            if (existing.isAuthenticated && !session.isAuthenticated) {
                session.close()
                return@synchronized false
            }
            val now = System.currentTimeMillis()
            val isSimultaneousCrossConnect =
                existing.isInitiator != session.isInitiator && (now - existing.lastRxAtMs) < 5_000L
            if (isSimultaneousCrossConnect) {
                val localId = localHandshakeProvider?.invoke()?.deviceId.orEmpty()
                val shouldKeepInitiator = localId < newKey
                if (session.isInitiator != shouldKeepInitiator) {
                    session.close()
                    return@synchronized false
                }
            }
        }

        val displaced = controlSessions.put(newKey, session)
        if (displaced != null && displaced !== session) {
            displaced.close()
        }
        peerKeyToMac[newKey] = macAddress
        macToPeerKey[macAddress] = newKey
        signalMonitor?.bindPeerAlias(newKey, macAddress)

        audioSockets.remove(oldKey)?.let { audioSock ->
            audioSockets[newKey] = audioSock
        }
        true
    }

    private fun handleAudioSocket(socket: BluetoothSocket, fallbackKey: String?, isInitiator: Boolean) {
        val mac = (socket.remoteDevice?.address ?: "UNKNOWN").uppercase()
        val peerKey = macToPeerKey[mac] ?: fallbackKey ?: "bt-$mac"
        val isSavedMac = savedAppPeerMacsProvider?.invoke()?.contains(mac) == true
        val hasAuthSession = controlSessions.values.any {
            it.macAddress.equals(mac, ignoreCase = true) && it.isAuthenticated
        }
        if (isPeerForgottenProvider(mac) || (!isInitiator && !isSavedMac && !hasAuthSession)) {
            Log.w(TAG, "Rejected unauthenticated/forgotten BT AUDIO_UUID socket from $mac")
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "BluetoothRfcommTransport",
                summary = "Rejected unauthenticated/forgotten BT AUDIO_UUID socket",
                detail = "forgotten=${isPeerForgottenProvider(mac)} saved=$isSavedMac auth=$hasAuthSession"
            )
            runCatching { socket.close() }
            return
        }
        audioSockets.put(peerKey, socket)?.let { runCatching { it.close() } }
        scope.launch(Dispatchers.IO) {
            runCatching {
                val negotiated = RfcommFrameMux.negotiate(
                    rawInput = socket.inputStream,
                    rawOutput = socket.outputStream,
                    linkKey = linkKeyProvider?.invoke(),
                    isInitiator = isInitiator,
                    negotiationTimeoutMs = 4_000L,
                    onTimeoutClose = { runCatching { socket.close() } },
                    isPairedPeer = isSavedMac || hasAuthSession
                )
                val mux = negotiated as? RfcommSessionChannel.MultiplexedEncrypted
                    ?: throw SecurityException("Plaintext AUDIO_UUID RFCOMM is not permitted")
                val sealedInput = LinkSealedAudioInputStream(mux.input, mux.seal)
                val sealedOutput = LinkSealedAudioOutputStream(mux.output, mux.seal)
                onAudioStreamConnected(peerKey, sealedInput, sealedOutput)
            }.onFailure {
                audioSockets.remove(peerKey, socket)
                runCatching { socket.close() }
            }
        }
    }

    private class LinkSealedAudioInputStream(
        private val input: java.io.DataInputStream,
        private val seal: com.omni.bridge.security.LinkSeal
    ) : java.io.InputStream() {
        private var currentBuffer: ByteArray = ByteArray(0)
        private var currentOffset: Int = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n < 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (currentOffset >= currentBuffer.size) {
                val frame = RfcommFrameMux.readFrame(input, seal) ?: return -1
                if (frame.channelUuid != AUDIO_UUID) continue
                currentBuffer = frame.payload
                currentOffset = 0
            }
            val available = (currentBuffer.size - currentOffset).coerceAtMost(len)
            System.arraycopy(currentBuffer, currentOffset, b, off, available)
            currentOffset += available
            return available
        }

        override fun close() {
            runCatching { input.close() }
        }
    }

    private class LinkSealedAudioOutputStream(
        private val output: java.io.DataOutputStream,
        private val seal: com.omni.bridge.security.LinkSeal
    ) : java.io.OutputStream() {
        private val writeLock = Any()

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            val chunk = b.copyOfRange(off, off + len)
            synchronized(writeLock) {
                RfcommFrameMux.writeFrame(output, AUDIO_UUID, chunk, seal)
            }
        }

        override fun flush() {
            synchronized(writeLock) {
                output.flush()
            }
        }

        override fun close() {
            runCatching { output.close() }
        }
    }

    private fun removeControlSession(
        peerKey: String,
        macAddress: String? = null,
        expectedSession: BtControlSession? = null
    ) {
        if (expectedSession != null) {
            val removed = controlSessions.remove(peerKey, expectedSession)
            if (!removed) {
                // This socket was already displaced by a newer healthy session; do NOT drop the peer!
                return
            }
            expectedSession.close()
        } else {
            val removed = controlSessions.remove(peerKey) ?: return
            removed.close()
        }

        val mac = (macAddress ?: expectedSession?.macAddress ?: peerKeyToMac.remove(peerKey))?.uppercase()
        if (mac != null) {
            macToPeerKey.remove(mac, peerKey)
            updateDeviceConnectionStatus(mac, BtConnectionStatus.DISCONNECTED)
            signalMonitor?.clearPeerMetrics(mac)
        }
        signalMonitor?.clearPeerMetrics(peerKey)
        audioSockets.remove(peerKey)?.let { runCatching { it.close() } }
        onPeerDisconnected(peerKey)
    }

    private fun upsertDiscoveredBtDevice(
        device: BluetoothDevice,
        rssi: Int,
        forceSupportsUuid: Boolean = false,
        hasLiveRssi: Boolean = false,
        isClassicDiscoveryHit: Boolean = false,
        nameOverride: String? = null
    ) {
        val mac = device.address?.uppercase() ?: return
        liveDeviceHandles[mac] = device
        val nowMs = System.currentTimeMillis()
        val candidateNames = listOfNotNull(
            nameOverride?.trim(),
            runCatching { device.name }.getOrNull()?.trim()
        ).filter { it.isNotBlank() && !isRawMacAddress(it) && !it.equals(mac, ignoreCase = true) }
        val rawName = candidateNames.firstOrNull().orEmpty()

        val btClass = runCatching { device.bluetoothClass }.getOrNull()
        val iconType = classifyBtDevice(
            majorClass = btClass?.majorDeviceClass,
            deviceClass = btClass?.deviceClass
        )
        val hasUuid = forceSupportsUuid || runCatching {
            device.uuids?.any { it.uuid == CONTROL_UUID || it.uuid == SECURE_CONTROL_UUID || it.uuid == AUDIO_UUID } == true
        }.getOrDefault(false)

        // Find either exact MAC match OR a BLE-beacon entry representing the same physical phone
        val directExisting = discoveredMap[mac]
        val matchingBleDuplicateEntry = if (rawName.isNotBlank()) {
            discoveredMap.entries.firstOrNull { (key, candidate) ->
                !key.equals(mac, ignoreCase = true) &&
                    candidate.isBleRpaOnly &&
                    namesLikelySameDevice(candidate.name, rawName)
            }
        } else {
            null
        }
        val mergedBase = directExisting ?: matchingBleDuplicateEntry?.value
        val isBleVerified = mergedBase?.isBleVerifiedBridge == true

        // Filter out non-phone/tablet audio accessories and unnamed raw-MAC BLE noise
        if (iconType == BtDeviceClassIcon.AUDIO && !hasUuid && !isBleVerified) {
            return
        }
        val existingRealName = mergedBase?.name
            ?.takeIf { !isRawMacAddress(it) && !it.equals(mac, ignoreCase = true) && !it.startsWith("Bridge ", ignoreCase = true) }
            .orEmpty()
        val resolvedName = pickRicherFriendlyName(existingRealName, rawName)
        if (resolvedName.isBlank() && !hasUuid && !isBleVerified && !hasMacConnected(mac)) {
            return
        }

        // Evict duplicate BLE-RPA-only row so the same device never appears twice
        if (matchingBleDuplicateEntry != null) {
            discoveredMap.remove(matchingBleDuplicateEntry.key)
        }

        // Only query SDP UUIDs when Classic BT inquiry is idle (calling fetchUuidsWithSdp during active
        // inquiry stalls or aborts discovery on Android 12-15 stacks)
        if (isClassicDiscoveryHit && !hasUuid && iconType != BtDeviceClassIcon.AUDIO && hasConnectPermission()) {
            val isDiscovering = runCatching { bluetoothAdapter?.isDiscovering == true }.getOrDefault(false)
            if (!isDiscovering) {
                val lastFetch = lastSdpFetchMsByMac[mac] ?: 0L
                if (nowMs - lastFetch > 25_000L) {
                    lastSdpFetchMsByMac[mac] = nowMs
                    runCatching { device.fetchUuidsWithSdp() }
                }
            }
        }

        val isConnected = hasMacConnected(mac) ||
            (mergedBase?.bleMacAddress?.isNotBlank() == true && hasMacConnected(mergedBase.bleMacAddress))
        val isConnecting = connectingMacs.contains(mac) ||
            (mergedBase?.bleMacAddress?.isNotBlank() == true && connectingMacs.contains(mergedBase.bleMacAddress))
        val currentStatus = when {
            isConnected -> BtConnectionStatus.CONNECTED
            isConnecting -> BtConnectionStatus.CONNECTING
            else -> BtConnectionStatus.DISCONNECTED
        }
        val isPaired = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val effectiveLiveRssi = hasLiveRssi || (mergedBase?.hasLiveRssi == true)
        val updatedEntry = DiscoveredBtDevice(
            name = resolvedName.ifBlank { mergedBase?.name?.takeIf { !isRawMacAddress(it) } ?: "Bridge Device" },
            macAddress = mac,
            rssi = if (hasLiveRssi) rssi else (mergedBase?.rssi ?: rssi),
            hasLiveRssi = effectiveLiveRssi,
            deviceClass = if (mergedBase?.deviceClass == BtDeviceClassIcon.TABLET) BtDeviceClassIcon.TABLET else iconType,
            connectionStatus = currentStatus,
            isPaired = isPaired,
            supportsBridgeUuid = hasUuid || (mergedBase?.supportsBridgeUuid == true),
            peerDeviceId = mergedBase?.peerDeviceId.orEmpty(),
            advertisedRole = mergedBase?.advertisedRole,
            isBleVerifiedBridge = isBleVerified,
            l2capPsm = mergedBase?.l2capPsm ?: 0,
            lastSeenEpochMs = if (hasLiveRssi || isClassicDiscoveryHit) nowMs else (mergedBase?.lastSeenEpochMs ?: nowMs),
            classicMacAddress = mac,
            bleMacAddress = mergedBase?.bleMacAddress.orEmpty()
        )
        discoveredMap[mac] = updatedEntry
        publishDiscoveredList()
        if (isClassicDiscoveryHit || forceSupportsUuid) {
            onClassicPeerDiscovered(updatedEntry)
        }
    }

    /**
     * Merges a Classic Bluetooth inquiry or ACTION_NAME_CHANGED hit directly by MAC and name
     * (used by tests and Classic fallback reconciliation) so BLE-RPA entries coalesce cleanly.
     */
    internal fun upsertClassicInquiryHit(
        classicMac: String,
        deviceName: String,
        rssi: Int? = null,
        supportsUuid: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val mac = classicMac.trim().uppercase()
        if (mac.isBlank()) return
        val rawName = deviceName.trim().takeIf { it.isNotBlank() && !isRawMacAddress(it) }.orEmpty()
        val directExisting = discoveredMap[mac]
        val matchingBleDuplicateEntry = if (rawName.isNotBlank()) {
            discoveredMap.entries.firstOrNull { (key, candidate) ->
                !key.equals(mac, ignoreCase = true) &&
                    candidate.isBleRpaOnly &&
                    namesLikelySameDevice(candidate.name, rawName)
            }
        } else null
        val mergedBase = directExisting ?: matchingBleDuplicateEntry?.value
        val resolvedName = pickRicherFriendlyName(
            mergedBase?.name?.takeIf { !isRawMacAddress(it) && !it.startsWith("Bridge ", ignoreCase = true) }.orEmpty(),
            rawName
        )
        if (resolvedName.isBlank() && !supportsUuid && mergedBase?.isBleVerifiedBridge != true) return
        if (matchingBleDuplicateEntry != null) {
            discoveredMap.remove(matchingBleDuplicateEntry.key)
        }
        val effectiveRssi = rssi ?: mergedBase?.rssi ?: 0
        val effectiveHasLiveRssi = (rssi != null) || (mergedBase?.hasLiveRssi == true)
        val updated = DiscoveredBtDevice(
            name = resolvedName.ifBlank { mergedBase?.name ?: "Bridge Device" },
            macAddress = mac,
            rssi = effectiveRssi,
            hasLiveRssi = effectiveHasLiveRssi,
            deviceClass = mergedBase?.deviceClass ?: BtDeviceClassIcon.PHONE,
            connectionStatus = mergedBase?.connectionStatus ?: BtConnectionStatus.DISCONNECTED,
            isPaired = mergedBase?.isPaired == true,
            supportsBridgeUuid = supportsUuid || (mergedBase?.supportsBridgeUuid == true),
            peerDeviceId = mergedBase?.peerDeviceId.orEmpty(),
            advertisedRole = mergedBase?.advertisedRole,
            isBleVerifiedBridge = mergedBase?.isBleVerifiedBridge == true,
            l2capPsm = mergedBase?.l2capPsm ?: 0,
            lastSeenEpochMs = nowMs,
            classicMacAddress = mac,
            bleMacAddress = mergedBase?.bleMacAddress.orEmpty()
        )
        discoveredMap[mac] = updated
        publishDiscoveredList()
        onClassicPeerDiscovered(updated)
    }

    /**
     * Merges a BLE Role Beacon discovery result into the Bluetooth discovered devices map
     * while strictly deduplicating across rotating BLE RPAs and Classic BR/EDR entries so
     * the same physical phone never appears multiple times.
     */
    fun upsertBleBeaconPeer(
        macAddress: String,
        deviceName: String,
        rssi: Int,
        peerDeviceId: String,
        advertisedRole: TopologyMode,
        isTablet: Boolean = false,
        l2capPsm: Int = 0,
        bluetoothDevice: BluetoothDevice? = null,
        seenAtEpochMs: Long = System.currentTimeMillis()
    ) {
        val bleMac = macAddress.uppercase()
        if (bluetoothDevice != null) {
            liveDeviceHandles[bleMac] = bluetoothDevice
        }
        val incomingClean = deviceName.trim()
            .takeIf { it.isNotBlank() && !isRawMacAddress(it) && !it.equals(bleMac, ignoreCase = true) }
            .orEmpty()

        // Find any existing entries representing the same physical peer (same peerDeviceId, same BLE MAC, or matching name)
        val matchingEntries = discoveredMap.entries.filter { (key, candidate) ->
            key.equals(bleMac, ignoreCase = true) ||
                candidate.bleMacAddress.equals(bleMac, ignoreCase = true) ||
                deviceIdsMatch(peerDeviceId, candidate.peerDeviceId) ||
                (incomingClean.isNotBlank() && namesLikelySameDevice(candidate.name, incomingClean))
        }
        val bestExisting = matchingEntries
            .sortedByDescending { it.value.classicMacAddress.isNotBlank() }
            .firstOrNull()?.value

        // Preserve any known Classic BR/EDR MAC from discovery or bonded devices
        var knownClassicMac = matchingEntries
            .mapNotNull { it.value.classicMacAddress.takeIf { m -> m.isNotBlank() } }
            .firstOrNull()
            .orEmpty()
        if (knownClassicMac.isBlank() && incomingClean.isNotBlank() && hasConnectPermission()) {
            knownClassicMac = runCatching {
                bluetoothAdapter?.bondedDevices?.firstOrNull { bonded ->
                    val bn = runCatching { bonded.name }.getOrNull()?.trim().orEmpty()
                    namesLikelySameDevice(incomingClean, bn)
                }?.address?.uppercase()
            }.getOrNull().orEmpty()
        }

        // Remove all superseded duplicate keys (e.g., rotated old BLE RPA addresses for the same peerDeviceId)
        val canonicalKey = if (knownClassicMac.isNotBlank() && l2capPsm <= 0) {
            knownClassicMac
        } else if (knownClassicMac.isNotBlank() && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            knownClassicMac
        } else {
            bleMac
        }
        matchingEntries.forEach { (key, _) ->
            if (!key.equals(canonicalKey, ignoreCase = true)) {
                discoveredMap.remove(key)
            }
        }

        val existingClean = bestExisting?.name
            ?.takeIf { !isRawMacAddress(it) && !it.equals(bleMac, ignoreCase = true) && !it.startsWith("Bridge ", ignoreCase = true) }
            .orEmpty()
        val cleanName = pickRicherFriendlyName(existingClean, incomingClean)
            .ifBlank { "Bridge ${advertisedRole.label}" }

        val isConnected = hasMacConnected(bleMac) ||
            (knownClassicMac.isNotBlank() && hasMacConnected(knownClassicMac))
        val isConnecting = connectingMacs.contains(bleMac) ||
            (knownClassicMac.isNotBlank() && connectingMacs.contains(knownClassicMac))
        val currentStatus = when {
            isConnected -> BtConnectionStatus.CONNECTED
            isConnecting -> BtConnectionStatus.CONNECTING
            else -> BtConnectionStatus.DISCONNECTED
        }

        discoveredMap[canonicalKey] = DiscoveredBtDevice(
            name = cleanName,
            macAddress = canonicalKey,
            rssi = rssi,
            hasLiveRssi = true,
            deviceClass = if (isTablet) BtDeviceClassIcon.TABLET else (bestExisting?.deviceClass ?: BtDeviceClassIcon.PHONE),
            connectionStatus = currentStatus,
            isPaired = bestExisting?.isPaired ?: false,
            supportsBridgeUuid = true,
            peerDeviceId = peerDeviceId.ifBlank { bestExisting?.peerDeviceId.orEmpty() },
            advertisedRole = advertisedRole,
            isBleVerifiedBridge = true,
            l2capPsm = if (l2capPsm > 0) l2capPsm else (bestExisting?.l2capPsm ?: 0),
            lastSeenEpochMs = seenAtEpochMs,
            classicMacAddress = knownClassicMac,
            bleMacAddress = bleMac
        )
        publishDiscoveredList()
    }

    /**
     * Updates a discovered Bluetooth peer's friendly name & canonical deviceId from
     * [ControlPacket.HandshakeHelloPacket] or [ControlPacket.HeartbeatPacket] without
     * ever reverting to a raw MAC address.
     */
    fun updatePeerFriendlyName(macAddress: String?, peerDeviceId: String, friendlyName: String) {
        val cleanName = friendlyName.trim()
            .takeIf { it.isNotBlank() && !isRawMacAddress(it) }
            ?: return
        val resolvedMac = (macAddress?.trim()?.uppercase()
            ?: peerKeyToMac[peerDeviceId]
            ?: controlSessions[peerDeviceId]?.macAddress)
            ?.takeIf { it.isNotBlank() }
            ?: return
        discoveredMap.computeIfPresent(resolvedMac) { _, existing ->
            existing.copy(
                name = cleanName,
                peerDeviceId = peerDeviceId.ifBlank { existing.peerDeviceId },
                supportsBridgeUuid = true,
                lastSeenEpochMs = System.currentTimeMillis()
            )
        }
        publishDiscoveredList()
    }

    private fun pickRicherFriendlyName(existing: String, incoming: String): String {
        val a = existing.trim().takeIf { it.isNotBlank() && !isRawMacAddress(it) }.orEmpty()
        val b = incoming.trim().takeIf { it.isNotBlank() && !isRawMacAddress(it) }.orEmpty()
        if (a.isBlank()) return b
        if (b.isBlank()) return a
        if (b.startsWith("Bridge ", ignoreCase = true) && !a.startsWith("Bridge ", ignoreCase = true)) return a
        if (a.startsWith("Bridge ", ignoreCase = true) && !b.startsWith("Bridge ", ignoreCase = true)) return b
        if (a.length > b.length && a.startsWith(b, ignoreCase = true)) return a
        return b
    }

    private fun updateDeviceConnectionStatus(macAddress: String, status: BtConnectionStatus) {
        val normalized = macAddress.uppercase()
        discoveredMap.keys.toList().forEach { key ->
            discoveredMap.computeIfPresent(key) { _, current ->
                if (key.equals(normalized, ignoreCase = true) ||
                    current.classicMacAddress.equals(normalized, ignoreCase = true) ||
                    current.bleMacAddress.equals(normalized, ignoreCase = true)
                ) {
                    current.copy(connectionStatus = status)
                } else {
                    current
                }
            }
        }
        publishDiscoveredList()
    }

    /**
     * Enriches currently LIVE discovered entries with bonded Classic MAC + paired status
     * without injecting powered-off / historical Android OS bonded devices into the live Nearby list.
     */
    fun refreshPairedDevicesInList() {
        pruneStaleDiscoveredDevices()

        if (!hasConnectPermission()) {
            publishDiscoveredList()
            return
        }
        val bonded = runCatching { bluetoothAdapter?.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        bonded.forEach { device ->
            val mac = device.address?.uppercase() ?: return@forEach
            val bondedName = runCatching { device.name }.getOrNull()?.trim().orEmpty()
            val btClass = runCatching { device.bluetoothClass }.getOrNull()
            val iconType = classifyBtDevice(
                majorClass = btClass?.majorDeviceClass,
                deviceClass = btClass?.deviceClass
            )
            if (iconType == BtDeviceClassIcon.AUDIO) return@forEach
            liveDeviceHandles[mac] = device

            // Only enrich entries that are actively connected or actively seen in live discovery!
            val matchingKey = discoveredMap.entries.firstOrNull { (key, entry) ->
                key.equals(mac, ignoreCase = true) ||
                    entry.classicMacAddress.equals(mac, ignoreCase = true) ||
                    (bondedName.isNotBlank() && namesLikelySameDevice(entry.name, bondedName))
            }?.key
            if (matchingKey != null) {
                discoveredMap.computeIfPresent(matchingKey) { _, existing ->
                    existing.copy(
                        isPaired = true,
                        classicMacAddress = existing.classicMacAddress.ifBlank { mac }
                    )
                }
            } else if (hasMacConnected(mac)) {
                upsertDiscoveredBtDevice(
                    device = device,
                    rssi = 0,
                    forceSupportsUuid = true,
                    hasLiveRssi = false
                )
            }
        }
        publishDiscoveredList()
    }

    private fun publishDiscoveredList() {
        val now = System.currentTimeMillis()
        val savedMacs = runCatching { savedAppPeerMacsProvider() }.getOrDefault(emptySet())
        _discoveredDevices.value = discoveredMap.values
            .filter { entry ->
                val isVerifiedOrSaved = entry.isBleVerifiedBridge ||
                    entry.supportsBridgeUuid ||
                    savedMacs.contains(entry.macAddress) ||
                    (entry.classicMacAddress.isNotBlank() && savedMacs.contains(entry.classicMacAddress)) ||
                    entry.connectionStatus != BtConnectionStatus.DISCONNECTED
                isVerifiedOrSaved &&
                    !entry.name.equals(entry.macAddress, ignoreCase = true) &&
                    (entry.hasLiveRssi || entry.connectionStatus == BtConnectionStatus.CONNECTED) &&
                    (entry.connectionStatus == BtConnectionStatus.CONNECTED ||
                        entry.connectionStatus == BtConnectionStatus.CONNECTING ||
                        (now - entry.lastSeenEpochMs) <= if (entry.classicMacAddress.isNotBlank()) CLASSIC_DISCOVERY_STALE_MS else BLE_DISCOVERY_STALE_MS)
            }
            .sortedWith(
                compareByDescending<DiscoveredBtDevice> { it.connectionStatus == BtConnectionStatus.CONNECTED }
                    .thenByDescending { it.isBleVerifiedBridge || it.supportsBridgeUuid }
                    .thenByDescending { it.classicMacAddress.isNotBlank() }
                    .thenByDescending { it.rssi }
                    .thenBy { it.name }
            )
    }

    private fun closeAllServers() {
        controlAcceptJob?.cancel()
        secureControlAcceptJob?.cancel()
        l2capControlAcceptJob?.cancel()
        audioAcceptJob?.cancel()
        controlAcceptJob = null
        secureControlAcceptJob = null
        l2capControlAcceptJob = null
        audioAcceptJob = null
        listeningControlL2capPsm = 0
        runCatching { controlServerSocket?.close() }
        runCatching { secureControlServerSocket?.close() }
        runCatching { l2capControlServerSocket?.close() }
        runCatching { audioServerSocket?.close() }
        controlServerSocket = null
        secureControlServerSocket = null
        l2capControlServerSocket = null
        audioServerSocket = null
    }

    private fun registerStateReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_UUID)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(btReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(btReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun unregisterStateReceiver() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(btReceiver) }
        receiverRegistered = false
    }

    companion object {
        private const val TAG = "BtRfcommTransport"
        private const val SERVICE_NAME_CONTROL = "OmniBridgeControl"
        private const val SERVICE_NAME_AUDIO = "OmniBridgeAudio"
        const val STALE_PRUNE_INTERVAL_MS = 2_000L
        const val BLE_DISCOVERY_STALE_MS = 6_000L
        const val CLASSIC_DISCOVERY_STALE_MS = 15_000L
        private const val CLASSIC_REDISCOVERY_INTERVAL_MS = 14_000L
        private const val ON_DEMAND_CLASSIC_LOOKUP_MS = 11_000L
        private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        fun isRawMacAddress(value: String): Boolean {
            val trimmed = value.trim()
            return trimmed.isNotEmpty() && MAC_REGEX.matches(trimmed)
        }

        fun deviceIdsMatch(idA: String, idB: String): Boolean {
            val a = idA.trim()
            val b = idB.trim()
            if (a.isEmpty() || b.isEmpty()) return false
            if (a.equals(b, ignoreCase = true)) return true
            val shortA = if (a.startsWith("node-", ignoreCase = true)) a.substring(5).take(6) else a.take(6)
            val shortB = if (b.startsWith("node-", ignoreCase = true)) b.substring(5).take(6) else b.take(6)
            return shortA.length >= 6 && shortA.equals(shortB, ignoreCase = true)
        }

        fun namesLikelySameDevice(nameA: String, nameB: String): Boolean {
            val a = nameA.trim()
            val b = nameB.trim()
            if (a.length < 3 || b.length < 3) return false
            if (isRawMacAddress(a) || isRawMacAddress(b)) return false
            if (a.startsWith("Bridge ", ignoreCase = true) || b.startsWith("Bridge ", ignoreCase = true)) {
                return false
            }
            if (a.equals(b, ignoreCase = true)) return true
            if (a.startsWith(b, ignoreCase = true) || b.startsWith(a, ignoreCase = true)) return true
            val normA = a.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
            val normB = b.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
            if (normA.length >= 4 && normB.length >= 4 && (normA.contains(normB) || normB.contains(normA))) {
                return true
            }
            val tokensA = normA.split(" ").filter { it.length >= 4 }.toSet()
            val tokensB = normB.split(" ").filter { it.length >= 4 }.toSet()
            return tokensA.any { token -> token.any(Char::isDigit) && tokensB.contains(token) }
        }

        val CONTROL_UUID: UUID = UUID.fromString("8c6e4b20-7f1a-4b1e-9d2a-010203040501")
        val AUDIO_UUID: UUID = UUID.fromString("8c6e4b20-7f1a-4b1e-9d2a-010203040502")
        val SECURE_CONTROL_UUID: UUID = UUID.fromString("8c6e4b20-7f1a-4b1e-9d2a-010203040504")

        fun classifyBtDevice(majorClass: Int?, deviceClass: Int? = null): BtDeviceClassIcon {
            return when (majorClass) {
                BluetoothClass.Device.Major.AUDIO_VIDEO,
                BluetoothClass.Device.Major.WEARABLE,
                BluetoothClass.Device.Major.PERIPHERAL,
                BluetoothClass.Device.Major.HEALTH,
                BluetoothClass.Device.Major.TOY,
                BluetoothClass.Device.Major.IMAGING -> BtDeviceClassIcon.AUDIO

                BluetoothClass.Device.Major.COMPUTER -> BtDeviceClassIcon.TABLET

                BluetoothClass.Device.Major.PHONE -> BtDeviceClassIcon.PHONE

                else -> {
                    if (deviceClass == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET ||
                        deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES ||
                        deviceClass == BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER ||
                        deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE
                    ) {
                        BtDeviceClassIcon.AUDIO
                    } else {
                        BtDeviceClassIcon.PHONE
                    }
                }
            }
        }

        fun isRfcommEligiblePeer(
            majorClass: Int?,
            sdpUuids: List<UUID>? = null,
            manuallySelected: Boolean = false
        ): Boolean {
            if (manuallySelected) return true
            if (sdpUuids?.any { it == CONTROL_UUID || it == SECURE_CONTROL_UUID || it == AUDIO_UUID } == true) {
                return true
            }
            return when (majorClass) {
                BluetoothClass.Device.Major.PHONE,
                BluetoothClass.Device.Major.COMPUTER -> true
                BluetoothClass.Device.Major.AUDIO_VIDEO,
                BluetoothClass.Device.Major.WEARABLE,
                BluetoothClass.Device.Major.PERIPHERAL,
                BluetoothClass.Device.Major.HEALTH,
                BluetoothClass.Device.Major.TOY,
                BluetoothClass.Device.Major.IMAGING -> false
                else -> false
            }
        }
    }
}
