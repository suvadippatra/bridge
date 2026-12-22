package com.omni.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WifiDirectPeerInfo(
    val deviceAddress: String,
    val deviceName: String,
    val peerDeviceId: String = "",
    val role: TopologyMode? = null,
    val isBridgeVerified: Boolean = false,
    val lastSeenEpochMs: Long = System.currentTimeMillis()
)

data class WifiDirectTempBroadcastRecord(
    val sessionId: String,
    val kindName: String,
    val senderName: String,
    val hostIp: String,
    val directSsid: String,
    val directPassphrase: String,
    val passcodeRequired: Boolean,
    val passcodeHash: String,
    val httpPort: Int,
    val audioUdpPort: Int,
    val mediaTitle: String,
    val peerAddress: String,
    val lastSeenEpochMs: Long = System.currentTimeMillis(),
    val senderDeviceId: String = ""
)

/**
 * Layer 2 Transport: Wi-Fi Direct P2P via [WifiP2pManager].
 * Supports both on-demand autonomous group creation and concurrent peer discovery +
 * [connectToWifiP2pPeer] with explicit `groupOwnerIntent` negotiation (0..15) so two
 * peers can connect even when neither device pre-created a Group Owner session.
 */
@SuppressLint("MissingPermission")
class WifiDirectTransport(
    private val context: Context,
    private val onGroupReady: (isGroupOwner: Boolean, groupOwnerIp: String) -> Unit,
    private val onPeersUpdated: (List<WifiP2pDevice>) -> Unit,
    private val discoveryArbiter: com.omni.bridge.transport.UnifiedDiscoveryArbiter? = null
) {
    private val manager: WifiP2pManager? =
        context.applicationContext.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _status = MutableStateFlow(WifiDirectStatus(isSupported = manager != null))
    val status: StateFlow<WifiDirectStatus> = _status.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<WifiP2pDevice>>(emptyList())
    val discoveredPeers: StateFlow<List<WifiP2pDevice>> = _discoveredPeers.asStateFlow()

    private val _dnsSdRolesByAddress = MutableStateFlow<Map<String, TopologyMode>>(emptyMap())
    val dnsSdRolesByAddress: StateFlow<Map<String, TopologyMode>> = _dnsSdRolesByAddress.asStateFlow()

    private val dnsSdIdsByAddress = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val dnsSdNamesByAddress = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val dnsSdSeenAtByAddress = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val _discoveredBridgePeers = MutableStateFlow<List<WifiDirectPeerInfo>>(emptyList())
    val discoveredBridgePeers: StateFlow<List<WifiDirectPeerInfo>> = _discoveredBridgePeers.asStateFlow()

    private val _discoveredTempBroadcasts = MutableStateFlow<List<WifiDirectTempBroadcastRecord>>(emptyList())
    val discoveredTempBroadcasts: StateFlow<List<WifiDirectTempBroadcastRecord>> = _discoveredTempBroadcasts.asStateFlow()
    private val tempBroadcastMap = java.util.concurrent.ConcurrentHashMap<String, WifiDirectTempBroadcastRecord>()

    private var activeDnsSdService: android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo? = null
    private var activeTempDnsSdService: android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo? = null
    private var receiverRegistered = false
    private var lastConnectingAddress: String? = null
    private var clearConnectingRunnable: Runnable? = null

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    )
                    val enabled = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    _status.value = _status.value.copy(isP2pEnabled = enabled)
                    com.omni.bridge.diagnostics.BugReportRecorder.record(
                        level = if (enabled) com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND else com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                        category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                        feature = "WifiDirectTransport",
                        summary = if (enabled) "Wi-Fi P2P hardware enabled" else "Wi-Fi P2P hardware disabled"
                    )
                }

                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (!hasP2pPermissions()) return
                    val ch = channel ?: return
                    manager?.requestPeers(ch) { peerList ->
                        val devices = peerList?.deviceList?.filter(::isLiveWifiP2pDevice).orEmpty()
                        _discoveredPeers.value = devices
                        _status.value = _status.value.copy(discoveredPeerCount = devices.size)
                        publishDiscoveredBridgePeers()
                        onPeersUpdated(devices)
                    }
                }

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val ch = channel ?: return
                    val p2pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, android.net.wifi.p2p.WifiP2pInfo::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                    }
                    @Suppress("DEPRECATION")
                    val netInfo = intent.getParcelableExtra<android.net.NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                    @Suppress("DEPRECATION")
                    val isNetConnected = (p2pInfo?.groupFormed == true) || (netInfo?.isConnected == true)
                    if (isNetConnected) {
                        if (p2pInfo?.groupFormed == true && p2pInfo.groupOwnerAddress != null) {
                            connectionInfoListener.onConnectionInfoAvailable(p2pInfo)
                        } else {
                            manager?.requestConnectionInfo(ch, connectionInfoListener)
                        }
                        if (hasP2pPermissions()) {
                            manager?.requestGroupInfo(ch) { group ->
                                _status.value = _status.value.copy(
                                    groupNetworkName = group?.networkName
                                )
                            }
                        }
                    } else {
                        clearConnectingState()
                        _status.value = _status.value.copy(
                            isGroupFormed = false,
                            isGroupOwner = false,
                            groupOwnerIp = null,
                            groupNetworkName = null
                        )
                        unbindProcessNetwork()
                    }
                }
            }
        }
    }

    private fun clearConnectingState() {
        clearConnectingRunnable?.let { mainHandler.removeCallbacks(it) }
        clearConnectingRunnable = null
        lastConnectingAddress = null
    }

    private fun publishDiscoveredBridgePeers(nowMs: Long = System.currentTimeMillis()) {
        pruneStaleDnsSdCaches(nowMs)
        val livePeers = buildLiveBridgePeers(
            devices = _discoveredPeers.value,
            rolesByAddress = _dnsSdRolesByAddress.value,
            idsByAddress = dnsSdIdsByAddress,
            namesByAddress = dnsSdNamesByAddress,
            dnsSeenAtByAddress = dnsSdSeenAtByAddress,
            nowMs = nowMs,
            dnsTtlMs = DNS_SD_STALE_TTL_MS
        )
        _discoveredBridgePeers.value = livePeers
    }

    private fun pruneStaleDnsSdCaches(nowMs: Long = System.currentTimeMillis()) {
        val expiredAddrs = dnsSdSeenAtByAddress.entries
            .filter { (_, seenMs) -> nowMs - seenMs > DNS_SD_STALE_TTL_MS }
            .map { it.key }
        if (expiredAddrs.isNotEmpty()) {
            expiredAddrs.forEach { addr ->
                dnsSdSeenAtByAddress.remove(addr)
                dnsSdIdsByAddress.remove(addr)
                dnsSdNamesByAddress.remove(addr)
            }
            _dnsSdRolesByAddress.value = _dnsSdRolesByAddress.value - expiredAddrs.toSet()
        }
    }

    private fun clearDiscoveredDiscoveryCaches() {
        _discoveredPeers.value = emptyList()
        _discoveredBridgePeers.value = emptyList()
        _dnsSdRolesByAddress.value = emptyMap()
        dnsSdIdsByAddress.clear()
        dnsSdNamesByAddress.clear()
        dnsSdSeenAtByAddress.clear()
        _status.value = _status.value.copy(discoveredPeerCount = 0)
    }

    private val connectionInfoListener = WifiP2pManager.ConnectionInfoListener { info ->
        if (info != null && info.groupFormed) {
            val ownerAddress = info.groupOwnerAddress?.hostAddress
            if (ownerAddress == null && !info.isGroupOwner) {
                val ch = channel
                val mgr = manager
                if (ch != null && mgr != null) {
                    mainHandler.postDelayed({
                        mgr.requestConnectionInfo(ch) { retryInfo ->
                            val retryIp = retryInfo?.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                            clearConnectingState()
                            _status.value = _status.value.copy(
                                isGroupFormed = true,
                                isGroupOwner = retryInfo?.isGroupOwner ?: false,
                                groupOwnerIp = retryIp
                            )
                            onGroupReady(retryInfo?.isGroupOwner ?: false, retryIp)
                        }
                    }, 350L)
                    return@ConnectionInfoListener
                }
            }
            val ownerIp = ownerAddress ?: "192.168.49.1"
            clearConnectingState()
            _status.value = _status.value.copy(
                isGroupFormed = true,
                isGroupOwner = info.isGroupOwner,
                groupOwnerIp = ownerIp
            )
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "WifiDirectTransport",
                summary = "Wi-Fi Direct group formed",
                detail = "isGroupOwner=${info.isGroupOwner}"
            )
            onGroupReady(info.isGroupOwner, ownerIp)
        }
    }

    private fun ensureChannelInitialized(): WifiP2pManager.Channel? {
        val mgr = manager ?: return null
        if (channel == null) {
            channel = runCatching {
                mgr.initialize(context.applicationContext, Looper.getMainLooper(), null)
            }.getOrNull()
        }
        return channel
    }

    fun start() {
        if (manager == null) return
        ensureChannelInitialized()
        registerReceiver()
    }

    fun stop() {
        unregisterReceiver()
        clearDnsSdServices()
        clearDiscoveredDiscoveryCaches()
        teardownGroup()
    }

    /**
     * Registers a Wi-Fi Direct Bonjour/DNS-SD local service (`_omnisync._tcp`) advertising
     * this device's active role (`HOST` / `RECEIVER`), `deviceId`, and `deviceName` so
     * nearby Bridge peers can filter out random TVs and printers.
     */
    fun registerDnsSdRoleService(
        deviceId: String,
        deviceName: String,
        role: TopologyMode
    ) {
        val mgr = manager ?: return
        val ch = ensureChannelInitialized() ?: return
        if (!hasP2pPermissions()) return

        runCatching {
            activeDnsSdService?.let { prev ->
                mgr.removeLocalService(ch, prev, null)
            }
            val record = mapOf(
                "app" to "omnisync",
                "id" to deviceId,
                "name" to deviceName.take(28),
                "role" to role.name
            )
            val serviceInfo = android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo.newInstance(
                "_omnisync",
                "_tcp",
                record
            )
            activeDnsSdService = serviceInfo
            mgr.addLocalService(ch, serviceInfo, null)
        }
    }

    fun registerTempNearbyDnsSdService(
        sessionId: String,
        kindName: String,
        senderName: String,
        hostIp: String,
        directSsid: String,
        directPassphrase: String,
        passcodeRequired: Boolean,
        httpPort: Int,
        audioUdpPort: Int,
        mediaTitle: String = "",
        senderDeviceId: String = ""
    ) {
        val mgr = manager ?: return
        val ch = ensureChannelInitialized() ?: return
        if (!hasP2pPermissions()) return

        runCatching {
            activeTempDnsSdService?.let { prev ->
                mgr.removeLocalService(ch, prev, null)
            }
            // Keep TXT lean (<180 bytes) so Android vendor Wi-Fi Direct firmware never drops it.
            // Passcode verification happens over the relay challenge-response after joining.
            val record = buildMap {
                put("app", "omnitemp")
                if (senderDeviceId.isNotBlank()) put("did", senderDeviceId.take(16))
                put("sid", sessionId.take(20))
                put("k", kindName.take(14))
                put("n", senderName.take(20))
                if (hostIp.isNotBlank()) put("ip", hostIp.take(20))
                if (directSsid.isNotBlank()) put("ss", directSsid.take(32))
                if (directPassphrase.isNotBlank()) put("pw", directPassphrase.take(63))
                put("lk", if (passcodeRequired) "1" else "0")
                put("hp", httpPort.toString())
                put("ap", audioUdpPort.toString())
                if (mediaTitle.isNotBlank()) put("mt", mediaTitle.take(20))
            }
            val serviceInfo = android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo.newInstance(
                "_omnitemp",
                "_tcp",
                record
            )
            activeTempDnsSdService = serviceInfo
            mgr.addLocalService(
                ch,
                serviceInfo,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        discoveryArbiter?.updateWifiDirectError(null)
                    }
                    override fun onFailure(reason: Int) {
                        discoveryArbiter?.updateWifiDirectError("DNS-SD register failed ($reason)")
                    }
                }
            )
        }
    }

    fun clearTempNearbyDnsSdService() {
        val mgr = manager ?: return
        val ch = channel ?: return
        val current = activeTempDnsSdService ?: return
        runCatching {
            mgr.removeLocalService(
                ch,
                current,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        if (activeTempDnsSdService === current) activeTempDnsSdService = null
                    }
                    override fun onFailure(reason: Int) {
                        discoveryArbiter?.updateWifiDirectError("DNS-SD remove failed ($reason)")
                    }
                }
            )
        }
    }

    private fun clearDnsSdServices() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching {
            activeDnsSdService?.let { mgr.removeLocalService(ch, it, null) }
            activeDnsSdService = null
            activeTempDnsSdService?.let { mgr.removeLocalService(ch, it, null) }
            activeTempDnsSdService = null
            mgr.clearServiceRequests(ch, null)
        }
    }

    /**
     * Hub-side on-demand high-bandwidth group creation.
     */
    fun createGroupOnDemand(onResult: (Boolean) -> Unit = {}) {
        val mgr = manager ?: return onResult(false)
        val ch = ensureChannelInitialized() ?: return onResult(false)
        if (!hasP2pPermissions()) return onResult(false)

        mgr.requestConnectionInfo(ch) { existingInfo ->
            if (existingInfo != null && existingInfo.groupFormed) {
                connectionInfoListener.onConnectionInfoAvailable(existingInfo)
                onResult(true)
            } else {
                val startLegacyGroup = {
                    mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            mgr.requestConnectionInfo(ch, connectionInfoListener)
                            onResult(true)
                        }

                        override fun onFailure(reason: Int) {
                            Log.w(TAG, "createGroup failed: reason=$reason; falling back to discoverPeers")
                            com.omni.bridge.diagnostics.BugReportRecorder.record(
                                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                                feature = "WifiDirectTransport",
                                summary = "Wi-Fi Direct legacy createGroup failed",
                                detail = "code=$reason desc=${describeP2pFailure(reason)}"
                            )
                            discoverPeers(onResult)
                        }
                    })
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val config2G = runCatching {
                        WifiP2pConfig.Builder()
                            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                            .build()
                    }.getOrNull()

                    if (config2G != null) {
                        mgr.createGroup(ch, config2G, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                mgr.requestConnectionInfo(ch, connectionInfoListener)
                                onResult(true)
                            }

                            override fun onFailure(reason: Int) {
                                Log.d(TAG, "createGroup 2.4GHz failed ($reason) — falling back to AUTO band")
                                com.omni.bridge.diagnostics.BugReportRecorder.record(
                                    level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                                    category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                                    feature = "WifiDirectTransport",
                                    summary = "Wi-Fi Direct 2.4GHz createGroup fallback to AUTO",
                                    detail = "code=$reason"
                                )
                                val configAuto = runCatching {
                                    WifiP2pConfig.Builder()
                                        .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                                        .build()
                                }.getOrNull()
                                if (configAuto != null) {
                                    mgr.createGroup(ch, configAuto, object : WifiP2pManager.ActionListener {
                                        override fun onSuccess() {
                                            mgr.requestConnectionInfo(ch, connectionInfoListener)
                                            onResult(true)
                                        }

                                        override fun onFailure(rAuto: Int) {
                                            com.omni.bridge.diagnostics.BugReportRecorder.record(
                                                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                                                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                                                feature = "WifiDirectTransport",
                                                summary = "Wi-Fi Direct AUTO createGroup fallback to legacy",
                                                detail = "code=$rAuto"
                                            )
                                            startLegacyGroup()
                                        }
                                    })
                                } else {
                                    startLegacyGroup()
                                }
                            }
                        })
                    } else {
                        startLegacyGroup()
                    }
                } else {
                    startLegacyGroup()
                }
            }
        }
    }

    /**
     * Creates or queries an autonomous Wi-Fi Direct group with retry backoff (up to ~3 seconds)
     * and returns its SSID, passphrase, and Group Owner IP so credentials are never dropped when
     * Android 13–15 takes >350ms to populate [WifiP2pManager.requestGroupInfo].
     */
    fun createGroupWithCredentials(
        onFailed: () -> Unit = {},
        onCredentialsReady: (ssid: String, passphrase: String, groupOwnerIp: String) -> Unit
    ) {
        val mgr = manager ?: return onFailed()
        val ch = ensureChannelInitialized() ?: return onFailed()
        if (!hasP2pPermissions()) return onFailed()

        fun pollGroupInfoWithRetry(attempt: Int) {
            if (!hasP2pPermissions()) return onFailed()
            mgr.requestGroupInfo(ch) { group ->
                val ssid = group?.networkName.orEmpty()
                val pass = group?.passphrase.orEmpty()
                val ip = _status.value.groupOwnerIp ?: "192.168.49.1"
                if (ssid.isNotBlank() && pass.isNotBlank()) {
                    _status.value = _status.value.copy(
                        isGroupFormed = true,
                        isGroupOwner = group?.isGroupOwner ?: true,
                        groupOwnerIp = ip,
                        groupNetworkName = ssid
                    )
                    onCredentialsReady(ssid, pass, ip)
                } else if (attempt < GROUP_INFO_RETRY_DELAYS_MS.size) {
                    val delayMs = GROUP_INFO_RETRY_DELAYS_MS[attempt]
                    mainHandler.postDelayed({ pollGroupInfoWithRetry(attempt + 1) }, delayMs)
                } else {
                    Log.w(TAG, "requestGroupInfo did not populate SSID/passphrase after ${attempt + 1} attempts")
                    onFailed()
                }
            }
        }

        mgr.requestGroupInfo(ch) { existingGroup ->
            val existingSsid = existingGroup?.networkName.orEmpty()
            val existingPass = existingGroup?.passphrase.orEmpty()
            if (existingSsid.isNotBlank() && existingPass.isNotBlank()) {
                val ip = _status.value.groupOwnerIp ?: "192.168.49.1"
                _status.value = _status.value.copy(
                    isGroupFormed = true,
                    isGroupOwner = existingGroup?.isGroupOwner ?: true,
                    groupOwnerIp = ip,
                    groupNetworkName = existingSsid
                )
                onCredentialsReady(existingSsid, existingPass, ip)
            } else {
                createGroupOnDemand { ok ->
                    if (ok) {
                        mainHandler.postDelayed({ pollGroupInfoWithRetry(0) }, 250L)
                    } else {
                        onFailed()
                    }
                }
            }
        }
    }

    /**
     * Joins an autonomous Wi-Fi Direct group by SSID & passphrase over the shared [WifiP2pManager.Channel].
     */
    fun joinGroupViaP2pConfig(
        ssid: String,
        passphrase: String,
        onResult: (Boolean) -> Unit = {}
    ) {
        val mgr = manager ?: return onResult(false)
        val ch = ensureChannelInitialized() ?: return onResult(false)
        if (!hasP2pPermissions()) return onResult(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            fun pollGroupFormed(attempt: Int) {
                mgr.requestConnectionInfo(ch) { info ->
                    if (info != null) {
                        connectionInfoListener.onConnectionInfoAvailable(info)
                    }
                    if (info?.groupFormed == true || attempt >= 8) {
                        onResult(info?.groupFormed == true)
                    } else {
                        mainHandler.postDelayed({ pollGroupFormed(attempt + 1) }, 450L)
                    }
                }
            }

            fun connectWithConfig(config: WifiP2pConfig, fallbackConfig: WifiP2pConfig?) {
                mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        mainHandler.postDelayed({ pollGroupFormed(0) }, 500L)
                    }

                    override fun onFailure(reason: Int) {
                        if (fallbackConfig != null) {
                            Log.w(TAG, "joinGroupViaP2pConfig($ssid) 2.4GHz failed (reason=$reason); retrying AUTO band")
                            connectWithConfig(fallbackConfig, null)
                        } else {
                            Log.w(TAG, "joinGroupViaP2pConfig($ssid) failed: reason=$reason")
                            onResult(false)
                        }
                    }
                })
            }

            val config2g = runCatching {
                WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(passphrase)
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                    .build()
            }.getOrNull()
            val configAuto = runCatching {
                WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(passphrase)
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                    .build()
            }.getOrNull()
            val primary = config2g ?: configAuto
            if (primary != null) {
                connectWithConfig(primary, if (config2g != null) configAuto else null)
                return
            }
        }
        onResult(false)
    }

    /**
     * Secondary-side or concurrent P2P peer discovery + DNS-SD service discovery.
     */
    fun clearAndDiscoverPeers(onResult: (Boolean) -> Unit = {}) {
        clearDiscoveredDiscoveryCaches()
        discoverPeers(onResult)
    }

    fun discoverPeers(onResult: (Boolean) -> Unit = {}) {
        val mgr = manager ?: return onResult(false)
        val ch = ensureChannelInitialized() ?: return onResult(false)
        if (!hasP2pPermissions()) {
            discoveryArbiter?.updateWifiDirectError("Allow Nearby Wi-Fi / Location permission")
            return onResult(false)
        }

        clearDiscoveredDiscoveryCaches()

        runCatching {
            mgr.setDnsSdResponseListeners(
                ch,
                { _, _, _ -> },
                { _, record, srcDevice ->
                    val appTag = record["app"].orEmpty()
                    val addr = srcDevice?.deviceAddress?.uppercase()?.trim().orEmpty()
                    val now = System.currentTimeMillis()
                    if (appTag == "omnisync") {
                        val roleStr = record["role"].orEmpty()
                        val role = runCatching { TopologyMode.valueOf(roleStr) }.getOrDefault(TopologyMode.SIMULTANEOUS)
                        if (addr.isNotBlank() && (srcDevice == null || isLiveWifiP2pDevice(srcDevice))) {
                            dnsSdSeenAtByAddress[addr] = now
                            record["id"]?.trim()?.takeIf { it.isNotEmpty() }?.let { dnsSdIdsByAddress[addr] = it }
                            record["name"]?.trim()?.takeIf { it.isNotEmpty() }?.let { dnsSdNamesByAddress[addr] = it }
                            _dnsSdRolesByAddress.value = _dnsSdRolesByAddress.value + (addr to role)
                            publishDiscoveredBridgePeers(now)
                        }
                    } else if (appTag == "omnitemp") {
                        val sid = record["sid"].orEmpty().trim()
                        if (sid.isNotBlank()) {
                            val item = WifiDirectTempBroadcastRecord(
                                sessionId = sid,
                                kindName = record["k"].orEmpty().ifBlank { "SYNC_PLAY" },
                                senderName = record["n"].orEmpty().ifBlank { srcDevice?.deviceName ?: "Nearby Host" },
                                hostIp = record["ip"].orEmpty(),
                                directSsid = record["ss"].orEmpty(),
                                directPassphrase = record["pw"].orEmpty(),
                                passcodeRequired = record["lk"] == "1",
                                passcodeHash = "",
                                httpPort = record["hp"]?.toIntOrNull() ?: RemoteFileAndStreamServer.HTTP_PORT,
                                audioUdpPort = record["ap"]?.toIntOrNull() ?: MultiSpeakerAudioEngine.UDP_AUDIO_PORT,
                                mediaTitle = record["mt"].orEmpty(),
                                peerAddress = addr,
                                lastSeenEpochMs = now,
                                senderDeviceId = record["did"].orEmpty().trim()
                            )
                            tempBroadcastMap[sid] = item
                            val cutoff = now - DNS_SD_STALE_TTL_MS
                            tempBroadcastMap.entries.removeIf { it.value.lastSeenEpochMs < cutoff }
                            _discoveredTempBroadcasts.value = tempBroadcastMap.values.sortedByDescending { it.lastSeenEpochMs }
                        }
                    }
                }
            )
            val req = android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest.newInstance()
            mgr.clearServiceRequests(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    mgr.addServiceRequest(ch, req, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (hasP2pPermissions()) {
                                runCatching { mgr.discoverServices(ch, null) }
                            }
                        }
                        override fun onFailure(reason: Int) {
                            discoveryArbiter?.updateWifiDirectError(describeP2pFailure(reason))
                        }
                    })
                }
                override fun onFailure(reason: Int) {
                    mgr.addServiceRequest(ch, req, null)
                }
            })
        }

        mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                discoveryArbiter?.updateWifiDirectError(null)
                mainHandler.postDelayed({
                    if (hasP2pPermissions()) {
                        runCatching { mgr.discoverServices(ch, null) }
                    }
                }, 450L)
                onResult(true)
            }

            override fun onFailure(reason: Int) {
                Log.w(TAG, "discoverPeers failed: reason=$reason")
                discoveryArbiter?.updateWifiDirectError(describeP2pFailure(reason))
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                    category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                    feature = "WifiDirectTransport",
                    summary = "Wi-Fi Direct discoverPeers failed",
                    detail = "code=$reason desc=${describeP2pFailure(reason)}"
                )
                runCatching { mgr.discoverServices(ch, null) }
                onResult(false)
            }
        })
    }

    /**
     * Connects to a discovered Wi-Fi Direct peer with explicit [groupOwnerIntent] negotiation (0..15),
     * enabling two concurrent peers to form a Wi-Fi Direct group even if neither device started
     * as an autonomous Group Owner beforehand.
     */
    fun connectToWifiP2pPeer(
        deviceAddress: String,
        groupOwnerIntent: Int = DEFAULT_GROUP_OWNER_INTENT,
        onResult: (Boolean) -> Unit = {}
    ) {
        val cleanAddress = deviceAddress.trim()
        if (cleanAddress.isBlank()) return onResult(false)
        if (_status.value.isGroupFormed) return onResult(true)
        if (lastConnectingAddress == cleanAddress) return onResult(true)

        val mgr = manager ?: return onResult(false)
        val ch = ensureChannelInitialized() ?: return onResult(false)
        if (!hasP2pPermissions()) return onResult(false)

        val config = WifiP2pConfig().apply {
            this.deviceAddress = cleanAddress
            this.wps.setup = WpsInfo.PBC
            this.groupOwnerIntent = groupOwnerIntent.coerceIn(MIN_GROUP_OWNER_INTENT, MAX_GROUP_OWNER_INTENT)
        }
        clearConnectingState()
        lastConnectingAddress = cleanAddress
        val resetRunnable = Runnable {
            if (lastConnectingAddress == cleanAddress && !_status.value.isGroupFormed) {
                lastConnectingAddress = null
            }
        }
        clearConnectingRunnable = resetRunnable
        mainHandler.postDelayed(resetRunnable, 15_000L)
        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.d(TAG, "WifiP2pManager.connect initiated to $cleanAddress (intent=${config.groupOwnerIntent})")
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                    category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                    feature = "WifiDirectTransport",
                    summary = "Wi-Fi Direct peer connect initiated",
                    detail = "goIntent=${config.groupOwnerIntent}"
                )
                onResult(true)
            }

            override fun onFailure(reason: Int) {
                clearConnectingState()
                Log.w(TAG, "connectToWifiP2pPeer($cleanAddress) failed: reason=$reason")
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                    category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                    feature = "WifiDirectTransport",
                    summary = "Wi-Fi Direct peer connect failed",
                    detail = "code=$reason desc=${describeP2pFailure(reason)}"
                )
                onResult(false)
            }
        })
    }

    fun connectToPeer(
        deviceAddress: String,
        groupOwnerIntent: Int = DEFAULT_GROUP_OWNER_INTENT
    ) {
        connectToWifiP2pPeer(deviceAddress = deviceAddress, groupOwnerIntent = groupOwnerIntent)
    }

    /**
     * Explicitly stops ongoing Wi-Fi Direct peer and DNS-SD service discovery so the Wi-Fi radio
     * returns to low power and does not starve STA Wi-Fi throughput when idle.
     */
    fun stopPeerDiscovery() {
        val mgr = manager ?: return
        val ch = channel ?: return
        clearConnectingState()
        runCatching { mgr.stopPeerDiscovery(ch, null) }
        runCatching { mgr.clearServiceRequests(ch, null) }
    }

    fun teardownGroup() {
        val mgr = manager ?: return
        val ch = channel ?: return
        stopPeerDiscovery()
        lastConnectingAddress = null
        unbindProcessNetwork()
        runCatching {
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _status.value = _status.value.copy(
                        isGroupFormed = false,
                        isGroupOwner = false,
                        groupOwnerIp = null,
                        groupNetworkName = null
                    )
                }

                override fun onFailure(reason: Int) {}
            })
        }
    }

    private fun unbindProcessNetwork() {
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val arbiter = discoveryArbiter
            if (arbiter != null) {
                arbiter.releaseNetworkBindingLease("wifi_direct_transport", cm)
            } else {
                cm?.bindProcessToNetwork(null)
            }
        }
    }

    internal fun hasP2pPermissions(): Boolean {
        val fineLocation = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val nearbyWifi = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
            nearbyWifi || fineLocation
        } else {
            fineLocation
        }
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(p2pReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(p2pReceiver) }
        receiverRegistered = false
    }

    companion object {
        private const val TAG = "WifiDirectTransport"
        const val MIN_GROUP_OWNER_INTENT = 0
        const val DEFAULT_GROUP_OWNER_INTENT = 7
        const val MAX_GROUP_OWNER_INTENT = 15
        const val HUB_GROUP_OWNER_INTENT = 14
        const val COMPANION_GROUP_OWNER_INTENT = 2
        const val DNS_SD_STALE_TTL_MS = 18_000L
        private val GROUP_INFO_RETRY_DELAYS_MS = longArrayOf(300L, 400L, 500L, 500L, 500L, 500L)

        fun describeP2pFailure(reason: Int): String = when (reason) {
            WifiP2pManager.BUSY -> "Wi-Fi Direct busy — retry in a moment"
            WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct unsupported on this phone"
            WifiP2pManager.NO_SERVICE_REQUESTS -> "Wi-Fi Direct service request missing"
            else -> "Wi-Fi Direct error (code $reason)"
        }

        fun isLiveWifiP2pDevice(device: WifiP2pDevice): Boolean {
            return device.status == WifiP2pDevice.AVAILABLE ||
                device.status == WifiP2pDevice.INVITED ||
                device.status == WifiP2pDevice.CONNECTED
        }

        fun buildLiveBridgePeers(
            devices: List<WifiP2pDevice>,
            rolesByAddress: Map<String, TopologyMode>,
            idsByAddress: Map<String, String>,
            namesByAddress: Map<String, String>,
            dnsSeenAtByAddress: Map<String, Long>,
            nowMs: Long = System.currentTimeMillis(),
            dnsTtlMs: Long = DNS_SD_STALE_TTL_MS
        ): List<WifiDirectPeerInfo> {
            val mapped = devices.filter(::isLiveWifiP2pDevice).mapNotNull { dev ->
                val addr = dev.deviceAddress?.uppercase()?.trim().orEmpty()
                if (addr.isBlank()) return@mapNotNull null
                val dnsFresh = (dnsSeenAtByAddress[addr]?.let { nowMs - it <= dnsTtlMs }) == true
                val dnsRole = if (dnsFresh) rolesByAddress[addr] else null
                val dnsId = if (dnsFresh) idsByAddress[addr].orEmpty() else ""
                val dnsName = (if (dnsFresh) namesByAddress[addr]?.takeIf { it.isNotBlank() } else null)
                    ?: dev.deviceName?.trim()?.takeIf { it.isNotBlank() }
                    ?: "Wi-Fi Direct Device"
                WifiDirectPeerInfo(
                    deviceAddress = addr,
                    deviceName = dnsName,
                    peerDeviceId = dnsId,
                    role = dnsRole,
                    isBridgeVerified = dnsRole != null || dnsId.isNotBlank(),
                    lastSeenEpochMs = nowMs
                )
            }
            val freshDnsOnly = (rolesByAddress.keys + idsByAddress.keys)
                .map { it.uppercase().trim() }
                .distinct()
                .filter { addr ->
                    val seenAt = dnsSeenAtByAddress[addr] ?: 0L
                    (nowMs - seenAt) <= dnsTtlMs &&
                        mapped.none { it.deviceAddress.equals(addr, ignoreCase = true) }
                }
                .map { addr ->
                    val role = rolesByAddress[addr]
                    WifiDirectPeerInfo(
                        deviceAddress = addr,
                        deviceName = namesByAddress[addr]?.takeIf { it.isNotBlank() }
                            ?: "Bridge ${role?.label ?: "Direct"}",
                        peerDeviceId = idsByAddress[addr].orEmpty(),
                        role = role,
                        isBridgeVerified = true,
                        lastSeenEpochMs = dnsSeenAtByAddress[addr] ?: nowMs
                    )
                }
            return (mapped + freshDnsOnly)
                .sortedWith(
                    compareByDescending<WifiDirectPeerInfo> { it.isBridgeVerified }
                        .thenBy { it.deviceName.lowercase() }
                )
        }
    }
}
