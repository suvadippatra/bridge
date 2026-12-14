package com.omni.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.CellInfo
import android.telephony.PhoneStateListener
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Snapshot of local cellular and Wi-Fi telemetry read during each 5-second Heartbeat cycle.
 */
data class LocalSignalSnapshot(
    val hasSimCard: Boolean = false,
    val cellularSignalBars: Int = 0,
    val cellularNetworkType: String = "",
    val wifiSignalPercent: Int = 0,
    val btSignalPercent: Int = 0
)

/**
 * Per-peer Bluetooth RFCOMM timed-burst telemetry record.
 */
data class BtPeerBurstMetrics(
    val peerKey: String,
    val lastRttMs: Long = 0L,
    val throughputKbps: Int = 0,
    val smoothedStrengthPercent: Int = 0,
    val sampleCount: Int = 0,
    val updatedAtEpochMs: Long = System.currentTimeMillis()
)

/**
 * Measures real Bluetooth RFCOMM link strength via a 512-byte timed probe burst
 * ([ControlPacket.HeartbeatBurstPing]) and reads accurate local Cellular bars (`0..4` + `hasSimCard`
 * + `cellularNetworkType`) across Single-SIM, Dual-SIM, and Android 8–16 devices.
 */
class HeartbeatAndSignalMonitor(
    context: Context
) {
    private val appContext = context.applicationContext

    private val telephonyManager: TelephonyManager? =
        appContext.getSystemService(TelephonyManager::class.java)
    private val subscriptionManager: SubscriptionManager? =
        appContext.getSystemService(SubscriptionManager::class.java)
    private val wifiManager: WifiManager? =
        appContext.getSystemService(WifiManager::class.java)

    private val burstCounter = AtomicLong(0L)
    private val cachedCellularBars = AtomicInteger(-1)
    @Volatile
    private var cachedNetworkTypeLabel: String = ""

    @Volatile
    private var listenerRegistered = false
    @Volatile
    private var registeredDataSubId: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID
    @Volatile
    var isLowPowerIdle: Boolean = false
    private val registeredTelephonyCallbacks = mutableListOf<Pair<TelephonyManager, Any>>()

    private val emaByPeer = ConcurrentHashMap<String, Double>()
    private val metricsByPeer = ConcurrentHashMap<String, BtPeerBurstMetrics>()
    private val aliasToCanonicalPeer = ConcurrentHashMap<String, String>()

    init {
        registerCellularSignalListenerIfPermitted()
    }

    @SuppressLint("MissingPermission")
    fun registerCellularSignalListenerIfPermitted() {
        val tm = telephonyManager ?: return
        val hasPhoneState = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhoneState) return

        val dataSubId = runCatching {
            SubscriptionManager.getDefaultDataSubscriptionId()
        }.getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)

        if (listenerRegistered && dataSubId == registeredDataSubId) return
        if (listenerRegistered) {
            unregister()
        }

        val targetTm = if (dataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { tm.createForSubscriptionId(dataSubId) }.getOrDefault(tm)
        } else {
            tm
        }

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callback = object :
                    TelephonyCallback(),
                    TelephonyCallback.SignalStrengthsListener,
                    TelephonyCallback.DisplayInfoListener {
                    override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                        val level = extractBestLevelFromSignalStrength(signalStrength)
                        cachedCellularBars.set(level.coerceIn(0, 4))
                    }

                    override fun onDisplayInfoChanged(telephonyDisplayInfo: android.telephony.TelephonyDisplayInfo) {
                        val mapped = mapDisplayInfoToNetworkLabel(telephonyDisplayInfo)
                        if (mapped.isNotBlank()) {
                            cachedNetworkTypeLabel = mapped
                        }
                    }
                }
                targetTm.registerTelephonyCallback(appContext.mainExecutor, callback)
                synchronized(registeredTelephonyCallbacks) {
                    registeredTelephonyCallbacks.add(targetTm to callback)
                }
                if (targetTm !== tm) {
                    tm.registerTelephonyCallback(appContext.mainExecutor, callback)
                    synchronized(registeredTelephonyCallbacks) {
                        registeredTelephonyCallbacks.add(tm to callback)
                    }
                }
                listenerRegistered = true
                registeredDataSubId = dataSubId
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onSignalStrengthsChanged(signalStrength: SignalStrength?) {
                        if (signalStrength != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            cachedCellularBars.set(extractBestLevelFromSignalStrength(signalStrength).coerceIn(0, 4))
                        }
                    }
                }
                @Suppress("DEPRECATION")
                targetTm.listen(listener, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS)
                synchronized(registeredTelephonyCallbacks) {
                    registeredTelephonyCallbacks.add(targetTm to listener)
                }
                listenerRegistered = true
                registeredDataSubId = dataSubId
            }
        }
    }

    fun unregister() {
        synchronized(registeredTelephonyCallbacks) {
            registeredTelephonyCallbacks.forEach { (mgr, cb) ->
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cb is TelephonyCallback) {
                        mgr.unregisterTelephonyCallback(cb)
                    } else if (cb is PhoneStateListener) {
                        @Suppress("DEPRECATION")
                        mgr.listen(cb, PhoneStateListener.LISTEN_NONE)
                    }
                }
            }
            registeredTelephonyCallbacks.clear()
        }
        listenerRegistered = false
        registeredDataSubId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
    }

    private fun extractBestLevelFromSignalStrength(signalStrength: SignalStrength?): Int {
        if (signalStrength == null) return 0
        var best = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { signalStrength.level }.getOrDefault(0)
        } else {
            0
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val subMax = runCatching {
                signalStrength.cellSignalStrengths
                    .map { it.level }
                    .filter { it in 0..4 }
                    .maxOrNull() ?: 0
            }.getOrDefault(0)
            best = maxOf(best, subMax)
        }
        return best.coerceIn(0, 4)
    }

    private fun mapDisplayInfoToNetworkLabel(info: android.telephony.TelephonyDisplayInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            when (info.overrideNetworkType) {
                android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA,
                android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> return "5G"
                android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO,
                android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA -> return "LTE+"
            }
            return mapNetworkTypeIntToLabel(info.networkType)
        }
        return ""
    }

    private fun mapNetworkTypeIntToLabel(networkType: Int): String {
        return when (networkType) {
            TelephonyManager.NETWORK_TYPE_NR -> "5G"
            TelephonyManager.NETWORK_TYPE_LTE,
            19 /* NETWORK_TYPE_LTE_CA */ -> "LTE"
            TelephonyManager.NETWORK_TYPE_HSPAP,
            TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_HSDPA,
            TelephonyManager.NETWORK_TYPE_HSUPA -> "H+"
            TelephonyManager.NETWORK_TYPE_UMTS,
            TelephonyManager.NETWORK_TYPE_EVDO_0,
            TelephonyManager.NETWORK_TYPE_EVDO_A,
            TelephonyManager.NETWORK_TYPE_EVDO_B,
            TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "3G"
            TelephonyManager.NETWORK_TYPE_EDGE,
            TelephonyManager.NETWORK_TYPE_GPRS,
            TelephonyManager.NETWORK_TYPE_CDMA,
            TelephonyManager.NETWORK_TYPE_1xRTT -> "2G"
            else -> ""
        }
    }

    fun createTimedBurstPing(nowNanoTime: Long = System.nanoTime()): ControlPacket.HeartbeatBurstPing {
        val seq = burstCounter.incrementAndGet()
        return ControlPacket.HeartbeatBurstPing(
            burstId = "burst-$seq-$nowNanoTime",
            sentNanoTime = nowNanoTime,
            payload512B = PAYLOAD_512_BYTES,
            isEcho = false
        )
    }

    fun createBurstEcho(incomingPing: ControlPacket.HeartbeatBurstPing): ControlPacket.HeartbeatBurstPing {
        return incomingPing.copy(
            payload512B = if (incomingPing.payload512B.length == BURST_PAYLOAD_BYTES) {
                incomingPing.payload512B
            } else {
                PAYLOAD_512_BYTES
            },
            isEcho = true
        )
    }

    fun bindPeerAlias(canonicalPeerId: String, aliasOrMac: String?) {
        val canonical = canonicalPeerId.trim()
        if (canonical.isBlank() || aliasOrMac.isNullOrBlank()) return
        val normalizedAlias = normalizeKey(aliasOrMac)
        aliasToCanonicalPeer[normalizedAlias] = canonical
        aliasToCanonicalPeer["BT-$normalizedAlias"] = canonical

        val existingEma = emaByPeer[normalizedAlias]
        if (existingEma != null && !emaByPeer.containsKey(canonical)) {
            emaByPeer[canonical] = existingEma
        }
        val existingMetrics = metricsByPeer[normalizedAlias]
        if (existingMetrics != null && !metricsByPeer.containsKey(canonical)) {
            metricsByPeer[canonical] = existingMetrics.copy(peerKey = canonical)
        }
    }

    fun onBurstEchoReceived(
        peerKey: String,
        btAddress: String? = null,
        echoPacket: ControlPacket.HeartbeatBurstPing,
        receivedNanoTime: Long = System.nanoTime()
    ): Int {
        val elapsedNanos = (receivedNanoTime - echoPacket.sentNanoTime).coerceAtLeast(1_000_000L)
        val rttMs = (elapsedNanos / 1_000_000L).coerceAtLeast(1L)
        val bytesTransferred = (echoPacket.payload512B.length.coerceAtLeast(BURST_PAYLOAD_BYTES)) * 2
        return recordMeasuredRtt(
            peerKey = peerKey,
            btAddress = btAddress,
            rttMs = rttMs,
            roundTripBytes = bytesTransferred
        )
    }

    fun recordMeasuredRtt(
        peerKey: String,
        btAddress: String? = null,
        rttMs: Long,
        roundTripBytes: Int = BURST_PAYLOAD_BYTES * 2
    ): Int {
        val canonical = resolveCanonicalKey(peerKey, btAddress)
        if (!btAddress.isNullOrBlank()) {
            bindPeerAlias(canonical, btAddress)
        }
        val instantPct = mapRttMsToStrengthPercent(rttMs)
        val previousEma = emaByPeer[canonical]
        val nextEma = if (previousEma == null) {
            instantPct.toDouble()
        } else {
            (EMA_ALPHA * instantPct.toDouble()) + ((1.0 - EMA_ALPHA) * previousEma)
        }
        val smoothedPct = nextEma.roundToInt().coerceIn(0, 100)
        emaByPeer[canonical] = nextEma

        val throughputKbps = if (rttMs > 0L) {
            ((roundTripBytes * 8L * 1000L) / (rttMs * 1024L)).toInt().coerceAtLeast(1)
        } else {
            512
        }

        val prevCount = metricsByPeer[canonical]?.sampleCount ?: 0
        val updatedMetrics = BtPeerBurstMetrics(
            peerKey = canonical,
            lastRttMs = rttMs,
            throughputKbps = throughputKbps,
            smoothedStrengthPercent = smoothedPct,
            sampleCount = prevCount + 1,
            updatedAtEpochMs = System.currentTimeMillis()
        )
        metricsByPeer[canonical] = updatedMetrics
        if (!btAddress.isNullOrBlank()) {
            val normMac = normalizeKey(btAddress)
            emaByPeer[normMac] = nextEma
            metricsByPeer[normMac] = updatedMetrics
        }
        return smoothedPct
    }

    fun getPeerBtSignalPercent(peerKeyOrMac: String?): Int {
        if (peerKeyOrMac.isNullOrBlank()) return 0
        val canonical = resolveCanonicalKey(peerKeyOrMac, null)
        metricsByPeer[canonical]?.let { return it.smoothedStrengthPercent }
        val normalized = normalizeKey(peerKeyOrMac)
        metricsByPeer[normalized]?.let { return it.smoothedStrengthPercent }
        return 0
    }

    fun getPeerBurstMetrics(peerKeyOrMac: String?): BtPeerBurstMetrics? {
        if (peerKeyOrMac.isNullOrBlank()) return null
        val canonical = resolveCanonicalKey(peerKeyOrMac, null)
        return metricsByPeer[canonical] ?: metricsByPeer[normalizeKey(peerKeyOrMac)]
    }

    fun clearPeerMetrics(peerKeyOrMac: String) {
        val canonical = resolveCanonicalKey(peerKeyOrMac, null)
        val normalized = normalizeKey(peerKeyOrMac)
        emaByPeer.remove(canonical)
        emaByPeer.remove(normalized)
        metricsByPeer.remove(canonical)
        metricsByPeer.remove(normalized)
    }

    /**
     * Reads local SIM card presence (`hasSimCard`) and cellular signal bars (`0..4`),
     * supporting Dual-SIM slots, `SubscriptionManager.getDefaultDataSubscriptionId()`,
     * `TelephonyCallback`/`PhoneStateListener`, and `allCellInfo` fallback.
     */
    @SuppressLint("MissingPermission")
    fun readLocalCellularTelemetry(skipAllCellInfo: Boolean = isLowPowerIdle): Pair<Boolean, Int> {
        registerCellularSignalListenerIfPermitted()
        val tm = telephonyManager ?: return false to 0

        val hasPhoneState = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        val hasFineLocation = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val activeSubs = if (hasPhoneState) {
            runCatching { subscriptionManager?.activeSubscriptionInfoList.orEmpty() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val dataSubId = runCatching {
            SubscriptionManager.getDefaultDataSubscriptionId()
        }.getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)

        val hasReadySlot = (0..1).any { slot ->
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    tm.getSimState(slot) == TelephonyManager.SIM_STATE_READY
                } else {
                    false
                }
            }.getOrDefault(false)
        }
        val hasSim = runCatching {
            tm.simState == TelephonyManager.SIM_STATE_READY ||
                hasReadySlot ||
                activeSubs.isNotEmpty() ||
                dataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }.getOrDefault(false)

        if (!hasSim) return false to 0

        var bestBars = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            bestBars = maxOf(bestBars, extractBestLevelFromSignalStrength(runCatching { tm.signalStrength }.getOrNull()))
            if (dataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                val dataSubBars = runCatching {
                    extractBestLevelFromSignalStrength(tm.createForSubscriptionId(dataSubId).signalStrength)
                }.getOrDefault(0)
                bestBars = maxOf(bestBars, dataSubBars)
            }
            activeSubs.forEach { sub ->
                val subLevel = runCatching {
                    extractBestLevelFromSignalStrength(tm.createForSubscriptionId(sub.subscriptionId).signalStrength)
                }.getOrDefault(0)
                bestBars = maxOf(bestBars, subLevel)
            }
        }
        val cached = cachedCellularBars.get()
        if (cached >= 0) {
            bestBars = maxOf(bestBars, cached)
        }
        if (bestBars == 0 && hasFineLocation && !skipAllCellInfo) {
            val cellLevel = runCatching {
                @Suppress("DEPRECATION")
                val infos: List<CellInfo> = tm.allCellInfo.orEmpty()
                infos.filter { it.isRegistered }.maxOfOrNull { info ->
                    info.cellSignalStrength.level
                } ?: 0
            }.getOrDefault(0)
            bestBars = maxOf(bestBars, cellLevel)
        }

        return true to bestBars.coerceIn(0, 4)
    }

    @SuppressLint("MissingPermission")
    fun readLocalCellularNetworkType(): String {
        val tm = telephonyManager ?: return ""
        if (cachedNetworkTypeLabel.isNotBlank()) return cachedNetworkTypeLabel

        val hasPhoneState = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhoneState) return ""

        val dataSubId = runCatching {
            SubscriptionManager.getDefaultDataSubscriptionId()
        }.getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)

        val targetTm = if (dataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { tm.createForSubscriptionId(dataSubId) }.getOrDefault(tm)
        } else {
            tm
        }

        val netType = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val dataType = targetTm.dataNetworkType
                if (dataType != TelephonyManager.NETWORK_TYPE_UNKNOWN) dataType else targetTm.networkType
            } else {
                @Suppress("DEPRECATION")
                targetTm.networkType
            }
        }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)

        return mapNetworkTypeIntToLabel(netType)
    }

    @SuppressLint("MissingPermission")
    fun readLocalWifiSignalPercent(): Int {
        val wm = wifiManager ?: return 0
        val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java)
        val activeWifiNetwork = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        if (!activeWifiNetwork) return 0
        return runCatching {
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo ?: return@runCatching 0
            if (info.supplicantState != android.net.wifi.SupplicantState.COMPLETED) return@runCatching 0
            val rssi = info.rssi
            if (rssi <= -127 || rssi >= 0) return@runCatching 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.calculateSignalLevel(rssi) * 100 / wm.maxSignalLevel.coerceAtLeast(1)
            } else {
                ((rssi + 100) * 2).coerceIn(0, 100)
            }
        }.getOrDefault(0).coerceIn(0, 100)
    }

    fun readLocalSignalSnapshot(primaryBtPeerKey: String?): LocalSignalSnapshot {
        val (hasSim, cellBars) = readLocalCellularTelemetry()
        val cellNetType = if (hasSim) readLocalCellularNetworkType() else ""
        val wifiPct = readLocalWifiSignalPercent()
        val btPct = getPeerBtSignalPercent(primaryBtPeerKey)
        return LocalSignalSnapshot(
            hasSimCard = hasSim,
            cellularSignalBars = cellBars,
            cellularNetworkType = cellNetType,
            wifiSignalPercent = wifiPct,
            btSignalPercent = btPct
        )
    }

    private fun resolveCanonicalKey(peerKey: String, btAddress: String?): String {
        val trimmed = peerKey.trim()
        aliasToCanonicalPeer[normalizeKey(trimmed)]?.let { return it }
        if (!btAddress.isNullOrBlank()) {
            aliasToCanonicalPeer[normalizeKey(btAddress)]?.let { return it }
        }
        return if (trimmed.startsWith("bt-", ignoreCase = true)) {
            normalizeKey(trimmed)
        } else {
            trimmed
        }
    }

    private fun normalizeKey(raw: String): String {
        return raw.trim().removePrefix("bt-").removePrefix("BT-").uppercase()
    }

    companion object {
        const val BURST_PAYLOAD_BYTES = 512
        const val EMA_ALPHA = 0.5

        val PAYLOAD_512_BYTES: String = buildString(BURST_PAYLOAD_BYTES) {
            val pattern = "OMNISYNC_BT_PROBE_512B_V4_TIMED_BURST_"
            while (length < BURST_PAYLOAD_BYTES) {
                val remaining = BURST_PAYLOAD_BYTES - length
                append(if (remaining >= pattern.length) pattern else pattern.substring(0, remaining))
            }
        }

        fun mapRttMsToStrengthPercent(rttMs: Long): Int {
            val clampedRtt = rttMs.coerceAtLeast(1L)
            return when {
                clampedRtt <= 18L -> {
                    val ratio = (clampedRtt - 1L).toDouble() / 17.0
                    (100.0 - ratio * 5.0).roundToInt().coerceIn(95, 100)
                }
                clampedRtt <= 60L -> {
                    val ratio = (clampedRtt - 19L).toDouble() / 41.0
                    (94.0 - ratio * 29.0).roundToInt().coerceIn(65, 94)
                }
                clampedRtt <= 150L -> {
                    val ratio = (clampedRtt - 61L).toDouble() / 89.0
                    (64.0 - ratio * 39.0).roundToInt().coerceIn(25, 64)
                }
                else -> {
                    val capped = clampedRtt.coerceAtMost(450L)
                    val ratio = (capped - 151L).toDouble() / 299.0
                    (24.0 - ratio * 14.0).roundToInt().coerceIn(10, 24)
                }
            }
        }
    }
}
