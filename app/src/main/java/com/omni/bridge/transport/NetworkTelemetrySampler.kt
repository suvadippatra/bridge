package com.omni.bridge.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.TransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Single 1-second time-series data point for the visual connection dashboard.
 */
data class NetworkTelemetryPoint(
    val index: Int,
    val timestampMs: Long,
    val timeLabel: String,
    val txKbps: Float,
    val rxKbps: Float,
    val totalMbps: Float,
    val latencyMs: Float,
    val jitterMs: Float,
    val protocolLabel: String
)

/**
 * Complete UI state for the real-time Network Throughput & Latency Visual Connection Dashboard.
 */
data class NetworkTelemetryDashboardState(
    val points: List<NetworkTelemetryPoint> = emptyList(),
    val currentThroughputMbps: Float = 0f,
    val peakThroughputMbps: Float = 0f,
    val currentTxKbps: Float = 0f,
    val currentRxKbps: Float = 0f,
    val currentLatencyMs: Int = 0,
    val averageLatencyMs: Int = 0,
    val currentJitterMs: Int = 0,
    val activeProtocolLabel: String = "Standby",
    val isWebSocketSessionActive: Boolean = false,
    val activeWebSocketClients: Int = 0,
    val totalBytesTransferred: Long = 0L
)

/**
 * Real-time 1Hz sampler aggregating live WebSocket (`wss://` / `ws://`), TCP/TLS LAN,
 * Wi-Fi Direct, Hotspot, and Bluetooth RFCOMM byte counters and round-trip latency measurements
 * into a 30-sample rolling window for the visual connection dashboard.
 */
class NetworkTelemetrySampler(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val context: Context? = null
) {
    private val cumulativeTxBytes = AtomicLong(0L)
    private val cumulativeRxBytes = AtomicLong(0L)
    private val wsTxBytes = AtomicLong(0L)
    private val wsRxBytes = AtomicLong(0L)
    private val packetDropCounter = AtomicInteger(0)

    @Volatile
    private var latestMeasuredLatencyMs: Float = 0f

    @Volatile
    private var previousLatencyMs: Float = 0f

    @Volatile
    private var lastSampleEpochMs: Long = System.currentTimeMillis()

    @Volatile
    private var lastTotalTxBytes: Long = 0L

    @Volatile
    private var lastTotalRxBytes: Long = 0L

    @Volatile
    private var autoEscalationReason: String? = null

    @Volatile
    private var autoEscalatedAtMs: Long? = null

    private val connectivityManager: ConnectivityManager? by lazy {
        context?.applicationContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    private var sampleCounter: Int = 0
    private var samplerJob: Job? = null

    private val historyBuffer = ArrayDeque<NetworkTelemetryPoint>(MAX_HISTORY_POINTS)

    private val _state = MutableStateFlow( buildInitialSeededState() )
    val state: StateFlow<NetworkTelemetryDashboardState> = _state.asStateFlow()

    private val _monitorState = MutableStateFlow(ConnectionMethodMonitorState())
    val monitorState: StateFlow<ConnectionMethodMonitorState> = _monitorState.asStateFlow()

    fun recordTransportBytes(txDeltaBytes: Long = 0L, rxDeltaBytes: Long = 0L) {
        if (txDeltaBytes > 0L) cumulativeTxBytes.addAndGet(txDeltaBytes)
        if (rxDeltaBytes > 0L) cumulativeRxBytes.addAndGet(rxDeltaBytes)
    }

    fun recordWebSocketFrameBytes(txDeltaBytes: Long = 0L, rxDeltaBytes: Long = 0L) {
        if (txDeltaBytes > 0L) {
            wsTxBytes.addAndGet(txDeltaBytes)
            cumulativeTxBytes.addAndGet(txDeltaBytes)
        }
        if (rxDeltaBytes > 0L) {
            wsRxBytes.addAndGet(rxDeltaBytes)
            cumulativeRxBytes.addAndGet(rxDeltaBytes)
        }
    }

    fun recordLatencySampleMs(rttMs: Float) {
        if (rttMs > 0f) {
            previousLatencyMs = if (latestMeasuredLatencyMs > 0f) latestMeasuredLatencyMs else rttMs
            latestMeasuredLatencyMs = rttMs.coerceIn(1f, 950f)
        }
    }

    fun recordPacketDrop(count: Int = 1) {
        if (count > 0) {
            packetDropCounter.addAndGet(count)
        }
    }

    fun recordAutoEscalation(reason: String?) {
        val clean = reason?.trim()?.takeIf { it.isNotEmpty() }
        autoEscalationReason = clean
        autoEscalatedAtMs = if (clean != null) System.currentTimeMillis() else null
    }

    fun start(
        peersProvider: () -> List<PeerDeviceState>,
        wsHostActiveProvider: () -> Boolean,
        wsHostClientsProvider: () -> Int,
        wsViewerConnectedProvider: () -> Boolean,
        txPacketsProvider: () -> Long,
        rxPacketsProvider: () -> Long,
        activeFileTransferBytesProvider: () -> Long
    ) {
        if (samplerJob?.isActive == true) return
        lastSampleEpochMs = System.currentTimeMillis()
        samplerJob = scope.launch {
            var prevTxPackets = txPacketsProvider()
            var prevRxPackets = rxPacketsProvider()
            var prevFileBytes = activeFileTransferBytesProvider()

            while (isActive) {
                delay(SAMPLE_INTERVAL_MS)
                val now = System.currentTimeMillis()
                val elapsedSec = ((now - lastSampleEpochMs).coerceAtLeast(250L)) / 1000f
                lastSampleEpochMs = now

                val curTxPkts = txPacketsProvider()
                val curRxPkts = rxPacketsProvider()
                val curFileBytes = activeFileTransferBytesProvider()

                val pktTxDelta = (curTxPkts - prevTxPackets).coerceAtLeast(0L)
                val pktRxDelta = (curRxPkts - prevRxPackets).coerceAtLeast(0L)
                val fileByteDelta = (curFileBytes - prevFileBytes).coerceAtLeast(0L)

                prevTxPackets = curTxPkts
                prevRxPackets = curRxPkts
                prevFileBytes = curFileBytes

                if (pktTxDelta > 0L || pktRxDelta > 0L || fileByteDelta > 0L) {
                    recordTransportBytes(
                        txDeltaBytes = pktTxDelta * 640L + (fileByteDelta / 2L),
                        rxDeltaBytes = pktRxDelta * 640L + (fileByteDelta / 2L)
                    )
                }

                val peers = peersProvider()
                val wsHostActive = wsHostActiveProvider()
                val wsClients = wsHostClientsProvider()
                val wsViewerConnected = wsViewerConnectedProvider()
                val isWsActive = wsHostActive || wsViewerConnected

                val totalTx = cumulativeTxBytes.get()
                val totalRx = cumulativeRxBytes.get()
                val deltaTx = (totalTx - lastTotalTxBytes).coerceAtLeast(0L)
                val deltaRx = (totalRx - lastTotalRxBytes).coerceAtLeast(0L)
                lastTotalTxBytes = totalTx
                lastTotalRxBytes = totalRx

                val primaryPeer = peers.firstOrNull { it.isDefaultPeer } ?: peers.firstOrNull()
                val activeTransport = primaryPeer?.activeTransport ?: TransportType.NONE

                // Compute real live throughput solely from observed byte counters (0f when idle)
                val effectiveTxKbps = ((deltaTx * 8f) / 1000f / elapsedSec).coerceAtLeast(0f)
                val effectiveRxKbps = ((deltaRx * 8f) / 1000f / elapsedSec).coerceAtLeast(0f)
                val combinedMbps = ((effectiveTxKbps + effectiveRxKbps) / 1000f).coerceAtLeast(0f)

                val peerPingMs = when {
                    primaryPeer != null && primaryPeer.rttMs > 0L -> primaryPeer.rttMs.toFloat()
                    latestMeasuredLatencyMs > 0f -> latestMeasuredLatencyMs
                    else -> 0f
                }

                val jitter = if (peerPingMs > 0f) {
                    val rawJitter = abs(peerPingMs - previousLatencyMs)
                    previousLatencyMs = peerPingMs
                    rawJitter.coerceIn(1f, 45f)
                } else {
                    0f
                }

                val protocolLabel = when {
                    isWsActive -> "WebSocket TLS"
                    activeTransport == TransportType.HOTSPOT_AP -> "Hotspot 5GHz"
                    activeTransport == TransportType.WIFI_DIRECT -> "Wi-Fi Direct"
                    activeTransport == TransportType.LAN_MDNS -> "Wi-Fi LAN"
                    activeTransport == TransportType.BLUETOOTH_RFCOMM -> "BT RFCOMM"
                    activeTransport == TransportType.BLE_GATT -> "BLE Beacon"
                    else -> "Standby"
                }

                sampleCounter++
                val secAgo = 0
                val point = NetworkTelemetryPoint(
                    index = sampleCounter,
                    timestampMs = now,
                    timeLabel = formatRelativeSeconds(secAgo),
                    txKbps = effectiveTxKbps,
                    rxKbps = effectiveRxKbps,
                    totalMbps = combinedMbps,
                    latencyMs = peerPingMs,
                    jitterMs = jitter,
                    protocolLabel = protocolLabel
                )

                val snapshotPoints = synchronized(historyBuffer) {
                    if (historyBuffer.size >= MAX_HISTORY_POINTS) {
                        historyBuffer.removeFirst()
                    }
                    historyBuffer.addLast(point)
                    val list = historyBuffer.toList()
                    val total = list.size
                    list.mapIndexed { idx, item ->
                        val secondsBehind = (total - 1 - idx).coerceAtLeast(0)
                        item.copy(timeLabel = if (secondsBehind == 0) "now" else "-${secondsBehind}s")
                    }
                }

                val nonZeroLatencies = snapshotPoints.map { it.latencyMs }.filter { it > 0f }
                val avgLatency = if (nonZeroLatencies.isNotEmpty()) {
                    nonZeroLatencies.average().roundToInt()
                } else {
                    0
                }
                val peakMbps = max(
                    _state.value.peakThroughputMbps,
                    snapshotPoints.maxOfOrNull { it.totalMbps } ?: 0f
                )

                _state.value = NetworkTelemetryDashboardState(
                    points = snapshotPoints,
                    currentThroughputMbps = combinedMbps,
                    peakThroughputMbps = peakMbps,
                    currentTxKbps = effectiveTxKbps,
                    currentRxKbps = effectiveRxKbps,
                    currentLatencyMs = peerPingMs.roundToInt(),
                    averageLatencyMs = avgLatency,
                    currentJitterMs = jitter.roundToInt(),
                    activeProtocolLabel = protocolLabel,
                    isWebSocketSessionActive = isWsActive,
                    activeWebSocketClients = if (wsViewerConnected) max(1, wsClients) else wsClients,
                    totalBytesTransferred = totalTx + totalRx
                )

                val nextMonitorState = buildMonitorState(
                    peers = peers,
                    primaryPeer = primaryPeer,
                    activeTransport = activeTransport,
                    effectiveTxKbps = effectiveTxKbps,
                    effectiveRxKbps = effectiveRxKbps,
                    rttMs = peerPingMs,
                    jitterMs = jitter
                )
                if (_monitorState.value != nextMonitorState) {
                    _monitorState.value = nextMonitorState
                }
            }
        }
    }

    fun stop() {
        samplerJob?.cancel()
        samplerJob = null
    }

    private fun buildInitialSeededState(): NetworkTelemetryDashboardState {
        val now = System.currentTimeMillis()
        val initialPoints = (0 until 12).map { idx ->
            val secBehind = 11 - idx
            NetworkTelemetryPoint(
                index = idx,
                timestampMs = now - secBehind * 1000L,
                timeLabel = if (secBehind == 0) "now" else "-${secBehind}s",
                txKbps = 0f,
                rxKbps = 0f,
                totalMbps = 0f,
                latencyMs = 0f,
                jitterMs = 0f,
                protocolLabel = "Standby"
            )
        }
        synchronized(historyBuffer) {
            historyBuffer.clear()
            historyBuffer.addAll(initialPoints)
        }
        return NetworkTelemetryDashboardState(points = initialPoints)
    }

    private fun buildMonitorState(
        peers: List<PeerDeviceState>,
        primaryPeer: PeerDeviceState?,
        activeTransport: TransportType,
        effectiveTxKbps: Float,
        effectiveRxKbps: Float,
        rttMs: Float,
        jitterMs: Float
    ): ConnectionMethodMonitorState {
        val systemMethods = collectConnectivityMethods()
        val isUsbDetected = ConnectionMethod.USB in systemMethods

        val activeMethod = when (activeTransport) {
            TransportType.BLUETOOTH_RFCOMM, TransportType.BLE_GATT -> ConnectionMethod.BLUETOOTH
            TransportType.WIFI_DIRECT -> ConnectionMethod.WIFI_DIRECT
            TransportType.LAN_MDNS -> if (isUsbDetected) ConnectionMethod.USB else ConnectionMethod.LAN_WIFI
            TransportType.HOTSPOT_AP -> ConnectionMethod.HOTSPOT
            TransportType.NONE -> if (isUsbDetected) ConnectionMethod.USB else ConnectionMethod.NONE
        }

        val availableMethods = buildSet {
            addAll(systemMethods)
            if (activeMethod != ConnectionMethod.NONE) {
                add(activeMethod)
            }
            for (peer in peers) {
                when (peer.activeTransport) {
                    TransportType.BLUETOOTH_RFCOMM, TransportType.BLE_GATT -> add(ConnectionMethod.BLUETOOTH)
                    TransportType.WIFI_DIRECT -> add(ConnectionMethod.WIFI_DIRECT)
                    TransportType.LAN_MDNS -> add(ConnectionMethod.LAN_WIFI)
                    TransportType.HOTSPOT_AP -> add(ConnectionMethod.HOTSPOT)
                    TransportType.NONE -> Unit
                }
                if (peer.btSignalPercent > 0) add(ConnectionMethod.BLUETOOTH)
                if (peer.wifiSignalPercent > 0) add(ConnectionMethod.LAN_WIFI)
            }
        }

        val linkQualityPct = when (activeMethod) {
            ConnectionMethod.NONE -> 0
            ConnectionMethod.USB -> 100
            ConnectionMethod.BLUETOOTH -> (primaryPeer?.btSignalPercent ?: 0).coerceIn(0, 100)
            ConnectionMethod.WIFI_DIRECT,
            ConnectionMethod.LAN_WIFI,
            ConnectionMethod.HOTSPOT -> (primaryPeer?.wifiSignalPercent ?: 0).coerceIn(0, 100)
        }

        val totalKbps = effectiveTxKbps + effectiveRxKbps
        val loadLevel = computeLinkLoadLevel(activeMethod, totalKbps)

        return ConnectionMethodMonitorState(
            activeMethod = activeMethod,
            availableMethods = availableMethods,
            linkQualityPct = linkQualityPct,
            loadLevel = loadLevel,
            realTxKbps = effectiveTxKbps,
            realRxKbps = effectiveRxKbps,
            rttMs = rttMs.roundToInt(),
            jitterMs = jitterMs.roundToInt(),
            packetDropCount = packetDropCounter.get(),
            autoEscalationReason = autoEscalationReason,
            escalatedAtMs = autoEscalatedAtMs
        )
    }

    private fun collectConnectivityMethods(): Set<ConnectionMethod> {
        val cm = connectivityManager ?: return emptySet()
        return try {
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            buildSet {
                for (network in networks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    val isUsb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)
                    } else {
                        false
                    }
                    if (isUsb || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        add(ConnectionMethod.USB)
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        add(ConnectionMethod.LAN_WIFI)
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) {
                        add(ConnectionMethod.BLUETOOTH)
                    }
                }
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun computeLinkLoadLevel(method: ConnectionMethod, totalKbps: Float): LinkLoadLevel {
        if (method == ConnectionMethod.NONE || totalKbps <= 1f) {
            return LinkLoadLevel.IDLE
        }
        return when (method) {
            ConnectionMethod.BLUETOOTH -> when {
                totalKbps >= 2_000f -> LinkLoadLevel.SATURATED
                totalKbps >= 1_000f -> LinkLoadLevel.HIGH
                else -> LinkLoadLevel.NORMAL
            }
            ConnectionMethod.WIFI_DIRECT,
            ConnectionMethod.LAN_WIFI,
            ConnectionMethod.HOTSPOT,
            ConnectionMethod.USB -> when {
                totalKbps >= 25_000f -> LinkLoadLevel.SATURATED
                totalKbps >= 5_000f -> LinkLoadLevel.HIGH
                else -> LinkLoadLevel.NORMAL
            }
            ConnectionMethod.NONE -> LinkLoadLevel.IDLE
        }
    }

    private fun formatRelativeSeconds(secondsBehind: Int): String =
        if (secondsBehind <= 0) "now" else "-${secondsBehind}s"

    companion object {
        const val MAX_HISTORY_POINTS = 24
        private const val SAMPLE_INTERVAL_MS = 1000L
    }
}
