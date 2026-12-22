package com.omni.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles remote `HotspotWakeCommand` and V3 System Tethered Hotspot + Password Privacy flows:
 * 1. Host Side:
 *    - Supports **System Tethering Hotspot** ([startSystemTetheredHotspot]) via `TetheringManager` /
 *      `ConnectivityManager.startTethering` reflection or [AutoBypassAccessibilityService] Quick Settings
 *      tile click so real SIM cellular internet is shared with the companion device, falling back
 *      cleanly to `WifiManager.startLocalOnlyHotspot` when system tethering is unavailable.
 *    - Respects Hotspot Password Privacy: does NOT automatically expose the password unless the
 *      Receiver already has it saved or explicitly requests it via [ControlPacket.HotspotPasswordRequestPacket]
 *      when `allowHotspotPasswordSharing == true`.
 * 2. Receiver Side:
 *    - Implements [joinRemoteHotspot] using [WifiNetworkSpecifier] and
 *      [ConnectivityManager.requestNetwork], exposing [activeHotspotNetwork] (`StateFlow<Network?>`)
 *      so sockets call `network.bindSocket(socket)` and `CompanionInternetVpnService` calls
 *      `setUnderlyingNetworks` without hijacking process-wide routing.
 *    - Exposes [HotspotWakeState.needsHotspotPasswordFromHost] when the Receiver does not have the
 *      Host's Hotspot password saved yet, powering the `'Ask Host for Hotspot Password'` UI action.
 */
class HotspotWakeController(
    private val context: Context,
    private val onHotspotActive: (ssid: String, passphrase: String) -> Unit
) {
    private val wifiManager: WifiManager? =
        context.applicationContext.getSystemService(WifiManager::class.java)
    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var activeClientNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingJoinTimeoutRunnable: Runnable? = null

    private val _activeHotspotNetwork = MutableStateFlow<Network?>(null)
    val activeHotspotNetwork: StateFlow<Network?> = _activeHotspotNetwork.asStateFlow()

    private val _state = MutableStateFlow(HotspotWakeState())
    val state: StateFlow<HotspotWakeState> = _state.asStateFlow()

    fun handleWakeCommand(
        command: ControlPacket.HotspotWakeCommand,
        savedPassphraseForHost: String? = null,
        allPeersSupport5Ghz: Boolean = true
    ) {
        val targetBand = if (command.preferredBand == HotspotBand.BAND_5GHZ && !allPeersSupport5Ghz) {
            Log.d(TAG, "Connected peer is 2.4GHz only — dynamically negotiating remote hotspot band to 2.4GHz")
            HotspotBand.BAND_2_4GHZ
        } else {
            command.preferredBand
        }

        if (command.enableHotspot) {
            val preferredSsid = command.preferredSsid
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "HotspotWakeController",
                summary = "Received remote hotspot wake command",
                detail = "band=${targetBand.label} hasSsid=${!preferredSsid.isNullOrBlank()}"
            )
            if (!preferredSsid.isNullOrBlank()) {
                val effectivePass = command.preferredPassphrase?.takeIf { it.isNotBlank() }
                    ?: savedPassphraseForHost?.takeIf { it.isNotBlank() }
                if (effectivePass != null) {
                    joinRemoteHotspot(
                        ssid = preferredSsid,
                        passphrase = effectivePass,
                        targetIp = command.targetIp,
                        preferredBand = targetBand
                    )
                } else {
                    markPasswordRequiredFromHost(
                        ssid = preferredSsid,
                        targetIp = command.targetIp,
                        preferredBand = targetBand
                    )
                }
            } else {
                // If band changed while already running, restart with new band
                if (reservation != null && _state.value.activeBand != targetBand) {
                    stopLocalHotspot()
                }
                startSystemTetheredHotspot(targetBand)
            }
        } else {
            stopLocalHotspot()
            disconnectRemoteHotspot()
        }
    }

    /**
     * Marks that the Host has activated its Wi-Fi Hotspot (`[ssid]`), but this Receiver does not
     * have the passphrase saved locally yet. Surfaces `needsHotspotPasswordFromHost = true` so the
     * user can tap `'Ask Host for Hotspot Password'`.
     */
    fun markPasswordRequiredFromHost(
        ssid: String,
        targetIp: String?,
        preferredBand: HotspotBand = HotspotBand.BAND_5GHZ
    ) {
        val cleanSsid = ssid.trim().trim('"')
        _state.value = _state.value.copy(
            activeBand = preferredBand,
            needsHotspotPasswordFromHost = true,
            pendingRemoteHotspotSsid = cleanSsid,
            pendingRemoteHotspotIp = targetIp,
            hotspotPasswordDenialReason = null,
            statusNote = "Host Hotspot '$cleanSsid' is ready — tap 'Ask Host for Hotspot Password' to connect"
        )
    }

    /**
     * Processes a [ControlPacket.HotspotPasswordResponsePacket] returned by the Host after the
     * Receiver tapped `'Ask Host for Hotspot Password'`.
     */
    fun handlePasswordResponse(
        response: ControlPacket.HotspotPasswordResponsePacket,
        onBound: (resolvedGatewayOrTargetIp: String?) -> Unit = {}
    ) {
        val respSsid = response.ssid
        val respPassphrase = response.passphrase
        if (response.allowed && !respSsid.isNullOrBlank() && !respPassphrase.isNullOrBlank()) {
            _state.value = _state.value.copy(
                needsHotspotPasswordFromHost = false,
                hotspotPasswordDenialReason = null
            )
            joinRemoteHotspot(
                ssid = respSsid,
                passphrase = respPassphrase,
                targetIp = response.targetIp ?: _state.value.pendingRemoteHotspotIp,
                preferredBand = response.preferredBand,
                onBound = onBound
            )
        } else {
            val denialReason = response.reason.ifBlank {
                "Password sharing is OFF in Host Settings. Connect before Backpack Mode or enable sharing on Host."
            }
            _state.value = _state.value.copy(
                needsHotspotPasswordFromHost = true,
                hotspotPasswordDenialReason = denialReason,
                statusNote = denialReason
            )
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "HotspotWakeController",
                summary = "Hotspot password request denied by host"
            )
        }
    }

    /**
     * Step C of 3-Tier Connection Escalation:
     * Attempts to start the **System Tethered Wi-Fi Hotspot** (sharing real SIM cellular internet)
     * via `TetheringManager` / `ConnectivityManager.startTethering` reflection or
     * [AutoBypassAccessibilityService.requestQuickSettingsHotspotToggle]. If system tethering
     * credentials are readable, publishes them immediately; otherwise falls back cleanly to
     * [startLocalHotspot] so app-to-app high-speed TCP always succeeds.
     */
    @SuppressLint("MissingPermission")
    fun startSystemTetheredHotspot(preferredBand: HotspotBand = HotspotBand.BAND_5GHZ) {
        val wm = wifiManager ?: return
        _state.value = _state.value.copy(
            isTransitioning = true,
            activeBand = preferredBand,
            statusNote = "Starting ${preferredBand.label} Hotspot..."
        )
        val triggeredQuickSettingsTile = AutoBypassAccessibilityService.requestQuickSettingsHotspotToggle()
        val startedTetheringReflection = if (!triggeredQuickSettingsTile) {
            tryStartSystemTetheringReflection()
        } else {
            true
        }

        val systemApCreds = readSystemSoftApCredentialsReflection(wm)
        if ((startedTetheringReflection || triggeredQuickSettingsTile) &&
            systemApCreds != null &&
            systemApCreds.first.isNotBlank() &&
            systemApCreds.second.length >= 8
        ) {
            val sysSsid = systemApCreds.first
            val sysPass = systemApCreds.second
            _state.value = _state.value.copy(
                isActive = true,
                isTransitioning = false,
                isSystemTetheredHotspot = true,
                activeBand = preferredBand,
                ssid = sysSsid,
                passphrase = sysPass,
                statusNote = "System Hotspot active ($sysSsid · ${preferredBand.label} · Internet Shared)"
            )
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.ACTIVITY,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "HotspotWakeController",
                summary = "System tethered hotspot activated",
                detail = "band=${preferredBand.label} qsTile=$triggeredQuickSettingsTile"
            )
            onHotspotActive(sysSsid, sysPass)
            return
        }

        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
            category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
            feature = "HotspotWakeController",
            summary = "System hotspot unavailable; falling back to LocalOnlyHotspot",
            detail = "band=${preferredBand.label} qsTile=$triggeredQuickSettingsTile reflectionStarted=$startedTetheringReflection"
        )
        // Fall back to LocalOnlyHotspot when privileged system tethering / SoftAp config is inaccessible
        startLocalHotspot(preferredBand)
    }

    private fun tryStartSystemTetheringReflection(): Boolean {
        val cm = connectivityManager ?: return false
        return try {
            val callbackClass = Class.forName("android.net.ConnectivityManager\$OnStartTetheringCallback")
            val startTetheringMethod = cm.javaClass.getMethod(
                "startTethering",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                callbackClass,
                Handler::class.java
            )
            val callback = if (callbackClass.isInterface) {
                Proxy.newProxyInstance(
                    callbackClass.classLoader,
                    arrayOf(callbackClass)
                ) { _, method, _ ->
                    when (method?.name) {
                        "onTetheringStarted" -> {
                            Log.d(TAG, "System tethering started via reflection")
                            com.omni.bridge.diagnostics.BugReportRecorder.record(
                                level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                                feature = "HotspotWakeController",
                                summary = "System tethering reflection callback started"
                            )
                        }
                        "onTetheringFailed" -> {
                            Log.w(TAG, "System tethering failed via reflection")
                            com.omni.bridge.diagnostics.BugReportRecorder.record(
                                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                                feature = "HotspotWakeController",
                                summary = "System tethering reflection failed (OEM restriction)"
                            )
                        }
                    }
                    null
                }
            } else {
                // OnStartTetheringCallback is an abstract class on some Android APIs;
                // Proxy.newProxyInstance only accepts interfaces.
                null
            }
            // TETHERING_WIFI = 0
            startTetheringMethod.invoke(cm, 0, true, callback, mainHandler)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun readSystemSoftApCredentialsReflection(wm: WifiManager): Pair<String, String>? {
        return try {
            val getSoftApMethod = wm.javaClass.getMethod("getSoftApConfiguration")
            val softApConfig = getSoftApMethod.invoke(wm) ?: return null
            val ssid = softApConfig.javaClass.getMethod("getSsid").invoke(softApConfig)
                ?.toString()?.trim('"')?.takeIf { it.isNotBlank() } ?: return null
            val pass = softApConfig.javaClass.getMethod("getPassphrase").invoke(softApConfig)
                ?.toString()?.trim('"').orEmpty()
            ssid to pass
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun startLocalHotspot(preferredBand: HotspotBand = HotspotBand.BAND_5GHZ) {
        val wm = wifiManager ?: return
        if (reservation != null && _state.value.activeBand == preferredBand) {
            val currentSsid = _state.value.ssid ?: "Bridge-AP"
            val currentPass = _state.value.passphrase.orEmpty()
            onHotspotActive(currentSsid, currentPass)
            return
        }

        val hasLocationOrNearby = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }

        if (!hasLocationOrNearby) {
            _state.value = _state.value.copy(
                isActive = false,
                isTransitioning = false,
                activeBand = preferredBand,
                statusNote = "Grant Nearby Wi-Fi / Location permission in Setup to start ${preferredBand.label} Hotspot"
            )
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "HotspotWakeController",
                summary = "LocalOnlyHotspot blocked: Nearby Wi-Fi/Location permission missing"
            )
            return
        }

        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation?) {
                reservation = res
                @Suppress("DEPRECATION")
                val config = res?.wifiConfiguration
                @Suppress("DEPRECATION")
                val ssid = config?.SSID?.trim('"') ?: "Bridge-${preferredBand.label.replace(" ", "")}"
                @Suppress("DEPRECATION")
                val pass = config?.preSharedKey?.trim('"') ?: ""

                _state.value = _state.value.copy(
                    isActive = true,
                    isTransitioning = false,
                    isSystemTetheredHotspot = false,
                    activeBand = preferredBand,
                    ssid = ssid,
                    passphrase = pass,
                    statusNote = "Hotspot active ($ssid · ${preferredBand.label} · Internet Proxy :45458)"
                )
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.ACTIVITY,
                    category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                    feature = "HotspotWakeController",
                    summary = "LocalOnlyHotspot started",
                    detail = "band=${preferredBand.label}"
                )
                onHotspotActive(ssid, pass)
            }

            override fun onStopped() {
                reservation = null
                _state.value = _state.value.copy(
                    isActive = false,
                    isTransitioning = false,
                    isSystemTetheredHotspot = false,
                    ssid = null,
                    passphrase = null,
                    statusNote = "Hotspot stopped"
                )
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                    category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                    feature = "HotspotWakeController",
                    summary = "LocalOnlyHotspot stopped"
                )
            }

            override fun onFailed(reason: Int) {
                reservation = null
                Log.w(TAG, "startLocalOnlyHotspot failed with reason=$reason")
                _state.value = _state.value.copy(
                    isActive = false,
                    isTransitioning = false,
                    isSystemTetheredHotspot = false,
                    statusNote = "Hotspot unavailable (code $reason) — using Bluetooth RFCOMM / Wi-Fi Direct"
                )
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.ERROR,
                    category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                    feature = "HotspotWakeController",
                    summary = "LocalOnlyHotspot start failed",
                    detail = "code=$reason band=${preferredBand.label}"
                )
            }
        }

        try {
            val startedWithCustomBand = tryStartHotspotWithBandReflection(wm, preferredBand, callback)
            if (!startedWithCustomBand) {
                wm.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Hotspot start exception: ${e.message}")
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.ERROR,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "HotspotWakeController",
                summary = "LocalOnlyHotspot start threw exception",
                detail = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
            )
            _state.value = _state.value.copy(
                isActive = false,
                isTransitioning = false,
                statusNote = "Hotspot start error: ${e.message}"
            )
        }
    }

    /**
     * Attempts to configure the requested 2.4GHz / 5GHz band via `SoftApConfiguration.Builder`
     * on Android 11+ (API 30+) if accessible, falling back cleanly to standard `startLocalOnlyHotspot`.
     */
    private fun tryStartHotspotWithBandReflection(
        wm: WifiManager,
        preferredBand: HotspotBand,
        callback: WifiManager.LocalOnlyHotspotCallback
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            val builderClass = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
            val builderInstance = builderClass.getDeclaredConstructor().newInstance()
            val setBandMethod = builderClass.getMethod("setBand", Int::class.javaPrimitiveType)
            // SoftApConfiguration: BAND_2GHZ = 1, BAND_5GHZ = 2, BAND_ANY = 3 (or 1 or 2)
            val bandConstant = when (preferredBand) {
                HotspotBand.BAND_2_4GHZ -> 1
                HotspotBand.BAND_5GHZ -> 2
                HotspotBand.BAND_AUTO -> 3
            }
            setBandMethod.invoke(builderInstance, bandConstant)
            val buildMethod = builderClass.getMethod("build")
            val softApConfig = buildMethod.invoke(builderInstance)
            val softApConfigClass = Class.forName("android.net.wifi.SoftApConfiguration")
            val startMethod = wm.javaClass.getMethod(
                "startLocalOnlyHotspot",
                softApConfigClass,
                java.util.concurrent.Executor::class.java,
                WifiManager.LocalOnlyHotspotCallback::class.java
            )
            val mainExecutor = ContextCompat.getMainExecutor(context)
            startMethod.invoke(wm, softApConfig, mainExecutor, callback)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Joins a remote peer's Wi-Fi Hotspot programmatically using [WifiNetworkSpecifier] and
     * binds the app process to the resulting [Network] so TCP (45455) and HTTP (45457) traffic
     * routes directly over the hotspot subnet without leaving the app.
     */
    fun joinRemoteHotspot(
        ssid: String,
        passphrase: String,
        targetIp: String? = null,
        preferredBand: HotspotBand = HotspotBand.BAND_5GHZ,
        onBound: (resolvedGatewayOrTargetIp: String?) -> Unit = {}
    ) {
        val cleanSsid = ssid.trim().trim('"')
        val cleanPass = passphrase.trim().trim('"')
        if (cleanSsid.isBlank()) return

        val cm = connectivityManager ?: run {
            _state.value = _state.value.copy(
                statusNote = "ConnectivityManager unavailable for $cleanSsid"
            )
            onBound(null)
            return
        }

        disconnectRemoteHotspot()

        _state.value = _state.value.copy(
            isTransitioning = true,
            activeBand = preferredBand,
            boundRemoteHotspotSsid = cleanSsid,
            boundRemoteTargetIp = targetIp,
            needsHotspotPasswordFromHost = false,
            hotspotPasswordDenialReason = null,
            statusNote = "Joining remote ${preferredBand.label} hotspot $cleanSsid..."
        )

        val notifiedBound = AtomicBoolean(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                // 1. Register WifiNetworkSuggestion so background hotspot join works even when app UI is closed
                runCatching {
                    val suggestionBuilder = android.net.wifi.WifiNetworkSuggestion.Builder()
                        .setSsid(cleanSsid)
                        .setIsAppInteractionRequired(false)
                    if (cleanPass.length >= 8) {
                        suggestionBuilder.setWpa2Passphrase(cleanPass)
                    }
                    val suggestions = listOf(suggestionBuilder.build())
                    wifiManager?.removeNetworkSuggestions(suggestions)
                    wifiManager?.addNetworkSuggestions(suggestions)
                }

                // 2. Also request immediate peer-to-peer network bind via WifiNetworkSpecifier
                // Do not lock setBand(WIFI_BAND_5_GHZ) when matching an exact SSID so 2.4GHz LocalOnlyHotspot fallbacks connect cleanly
                val specifierBuilder = WifiNetworkSpecifier.Builder()
                    .setSsid(cleanSsid)
                if (cleanPass.length >= 8) {
                    specifierBuilder.setWpa2Passphrase(cleanPass)
                }
                val specifier = specifierBuilder.build()

                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier)
                    .build()

                val callback = object : ConnectivityManager.NetworkCallback() {
                    private fun cancelJoinTimeout() {
                        pendingJoinTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                        pendingJoinTimeoutRunnable = null
                    }

                    private fun resolveGatewayIp(linkProps: android.net.LinkProperties?): String? {
                        val dhcpServer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            runCatching { linkProps?.dhcpServerAddress?.hostAddress }.getOrNull()
                        } else {
                            null
                        }
                        if (!dhcpServer.isNullOrBlank() && dhcpServer != "0.0.0.0" && !dhcpServer.contains(':')) {
                            return dhcpServer
                        }
                        return linkProps?.routes
                            ?.mapNotNull { it.gateway?.hostAddress }
                            ?.firstOrNull { it.isNotBlank() && it != "0.0.0.0" && !it.contains(':') }
                    }

                    override fun onAvailable(network: Network) {
                        cancelJoinTimeout()
                        _activeHotspotNetwork.value = network
                        val linkProps = runCatching { cm.getLinkProperties(network) }.getOrNull()
                        val gatewayIp = resolveGatewayIp(linkProps)
                        val resolvedTarget = gatewayIp
                            ?: targetIp?.takeIf { it.isNotBlank() }
                            ?: "192.168.43.1"

                        _state.value = _state.value.copy(
                            isTransitioning = false,
                            isClientBoundToRemoteHotspot = true,
                            activeBand = preferredBand,
                            boundRemoteHotspotSsid = cleanSsid,
                            boundRemoteTargetIp = resolvedTarget,
                            needsHotspotPasswordFromHost = false,
                            hotspotPasswordDenialReason = null,
                            statusNote = "Connected & bound to ${preferredBand.label} hotspot $cleanSsid ($resolvedTarget)"
                        )
                        if (gatewayIp != null || notifiedBound.compareAndSet(false, true)) {
                            notifiedBound.set(true)
                            onBound(resolvedTarget)
                        }
                    }

                    override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                        val gatewayIp = resolveGatewayIp(linkProperties) ?: return
                        if (gatewayIp != _state.value.boundRemoteTargetIp) {
                            _state.value = _state.value.copy(
                                isTransitioning = false,
                                boundRemoteTargetIp = gatewayIp,
                                statusNote = "Connected & bound to ${preferredBand.label} hotspot $cleanSsid ($gatewayIp)"
                            )
                            onBound(gatewayIp)
                        }
                    }

                    override fun onUnavailable() {
                        cancelJoinTimeout()
                        if (activeClientNetworkCallback === this) {
                            runCatching { cm.unregisterNetworkCallback(this) }
                            activeClientNetworkCallback = null
                        }
                        _activeHotspotNetwork.value = null
                        _state.value = _state.value.copy(
                            isTransitioning = false,
                            isClientBoundToRemoteHotspot = false,
                            statusNote = "Hotspot $cleanSsid unavailable or declined"
                        )
                        com.omni.bridge.diagnostics.BugReportRecorder.record(
                            level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                            category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                            feature = "HotspotWakeController.join",
                            summary = "Remote hotspot unavailable or user declined specifier prompt",
                            detail = "band=${preferredBand.label}"
                        )
                        notifiedBound.set(true)
                        onBound(null)
                    }

                    override fun onLost(network: Network) {
                        cancelJoinTimeout()
                        if (activeClientNetworkCallback === this) {
                            runCatching { cm.unregisterNetworkCallback(this) }
                            activeClientNetworkCallback = null
                        }
                        if (_activeHotspotNetwork.value == network) {
                            _activeHotspotNetwork.value = null
                        }
                        _state.value = _state.value.copy(
                            isTransitioning = false,
                            isClientBoundToRemoteHotspot = false,
                            statusNote = "Disconnected from hotspot $cleanSsid"
                        )
                        com.omni.bridge.diagnostics.BugReportRecorder.record(
                            level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                            category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                            feature = "HotspotWakeController.join",
                            summary = "Bound remote hotspot network lost"
                        )
                    }
                }

                val timeoutRunnable = Runnable {
                    if (activeClientNetworkCallback === callback && _activeHotspotNetwork.value == null) {
                        runCatching { cm.unregisterNetworkCallback(callback) }
                        activeClientNetworkCallback = null
                        _activeHotspotNetwork.value = null
                        _state.value = _state.value.copy(
                            isTransitioning = false,
                            isClientBoundToRemoteHotspot = false,
                            statusNote = "Timed out joining hotspot $cleanSsid after ${JOIN_TIMEOUT_MS / 1000}s"
                        )
                        com.omni.bridge.diagnostics.BugReportRecorder.record(
                            level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                            category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                            feature = "HotspotWakeController.join",
                            summary = "Timed out joining remote hotspot",
                            detail = "timeoutMs=$JOIN_TIMEOUT_MS band=${preferredBand.label}"
                        )
                        if (notifiedBound.compareAndSet(false, true)) {
                            onBound(null)
                        }
                    }
                }
                pendingJoinTimeoutRunnable = timeoutRunnable
                mainHandler.postDelayed(timeoutRunnable, JOIN_TIMEOUT_MS)

                activeClientNetworkCallback = callback
                cm.requestNetwork(request, callback, JOIN_TIMEOUT_MS.toInt())
            }.onFailure { e ->
                pendingJoinTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingJoinTimeoutRunnable = null
                Log.w(TAG, "joinRemoteHotspot failed for $cleanSsid: ${e.message}")
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.ERROR,
                    category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                    feature = "HotspotWakeController.join",
                    summary = "Failed to request remote hotspot network",
                    detail = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
                )
                _state.value = _state.value.copy(
                    isTransitioning = false,
                    isClientBoundToRemoteHotspot = false,
                    statusNote = "Failed to join $cleanSsid: ${e.message}"
                )
                if (notifiedBound.compareAndSet(false, true)) {
                    onBound(null)
                }
            }
        } else {
            // Android 8.0 - 9.0 (API 26-28) Legacy WifiConfiguration
            runCatching {
                val wm = wifiManager
                if (wm != null) {
                    @Suppress("DEPRECATION")
                    val config = android.net.wifi.WifiConfiguration().apply {
                        SSID = "\"$cleanSsid\""
                        preSharedKey = "\"$cleanPass\""
                    }
                    @Suppress("DEPRECATION")
                    val netId = wm.addNetwork(config)
                    if (netId != -1) {
                        @Suppress("DEPRECATION")
                        wm.disconnect()
                        @Suppress("DEPRECATION")
                        wm.enableNetwork(netId, true)
                        @Suppress("DEPRECATION")
                        wm.reconnect()
                        val resolvedTarget = targetIp?.takeIf { it.isNotBlank() } ?: "192.168.43.1"
                        _state.value = _state.value.copy(
                            isClientBoundToRemoteHotspot = true,
                            activeBand = preferredBand,
                            boundRemoteHotspotSsid = cleanSsid,
                            boundRemoteTargetIp = resolvedTarget,
                            needsHotspotPasswordFromHost = false,
                            hotspotPasswordDenialReason = null,
                            statusNote = "Connected to hotspot $cleanSsid ($resolvedTarget)"
                        )
                        notifiedBound.set(true)
                        onBound(resolvedTarget)
                    } else {
                        _state.value = _state.value.copy(
                            isClientBoundToRemoteHotspot = false,
                            statusNote = "Failed to add Wi-Fi configuration for $cleanSsid"
                        )
                        if (notifiedBound.compareAndSet(false, true)) {
                            onBound(null)
                        }
                    }
                } else {
                    if (notifiedBound.compareAndSet(false, true)) {
                        onBound(null)
                    }
                }
            }.onFailure { e ->
                Log.w(TAG, "joinRemoteHotspot legacy failed for $cleanSsid: ${e.message}")
                _state.value = _state.value.copy(
                    isClientBoundToRemoteHotspot = false,
                    statusNote = "Legacy join failed for $cleanSsid: ${e.message}"
                )
                if (notifiedBound.compareAndSet(false, true)) {
                    onBound(null)
                }
            }
        }
    }

    fun disconnectRemoteHotspot() {
        pendingJoinTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingJoinTimeoutRunnable = null
        val cm = connectivityManager
        activeClientNetworkCallback?.let { cb ->
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        activeClientNetworkCallback = null
        _activeHotspotNetwork.value = null
        if (_state.value.isClientBoundToRemoteHotspot || _state.value.needsHotspotPasswordFromHost || _state.value.isTransitioning) {
            _state.value = _state.value.copy(
                isTransitioning = false,
                isClientBoundToRemoteHotspot = false,
                boundRemoteHotspotSsid = null,
                boundRemoteTargetIp = null,
                needsHotspotPasswordFromHost = false,
                pendingRemoteHotspotSsid = null,
                pendingRemoteHotspotIp = null,
                hotspotPasswordDenialReason = null,
                statusNote = "Standby"
            )
        }
    }

    fun stopLocalHotspot() {
        runCatching { reservation?.close() }
        reservation = null
        _state.value = _state.value.copy(
            isActive = false,
            isTransitioning = false,
            isSystemTetheredHotspot = false,
            ssid = null,
            passphrase = null,
            statusNote = "Standby"
        )
    }

    companion object {
        private const val TAG = "HotspotWakeController"
        const val JOIN_TIMEOUT_MS = 15_000L
    }
}
