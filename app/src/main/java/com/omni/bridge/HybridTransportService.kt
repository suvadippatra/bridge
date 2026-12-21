package com.omni.bridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.omni.bridge.data.buildBridgeServiceNotificationText
import com.omni.bridge.network.CompanionInternetVpnService
import com.omni.bridge.service.AudioCaptureForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Persistent ForegroundService hosting [TransportRouter] for simultaneous Hub -> Secondary
 * multi-transport connectivity (LAN/Hotspot TCP, Wi-Fi Direct P2P, Bluetooth RFCOMM)
 * and posting background Studio Open-Group Audio / Video notifications when the app UI is closed.
 *
 * Battery-Efficiency & Android 14+ Hardening:
 * - Only acquires CPU [PowerManager.PARTIAL_WAKE_LOCK] and [WifiManager.WIFI_MODE_FULL_LOW_LATENCY]
 *   when audio/video streaming or file transfers are actively running (`updateDynamicPowerLocks`),
 *   releasing them immediately on standby so idle battery drain is near zero.
 * - Uses `.distinctUntilChanged()` on notification updates so `NotificationManager.notify()` is never
 *   spammed every 5 seconds during background heartbeats.
 * - Uses safe `MEDIA_PLAYBACK | CONNECTED_DEVICE` foreground service types so Android 14/15 never
 *   throws `SecurityException` on startup.
 */
class HybridTransportService : Service() {

    private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        AppErrorReporter.reportException(
            category = AppErrorCategory.SYSTEM,
            userTitle = "Transport Service Recovered",
            throwable = throwable
        )
    }

    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + serviceExceptionHandler
    )
    private val binder = LocalBinder()

    lateinit var router: TransportRouter
        private set

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var notificationUpdateJob: Job? = null
    private var studioNotificationJob: Job? = null
    private var pairingNotificationJob: Job? = null
    private var powerLockMonitorJob: Job? = null
    private var wakeLockRenewalJob: Job? = null
    private var lastNotifiedVideoGroupId: String? = null

    inner class LocalBinder : Binder() {
        fun getService(): HybridTransportService = this@HybridTransportService
        fun getRouter(): TransportRouter = router
    }

    override fun onCreate() {
        super.onCreate()
        router = TransportRouter(applicationContext)
        activeRouter = router
        _isServiceRunning.value = false
        ensureNotificationChannel()
    }

    private var isInForeground = false
    private var lastForegroundServiceTypeMask = 0
    @Volatile
    private var isShuttingDown = false

    private fun ensureRouterStarted(intent: Intent?) {
        if (!router.health.value.isStarted) {
            val defaultHub = router.settingsStore.resolveIsHubRole()
            val hubMode = if (intent?.hasExtra(EXTRA_HUB_MODE) == true) {
                intent.getBooleanExtra(EXTRA_HUB_MODE, defaultHub)
            } else {
                defaultHub
            }
            val backpackMode = intent?.getBooleanExtra(EXTRA_BACKPACK_MODE, false) ?: false
            router.start(hubMode = hubMode, backpackMode = backpackMode)
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "HybridTransportService",
                summary = "Transport service started",
                detail = "role=${if (hubMode) "HUB" else "SECONDARY"} backpack=$backpackMode"
            )
            _isServiceRunning.value = true
            observeRouterForNotification()
            observeStudioGroupForBackgroundNotifications()
            observeIncomingPairingForBackgroundNotification()
            observeActiveWorkForPowerLocks()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // START_STICKY system restart: enter low-power standby cleanly without acquiring CPU or Wi-Fi locks.
            ensureRouterStarted(null)
            if (!isInForeground) {
                startForegroundWithType(buildNotification(title = "Bridge · Ready", statusText = "Standby"))
                isInForeground = true
            }
            return START_STICKY
        }

        val action = intent.action
        if (action != ACTION_STOP && action != ACTION_SHUTDOWN_APP) {
            if (!isInForeground) {
                startForegroundWithType(buildNotification(title = "Bridge", statusText = "Standby"))
                isInForeground = true
            }
            ensureRouterStarted(intent)
        }

        when (action) {
            ACTION_STOP -> {
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                    category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                    feature = "HybridTransportService",
                    summary = "Transport service stopped by user"
                )
                stopTransportEngine()
                if (isInForeground) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    isInForeground = false
                }
                getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_SHUTDOWN_APP -> {
                performCompleteAppShutdown()
                return START_NOT_STICKY
            }

            ACTION_LEAVE_STUDIO_GROUP -> {
                router.audioEngine.leaveOrCloseBroadcastGroup()
                router.audioEngine.stopReceiverPipeline()
                getSystemService(NotificationManager::class.java)?.cancel(STUDIO_MEDIA_NOTIFICATION_ID)
                return START_STICKY
            }

            ACTION_MUTE_STUDIO_GROUP -> {
                val isCurrentlyMuted = router.audioEngine.state.value.mutedGroupMemberIds.contains(router.localDeviceId)
                router.audioEngine.setGroupMemberMuted(router.localDeviceId, !isCurrentlyMuted)
                return START_STICKY
            }

            ACTION_TOGGLE_STUDIO_PLAYBACK -> {
                val audio = router.audioEngine.state.value
                if (audio.isPlayingLocalMedia || audio.isStreamingRemoteFile) {
                    val nextAction = if (audio.isPlayingLocalMedia) MediaSyncAction.PAUSE else MediaSyncAction.PLAY
                    router.audioEngine.dispatchMediaSyncCommand(nextAction)
                } else {
                    val isCurrentlyMuted = audio.mutedGroupMemberIds.contains(router.localDeviceId)
                    router.audioEngine.setGroupMemberMuted(router.localDeviceId, !isCurrentlyMuted)
                }
                return START_STICKY
            }

            ACTION_SYNC_STUDIO_CLOCKS -> {
                serviceScope.launch(Dispatchers.IO) {
                    safeRunLogged("SyncStudioClocks", category = AppErrorCategory.AUDIO_STREAM) {
                        router.audioEngine.syncClocksWithPeers()
                    }
                }
                return START_STICKY
            }

            ACTION_DISMISS_VIDEO_ALERT -> {
                router.audioEngine.respondToStudioGroupInvite(accept = false)
                getSystemService(NotificationManager::class.java)?.cancel(STUDIO_VIDEO_NOTIFICATION_ID)
                return START_STICKY
            }

            ACTION_REQUEST_HIGH_BANDWIDTH -> {
                router.requestHighBandwidthLink()
                return START_STICKY
            }

            ACTION_ACCEPT_INCOMING_PAIRING -> {
                router.acceptIncomingPairing()
                getSystemService(NotificationManager::class.java)?.cancel(PAIRING_ALERT_NOTIFICATION_ID)
                return START_STICKY
            }

            ACTION_DECLINE_INCOMING_PAIRING -> {
                router.declineIncomingPairing()
                getSystemService(NotificationManager::class.java)?.cancel(PAIRING_ALERT_NOTIFICATION_ID)
                return START_STICKY
            }

            ACTION_REMOTE_CALL_ANSWER -> {
                router.telecomBridge.sendCallActionToHost(CallActionType.ANSWER)
                return START_STICKY
            }

            ACTION_REMOTE_CALL_DECLINE -> {
                router.telecomBridge.sendCallActionToHost(CallActionType.REJECT)
                getSystemService(NotificationManager::class.java)?.cancel(8811)
                return START_STICKY
            }

            ACTION_REMOTE_CALL_END -> {
                router.telecomBridge.sendCallActionToHost(CallActionType.HANGUP)
                getSystemService(NotificationManager::class.java)?.cancel(8811)
                return START_STICKY
            }

            ACTION_REMOTE_CALL_MUTE -> {
                val isMuted = router.telecomBridge.state.value.isMuted
                router.telecomBridge.sendCallActionToHost(
                    if (isMuted) CallActionType.UNMUTE else CallActionType.MUTE
                )
                return START_STICKY
            }

            ACTION_REMOTE_CALL_TOGGLE_HOLD -> {
                val isOnHold = router.telecomBridge.state.value.isOnHold
                router.telecomBridge.sendCallActionToHost(
                    if (isOnHold) CallActionType.UNHOLD else CallActionType.HOLD
                )
                return START_STICKY
            }

            ACTION_REMOTE_CALL_TOGGLE_SPEAKER -> {
                val isSpeaker = router.telecomBridge.state.value.isSpeakerphoneOn
                val nextRoute = if (isSpeaker) AudioRouteTarget.EARPIECE else AudioRouteTarget.SPEAKER
                router.telecomBridge.applyCallAudioRoute(nextRoute)
                router.telecomBridge.sendCallActionToHost(
                    cmd = CallActionType.SWITCH_AUDIO_ROUTE,
                    audioRoute = nextRoute
                )
                return START_STICKY
            }

            ACTION_REMOTE_ACTION_GRANT -> {
                val reqId = intent.getStringExtra(EXTRA_REMOTE_ACTION_REQUEST_ID).orEmpty()
                if (reqId.isNotBlank()) {
                    router.remoteActionCoordinator.respondToRequest(reqId, granted = true)
                }
                return START_STICKY
            }

            ACTION_REMOTE_ACTION_DENY -> {
                val reqId = intent.getStringExtra(EXTRA_REMOTE_ACTION_REQUEST_ID).orEmpty()
                if (reqId.isNotBlank()) {
                    router.remoteActionCoordinator.respondToRequest(reqId, granted = false)
                }
                return START_STICKY
            }

            ACTION_REFRESH_NOTIFICATION_THEME -> {
                if (isInForeground) {
                    val liveConnectedPeers = router.peers.value.filter {
                        it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED
                    }
                    val hasActiveWifiPeer = liveConnectedPeers.any {
                        it.activeTransport == TransportType.WIFI_DIRECT ||
                            it.activeTransport == TransportType.HOTSPOT_AP ||
                            it.activeTransport == TransportType.LAN_MDNS
                    }
                    val (title, body) = formatCleanNotificationStatus(
                        peerNames = liveConnectedPeers.map { (it.customAliasName ?: it.deviceName).ifBlank { "Device" } },
                        hasWifiLink = hasActiveWifiPeer,
                        hasBluetoothLink = router.health.value.bluetoothConnectedCount > 0,
                        isBackpackMode = router.health.value.isBackpackMode
                    )
                    runCatching {
                        getSystemService(NotificationManager::class.java)?.notify(
                            NOTIFICATION_ID,
                            buildNotification(title = title, statusText = body)
                        )
                    }
                }
                return START_STICKY
            }

            else -> {
                val defaultHub = router.settingsStore.resolveIsHubRole()
                val hubMode = if (intent.hasExtra(EXTRA_HUB_MODE)) {
                    intent.getBooleanExtra(EXTRA_HUB_MODE, defaultHub)
                } else {
                    defaultHub
                }
                val backpackMode = intent.getBooleanExtra(EXTRA_BACKPACK_MODE, false)
                router.setRole(hubMode)
                router.setBackpackMode(backpackMode)
                val liveConnectedPeers = router.peers.value.filter {
                    it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED
                }
                val hasActiveWifiPeer = liveConnectedPeers.any {
                    it.activeTransport == TransportType.WIFI_DIRECT ||
                        it.activeTransport == TransportType.HOTSPOT_AP ||
                        it.activeTransport == TransportType.LAN_MDNS
                }
                val (title, body) = formatCleanNotificationStatus(
                    peerNames = liveConnectedPeers.map { (it.customAliasName ?: it.deviceName).ifBlank { "Device" } },
                    hasWifiLink = hasActiveWifiPeer,
                    hasBluetoothLink = router.health.value.bluetoothConnectedCount > 0,
                    isBackpackMode = backpackMode
                )
                // Always promote immediately to Foreground Service on Android 8.0+ (Oreo..15) so
                // startForegroundService() never throws ForegroundServiceDidNotStartInTimeException
                // and background Bluetooth/Wi-Fi sockets are never terminated after 60 seconds.
                startForegroundWithType(buildNotification(title = title, statusText = body))
                isInForeground = true
                _isServiceRunning.value = true
                observeRouterForNotification()
                observeStudioGroupForBackgroundNotifications()
                observeIncomingPairingForBackgroundNotification()
                observeActiveWorkForPowerLocks()
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (isShuttingDown) return
        val shouldKeepAlive = router.peers.value.isNotEmpty() ||
            router.health.value.isBackpackMode ||
            (router.settingsStore.backgroundAutoReconnectDefault.value &&
                router.settingsStore.savedPeers.value.isNotEmpty())
        if (shouldKeepAlive) {
            start(
                context = applicationContext,
                hubMode = router.settingsStore.resolveIsHubRole(),
                backpackMode = router.health.value.isBackpackMode
            )
        }
    }

    private fun performCompleteAppShutdown() {
        isShuttingDown = true
        runCatching { stopTransportEngine() }
        runCatching { AudioCaptureForegroundService.stop(applicationContext) }
        runCatching {
            applicationContext.stopService(Intent(applicationContext, CompanionInternetVpnService::class.java))
        }
        if (isInForeground) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            isInForeground = false
        }
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancelAll()
        }
        runCatching {
            sendBroadcast(
                Intent(MainActivity.ACTION_FINISH_FOR_SHUTDOWN).apply {
                    setPackage(packageName)
                }
            )
        }
        stopSelf()
        Thread {
            runCatching { Thread.sleep(220L) }
            Process.killProcess(Process.myPid())
        }.start()
    }

    override fun onBind(intent: Intent?): IBinder {
        if (!router.health.value.isStarted && router.settingsStore.hasCompletedPermissionOnboarding.value) {
            val defaultHub = router.settingsStore.resolveIsHubRole()
            router.start(hubMode = defaultHub, backpackMode = false)
            _isServiceRunning.value = true
            observeRouterForNotification()
            observeStudioGroupForBackgroundNotifications()
            observeIncomingPairingForBackgroundNotification()
            observeActiveWorkForPowerLocks()
        }
        return binder
    }

    override fun onDestroy() {
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
            category = com.omni.bridge.diagnostics.BugReportCategory.SYSTEM,
            feature = "HybridTransportService",
            summary = "Transport service destroyed"
        )
        stopTransportEngine()
        if (activeRouter === router) {
            activeRouter = null
        }
        router.destroy()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun getPeersFlow(): StateFlow<List<PeerDeviceState>> = router.peers

    fun getPacketsFlow(): SharedFlow<ControlPacket> = router.packets

    private fun stopTransportEngine() {
        notificationUpdateJob?.cancel()
        notificationUpdateJob = null
        studioNotificationJob?.cancel()
        studioNotificationJob = null
        pairingNotificationJob?.cancel()
        pairingNotificationJob = null
        powerLockMonitorJob?.cancel()
        powerLockMonitorJob = null
        wakeLockRenewalJob?.cancel()
        wakeLockRenewalJob = null
        _isServiceRunning.value = false
        router.stop()
        releaseAllLocks()
    }

    private data class RichNotificationSnapshot(
        val shouldShowNotification: Boolean,
        val title: String,
        val body: String,
        val subText: String,
        val inboxLines: List<String>,
        val transferPercent: Int?,
        val showWifiBoostAction: Boolean,
        val lockScreenPrivacyPrivate: Boolean,
        val fgsTypeMask: Int
    )

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun observeRouterForNotification() {
        notificationUpdateJob?.cancel()
        notificationUpdateJob = serviceScope.launch {
            val powerAndConfigFlow = combine(
                router.powerTaskGateMonitor.state,
                router.settingsStore.notificationCustomizationConfig
            ) { powerGate, notifConfig -> powerGate to notifConfig }
            combine(
                router.peers,
                router.health,
                router.fileAndStreamServer.state,
                router.audioEngine.state,
                powerAndConfigFlow
            ) { peers, health, fileState, audioState, (powerGate, notifConfig) ->
                val hasSavedAutoReconnect = router.settingsStore.backgroundAutoReconnectDefault.value &&
                    router.settingsStore.savedPeers.value.isNotEmpty()
                val connectedPeers = peers.filter {
                    it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED
                }
                val shouldShowNotification = health.isStarted || connectedPeers.isNotEmpty() || health.isBackpackMode || hasSavedAutoReconnect
                val isTransferring = fileState.isUploading || fileState.isDownloading
                val transferName = if (isTransferring) fileState.transferLabel else null
                // Bucket progress and battery into 5% steps so distinctUntilChanged() never spams NotificationManager
                val transferPct = fileState.transferProgress?.let {
                    (((it * 100f).toInt().coerceIn(0, 100)) / 5) * 5
                }
                val hasActiveWifiPeer = connectedPeers.any {
                    it.activeTransport == TransportType.WIFI_DIRECT ||
                        it.activeTransport == TransportType.HOTSPOT_AP ||
                        it.activeTransport == TransportType.LAN_MDNS
                }
                val primaryPeer = connectedPeers.firstOrNull()
                val primaryBatteryBucket = primaryPeer?.batteryPct?.takeIf { it > 0 }?.let { (it / 5) * 5 }
                val primaryTempInt = primaryPeer?.tempCelsius?.takeIf { it > 0f }?.toInt()
                val (title, fallbackBody) = formatCleanNotificationStatus(
                    peerNames = connectedPeers.map { (it.customAliasName ?: it.deviceName).ifBlank { "Device" } },
                    hasWifiLink = hasActiveWifiPeer,
                    hasBluetoothLink = health.bluetoothConnectedCount > 0,
                    isBackpackMode = health.isBackpackMode,
                    isLowBatterySaver = powerGate.isLowBatteryGated,
                    activeTransferFileName = transferName,
                    activeTransferPercent = transferPct,
                    isSharingAudio = audioState.hasActiveMediaOrStream,
                    primaryBatteryPct = primaryBatteryBucket,
                    primaryTempCelsius = primaryTempInt
                )
                val connectionLabel = when {
                    hasActiveWifiPeer -> "Wi-Fi"
                    health.bluetoothConnectedCount > 0 -> "Bluetooth"
                    connectedPeers.isNotEmpty() -> "Direct Link"
                    else -> null
                }
                val activeFeatures = buildList {
                    if (isTransferring) add("Transfer")
                    if (audioState.hasActiveMediaOrStream) add("Audio")
                    if (router.remoteScreenHost.state.value.isHosting) add("Screen Cast")
                    if (health.isBackpackMode) add("Backpack")
                    if (powerGate.isLowBatteryGated) add("Battery Saver")
                }
                val body = buildBridgeServiceNotificationText(
                    config = notifConfig,
                    deviceName = when {
                        connectedPeers.isEmpty() -> null
                        connectedPeers.size == 1 -> (primaryPeer?.customAliasName ?: primaryPeer?.deviceName)?.ifBlank { "Device" }
                        else -> "${connectedPeers.size} devices"
                    },
                    batteryPercent = primaryBatteryBucket,
                    connectionLabel = connectionLabel,
                    transferSpeedLabel = if (isTransferring && transferPct != null) "$transferPct%" else null,
                    activeFeatures = activeFeatures,
                    fallbackText = fallbackBody
                )
                // Omit per-heartbeat rttMs and bucket battery to 5% so distinctUntilChanged() avoids redundant updates
                val peerLines = connectedPeers.take(4).map { peer ->
                    val name = (peer.customAliasName ?: peer.deviceName).ifBlank { "Device" }
                    val transportLabel = when (peer.activeTransport) {
                        TransportType.WIFI_DIRECT -> "Wi-Fi Direct"
                        TransportType.HOTSPOT_AP -> "5GHz Hotspot"
                        TransportType.LAN_MDNS -> "Wi-Fi LAN"
                        TransportType.BLUETOOTH_RFCOMM -> "Bluetooth"
                        else -> "Direct"
                    }
                    val activeRadios = buildList {
                        if (peer.isWifiConnected) add("Wi-Fi")
                        if (peer.isMobileDataActive) {
                            add(peer.cellularNetworkType.ifBlank { "Cellular" })
                        }
                        if (peer.isBluetoothActive) add("BT")
                    }
                    val radioPart = if (activeRadios.isNotEmpty()) " [${activeRadios.joinToString("+")}]" else ""
                    val battBucket = if (peer.batteryPct > 0) (peer.batteryPct / 5) * 5 else 0
                    val battPart = when {
                        battBucket > 0 && peer.isCharging -> " · ${battBucket}% Charging"
                        battBucket > 0 -> " · ${battBucket}%"
                        else -> ""
                    }
                    val thermalPart = when (peer.thermalStatus) {
                        ThermalStatusLevel.CRITICAL -> " · Overheating ${peer.tempCelsius.toInt()}°C"
                        ThermalStatusLevel.HOT -> " · Hot ${peer.tempCelsius.toInt()}°C"
                        ThermalStatusLevel.WARM -> if (peer.tempCelsius >= 38f) " · Warm ${peer.tempCelsius.toInt()}°C" else ""
                        ThermalStatusLevel.NORMAL -> if (peer.tempCelsius > 0f) " · ${peer.tempCelsius.toInt()}°C" else ""
                    }
                    "• $name — $transportLabel$radioPart$battPart$thermalPart"
                }.toMutableList()
                if (!fileState.webDropUrl.isNullOrBlank()) {
                    peerLines.add("Quick Drop: ${fileState.webDropUrl}")
                }
                val subTextLabel = when {
                    primaryPeer == null -> if (health.isBackpackMode) "Backpack Standby" else "Bluetooth Standby"
                    primaryPeer.activeTransport == TransportType.WIFI_DIRECT -> {
                        val sig = (primaryPeer.wifiSignalPercent / 5) * 5
                        if (sig > 0) "Wi-Fi Direct · ${sig}%" else "Wi-Fi Direct"
                    }
                    primaryPeer.activeTransport == TransportType.HOTSPOT_AP -> {
                        val sig = (primaryPeer.wifiSignalPercent / 5) * 5
                        if (sig > 0) "5GHz Hotspot · ${sig}%" else "5GHz Hotspot"
                    }
                    primaryPeer.activeTransport == TransportType.LAN_MDNS -> {
                        val sig = (primaryPeer.wifiSignalPercent / 5) * 5
                        if (sig > 0) "Wi-Fi LAN · ${sig}%" else "Wi-Fi LAN"
                    }
                    primaryPeer.activeTransport == TransportType.BLUETOOTH_RFCOMM -> {
                        val sig = (primaryPeer.btSignalPercent / 5) * 5
                        if (sig > 0) "Bluetooth · ${sig}%" else "Bluetooth Standby"
                    }
                    else -> "Direct Link"
                }
                RichNotificationSnapshot(
                    shouldShowNotification = shouldShowNotification,
                    title = title,
                    body = body,
                    subText = subTextLabel,
                    inboxLines = peerLines,
                    transferPercent = if (isTransferring) transferPct else null,
                    showWifiBoostAction = connectedPeers.isNotEmpty() && !hasActiveWifiPeer && health.bluetoothConnectedCount > 0,
                    lockScreenPrivacyPrivate = notifConfig.lockScreenPrivacyPrivate,
                    fgsTypeMask = computeForegroundServiceTypeMask(audioState.hasActiveMediaOrStream)
                )
            }
                .distinctUntilChanged()
                .debounce(750L)
                .collect { snap ->
                    val mgr = getSystemService(NotificationManager::class.java)
                    if (snap.shouldShowNotification) {
                        val notification = buildNotification(
                            title = snap.title,
                            statusText = snap.body,
                            subText = snap.subText,
                            inboxLines = snap.inboxLines,
                            transferPercent = snap.transferPercent,
                            showWifiBoostAction = snap.showWifiBoostAction,
                            lockScreenPrivacyPrivate = snap.lockScreenPrivacyPrivate
                        )
                        if (!isInForeground || snap.fgsTypeMask != lastForegroundServiceTypeMask) {
                            startForegroundWithType(notification)
                            isInForeground = true
                        } else {
                            mgr?.notify(NOTIFICATION_ID, notification)
                        }
                    } else {
                        if (isInForeground) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            isInForeground = false
                            lastForegroundServiceTypeMask = 0
                        }
                        mgr?.cancel(NOTIFICATION_ID)
                    }
                }
        }
    }

    /**
     * Optimizes 6hr+ Backpack Mode battery life while keeping long sessions resilient:
     * - Holds [WifiManager.WIFI_MODE_FULL_LOW_LATENCY] ONLY while audio/video streaming, live
     *   remote screen, or heavy file transfers are actively running (so idle standby uses DTIM sleep).
     * - Holds [PowerManager.PARTIAL_WAKE_LOCK] ONLY during active streams/transfers, active remote
     *   screen, active cellular calls, or short auto-heal attempts (releasing CPU wake lock during
     *   idle standby so the SoC enters deep sleep between Bluetooth RFCOMM wakes).
     */
    private fun observeActiveWorkForPowerLocks() {
        powerLockMonitorJob?.cancel()
        powerLockMonitorJob = serviceScope.launch {
            val streamAndScreenFlow = combine(
                router.audioEngine.state,
                router.remoteScreenHost.state,
                router.nativeRemoteViewer.state
            ) { audio, host, viewer ->
                audio.hasActiveMediaOrStream to (host.isHosting || viewer.isConnected)
            }
            combine(
                streamAndScreenFlow,
                router.fileAndStreamServer.state,
                router.health,
                router.telecomBridge.state,
                router.peers
            ) { (hasActiveAudio, hasActiveRemoteScreen), files, health, callState, _ ->
                val hasActiveTransfer = files.activeTransfers.isNotEmpty()
                val hasActiveCall = callState.activeCall != null &&
                    callState.activeCall.state != CallSyncState.IDLE &&
                    callState.activeCall.state != CallSyncState.DISCONNECTED
                val needsLowLatencyWifi = (hasActiveAudio ||
                    hasActiveTransfer ||
                    hasActiveRemoteScreen) &&
                    !router.idlePowerController.powerState.value.isWifiRadioThrottled
                val needsCpuWakeLock = hasActiveAudio ||
                    hasActiveTransfer ||
                    hasActiveRemoteScreen ||
                    hasActiveCall ||
                    health.isAutoHealing
                needsCpuWakeLock to needsLowLatencyWifi
            }
                .distinctUntilChanged()
                .collect { (needsCpuWakeLock, needsLowLatencyWifi) ->
                    if (needsCpuWakeLock) {
                        startCpuWakeLockWithRenewal()
                    } else {
                        stopCpuWakeLock()
                    }
                    if (needsLowLatencyWifi) {
                        acquireWifiLock()
                    } else {
                        releaseWifiLock()
                    }
                }
        }
    }

    /**
     * Posts background playback controls (`Mute` / `Leave`) when an Open audio group auto-plays
     * in the background, and posts a high-priority `"Tap to open & watch"` alert when an Open
     * video group invite arrives while the user is not watching.
     */
    private data class StudioNotifSnapshot(
        val isGroupActive: Boolean,
        val groupLabel: String,
        val mediaTitle: String?,
        val speakerCount: Int,
        val isPlaying: Boolean,
        val videoInviteGroupId: String?,
        val videoInviteGroupName: String,
        val videoInviteHostName: String,
        val videoInviteTitle: String
    )

    private fun observeStudioGroupForBackgroundNotifications() {
        studioNotificationJob?.cancel()
        studioNotificationJob = serviceScope.launch {
            var lastPostedStudioActive = false
            router.audioEngine.state
                .map { audio ->
                    val isGroupActive = (audio.isReceiving || audio.isCapturing || audio.isPlayingLocalMedia || audio.isStreamingRemoteFile) &&
                        !audio.activeGroupId.isNullOrBlank()
                    val isMuted = audio.mutedGroupMemberIds.contains(router.localDeviceId)
                    val invite = audio.incomingGroupInvite?.takeIf {
                        !it.isGroupClosed && it.streamType == StudioStreamType.LOCAL_VIDEO
                    }
                    StudioNotifSnapshot(
                        isGroupActive = isGroupActive,
                        groupLabel = audio.groupName.ifBlank { "Studio Audio Group" },
                        mediaTitle = audio.currentMediaTitle,
                        speakerCount = maxOf(1, audio.joinedGroupMemberIds.size),
                        isPlaying = audio.isPlayingLocalMedia || (audio.isReceiving && !isMuted) || audio.isCapturing,
                        videoInviteGroupId = invite?.groupId,
                        videoInviteGroupName = invite?.groupName?.ifBlank { "Studio Video" }.orEmpty(),
                        videoInviteHostName = invite?.hostName.orEmpty(),
                        videoInviteTitle = invite?.mediaTitle ?: "Synchronized Video Stream"
                    )
                }
                .distinctUntilChanged()
                .collect { snap ->
                    val mgr = getSystemService(NotificationManager::class.java) ?: return@collect

                    // 1. Open Audio Group Notification (Broadcast or Receiver)
                    if (snap.isGroupActive) {
                        lastPostedStudioActive = true
                        mgr.notify(
                            STUDIO_MEDIA_NOTIFICATION_ID,
                            buildStudioAudioNotification(
                                groupName = snap.groupLabel,
                                mediaTitle = snap.mediaTitle,
                                speakerCount = snap.speakerCount,
                                isPlaying = snap.isPlaying
                            )
                        )
                    } else if (lastPostedStudioActive) {
                        lastPostedStudioActive = false
                        mgr.cancel(STUDIO_MEDIA_NOTIFICATION_ID)
                    }

                    // 2. Incoming Video Stream Notification ("Tap to open & watch")
                    if (snap.videoInviteGroupId != null && snap.videoInviteGroupId != lastNotifiedVideoGroupId) {
                        lastNotifiedVideoGroupId = snap.videoInviteGroupId
                        mgr.notify(
                            STUDIO_VIDEO_NOTIFICATION_ID,
                            buildIncomingVideoNotification(
                                groupName = snap.videoInviteGroupName,
                                hostName = snap.videoInviteHostName,
                                videoTitle = snap.videoInviteTitle
                            )
                        )
                    } else if (snap.videoInviteGroupId == null && lastNotifiedVideoGroupId != null) {
                        lastNotifiedVideoGroupId = null
                        mgr.cancel(STUDIO_VIDEO_NOTIFICATION_ID)
                    }
                }
        }
    }

    private fun buildStudioAudioNotification(
        groupName: String,
        mediaTitle: String?,
        speakerCount: Int,
        isPlaying: Boolean
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val playPauseIntent = Intent(this, HybridTransportService::class.java).apply {
            action = ACTION_TOGGLE_STUDIO_PLAYBACK
        }
        val playPausePi = PendingIntent.getService(
            this,
            11,
            playPauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val syncClocksIntent = Intent(this, HybridTransportService::class.java).apply {
            action = ACTION_SYNC_STUDIO_CLOCKS
        }
        val syncClocksPi = PendingIntent.getService(
            this,
            13,
            syncClocksIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val leaveIntent = Intent(this, HybridTransportService::class.java).apply {
            action = ACTION_LEAVE_STUDIO_GROUP
        }
        val leavePi = PendingIntent.getService(
            this,
            12,
            leaveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val speakerText = if (speakerCount == 1) "1 speaker" else "$speakerCount speakers"
        val collapsedText = mediaTitle?.takeIf { it.isNotBlank() }?.let { "$it · $speakerText" }
            ?: "$speakerText · In sync"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(this))
            .setContentTitle(groupName)
            .setContentText(collapsedText)
            .setSubText("Studio Audio Group")
            .setContentIntent(contentPi)
            .setOngoing(true)
            .addAction(R.drawable.ic_notification_bridge, if (isPlaying) "Pause" else "Play", playPausePi)
            .addAction(R.drawable.ic_notification_bridge, "Sync Clocks", syncClocksPi)
            .addAction(R.drawable.ic_notification_bridge, "Stop", leavePi)
            .build()
    }

    private fun observeIncomingPairingForBackgroundNotification() {
        pairingNotificationJob?.cancel()
        pairingNotificationJob = serviceScope.launch {
            router.health
                .map { it.pendingPairingSession }
                .distinctUntilChanged()
                .collect { session ->
                    val mgr = getSystemService(NotificationManager::class.java) ?: return@collect
                    if (session != null && session.isIncoming) {
                        mgr.notify(
                            PAIRING_ALERT_NOTIFICATION_ID,
                            buildIncomingPairingNotification(session)
                        )
                    } else {
                        mgr.cancel(PAIRING_ALERT_NOTIFICATION_ID)
                    }
                }
        }
    }

    private fun buildIncomingPairingNotification(session: PendingPairingSession): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            30,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val acceptIntent = Intent(this, HybridTransportService::class.java).apply {
            action = ACTION_ACCEPT_INCOMING_PAIRING
        }
        val acceptPi = PendingIntent.getService(
            this,
            31,
            acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val declineIntent = Intent(this, HybridTransportService::class.java).apply {
            action = ACTION_DECLINE_INCOMING_PAIRING
        }
        val declinePi = PendingIntent.getService(
            this,
            32,
            declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val formattedCode = PacketCodec.formatSixDigitCode(session.verificationCode)
        return NotificationCompat.Builder(this, MEDIA_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(this))
            .setContentTitle("Pair with ${session.peerDeviceName}")
            .setContentText("PIN: $formattedCode · ${session.peerRole.label}")
            .setSubText("Device Pairing")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .addAction(R.drawable.ic_notification_bridge, "Accept", acceptPi)
            .addAction(R.drawable.ic_notification_bridge, "Decline", declinePi)
            .build()
    }

    private fun buildIncomingVideoNotification(
        groupName: String,
        hostName: String,
        videoTitle: String
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_STUDIO_VIDEO, true)
        }
        val contentPi = PendingIntent.getActivity(
            this,
            20,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val dismissIntent = Intent(this, HybridTransportService::class.java).apply {
            action = ACTION_DISMISS_VIDEO_ALERT
        }
        val dismissPi = PendingIntent.getService(
            this,
            21,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, MEDIA_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(this))
            .setContentTitle("$hostName · Video Cast")
            .setContentText(videoTitle.ifBlank { groupName })
            .setSubText("Studio Cast")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .addAction(R.drawable.ic_notification_bridge, "Watch", contentPi)
            .addAction(R.drawable.ic_notification_bridge, "Dismiss", dismissPi)
            .build()
    }

    private fun computeForegroundServiceTypeMask(
        isAudioMediaActive: Boolean = router.audioEngine.state.value.hasActiveMediaOrStream
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        val hasBtConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val hasNearbyWifi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            false
        }
        var types = 0
        if (hasBtConnect || hasNearbyWifi) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        if (isAudioMediaActive) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        }
        return types
    }

    private fun startForegroundWithType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val types = computeForegroundServiceTypeMask()
            val primaryStarted = safeRunLogged("StartForegroundTyped", category = AppErrorCategory.SYSTEM) {
                startForeground(NOTIFICATION_ID, notification, types)
                lastForegroundServiceTypeMask = types
                true
            } ?: false
            if (!primaryStarted) {
                val fallbackType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                val fallbackStarted = safeRunLogged("StartForegroundDataSyncFallback", category = AppErrorCategory.SYSTEM) {
                    startForeground(NOTIFICATION_ID, notification, fallbackType)
                    lastForegroundServiceTypeMask = fallbackType
                    true
                } ?: false
                if (!fallbackStarted) {
                    safeRunLogged("StartForegroundLegacyFallback", category = AppErrorCategory.SYSTEM, reportToBus = true) {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startCpuWakeLockWithRenewal() {
        acquireCpuWakeLockOnce()
        if (wakeLockRenewalJob?.isActive == true) return
        wakeLockRenewalJob = serviceScope.launch {
            while (isActive) {
                delay(WAKE_LOCK_RENEWAL_INTERVAL_MS)
                if (!isActive) break
                acquireCpuWakeLockOnce()
            }
        }
    }

    private fun acquireCpuWakeLockOnce() {
        safeRunLogged("AcquireCpuWakeLock") {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "Bridge::HybridTransportWakeLock"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            // Refresh 4-hour safety window cleanly every 2 hours so 6hr+ sessions never drop
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun stopCpuWakeLock() {
        wakeLockRenewalJob?.cancel()
        wakeLockRenewalJob = null
        safeRunLogged("ReleaseCpuWakeLock") {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun acquireWifiLock() {
        safeRunLogged("AcquireWifiLock") {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "Bridge::LowLatencyWifiLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseWifiLock() {
        safeRunLogged("ReleaseWifiLock") {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun releaseAllLocks() {
        stopCpuWakeLock()
        releaseWifiLock()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.service_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.service_notification_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)

            val mediaAlertChannel = NotificationChannel(
                MEDIA_ALERT_CHANNEL_ID,
                "Studio Video & Stream Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when a connected Host starts a video broadcast"
            }
            nm.createNotificationChannel(mediaAlertChannel)
        }
    }

    private fun buildNotification(
        title: String,
        statusText: String,
        subText: String = "Bluetooth Standby",
        inboxLines: List<String> = emptyList(),
        transferPercent: Int? = null,
        showWifiBoostAction: Boolean = false,
        lockScreenPrivacyPrivate: Boolean = router.settingsStore.notificationCustomizationConfig.value.lockScreenPrivacyPrivate
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val boostIntent = Intent(this, HybridTransportService::class.java).apply {
            action = ACTION_REQUEST_HIGH_BANDWIDTH
        }
        val boostPendingIntent = PendingIntent.getService(
            this,
            1,
            boostIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val shutDownIntent = Intent(this, HybridTransportService::class.java).apply {
            action = ACTION_SHUTDOWN_APP
        }
        val shutDownPendingIntent = PendingIntent.getService(
            this,
            4,
            shutDownIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val quickShareIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_QUICK_SHARE, true)
        }
        val quickSharePendingIntent = PendingIntent.getActivity(
            this,
            3,
            quickShareIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(statusText)
            .setSubText(subText)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(this))
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setVisibility(
                if (lockScreenPrivacyPrivate) {
                    NotificationCompat.VISIBILITY_PRIVATE
                } else {
                    NotificationCompat.VISIBILITY_PUBLIC
                }
            )

        val actions = buildList {
            if (showWifiBoostAction) {
                add(NotificationCompat.Action(R.drawable.ic_notification_bridge, "Switch to Wi-Fi", boostPendingIntent))
            }
            add(NotificationCompat.Action(R.drawable.ic_notification_bridge, "Quick Share", quickSharePendingIntent))
            add(NotificationCompat.Action(R.drawable.ic_notification_bridge, "Shut Down", shutDownPendingIntent))
        }.take(MAX_NOTIFICATION_ACTIONS)
        actions.forEach { builder.addAction(it) }

        if (transferPercent != null) {
            builder.setProgress(100, transferPercent.coerceIn(0, 100), false)
        }
        if (inboxLines.isNotEmpty()) {
            val inbox = NotificationCompat.InboxStyle().setBigContentTitle(title)
            inboxLines.forEach { line -> inbox.addLine(line) }
            builder.setStyle(inbox)
        }
        return builder.build()
    }

    companion object {
        private const val TAG = "HybridTransportService"
        private const val MAX_NOTIFICATION_ACTIONS = 3
        const val CHANNEL_ID = "bridge_hybrid_transport_channel"
        const val MEDIA_ALERT_CHANNEL_ID = "bridge_studio_media_alert_channel"
        const val NOTIFICATION_ID = 1003
        const val STUDIO_MEDIA_NOTIFICATION_ID = 1004
        const val STUDIO_VIDEO_NOTIFICATION_ID = 1005
        const val PAIRING_ALERT_NOTIFICATION_ID = 1006
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        private const val WAKE_LOCK_RENEWAL_INTERVAL_MS = 2 * 60 * 60 * 1000L

        const val ACTION_START = "com.omni.bridge.action.START_HYBRID_TRANSPORT"
        const val ACTION_STOP = "com.omni.bridge.action.STOP_HYBRID_TRANSPORT"
        const val ACTION_SHUTDOWN_APP = "com.omni.bridge.action.SHUTDOWN_APP"
        const val ACTION_LEAVE_STUDIO_GROUP = "com.omni.bridge.action.LEAVE_STUDIO_GROUP"
        const val ACTION_MUTE_STUDIO_GROUP = "com.omni.bridge.action.MUTE_STUDIO_GROUP"
        const val ACTION_TOGGLE_STUDIO_PLAYBACK = "com.omni.bridge.action.TOGGLE_STUDIO_PLAYBACK"
        const val ACTION_SYNC_STUDIO_CLOCKS = "com.omni.bridge.action.SYNC_STUDIO_CLOCKS"
        const val ACTION_DISMISS_VIDEO_ALERT = "com.omni.bridge.action.DISMISS_VIDEO_ALERT"
        const val ACTION_REQUEST_HIGH_BANDWIDTH = "com.omni.bridge.action.REQUEST_HIGH_BANDWIDTH"
        const val ACTION_ACCEPT_INCOMING_PAIRING = "com.omni.bridge.action.ACCEPT_INCOMING_PAIRING"
        const val ACTION_DECLINE_INCOMING_PAIRING = "com.omni.bridge.action.DECLINE_INCOMING_PAIRING"
        const val ACTION_REMOTE_CALL_ANSWER = "com.omni.bridge.action.REMOTE_CALL_ANSWER"
        const val ACTION_REMOTE_CALL_DECLINE = "com.omni.bridge.action.REMOTE_CALL_DECLINE"
        const val ACTION_REMOTE_CALL_END = "com.omni.bridge.action.REMOTE_CALL_END"
        const val ACTION_REMOTE_CALL_MUTE = "com.omni.bridge.action.REMOTE_CALL_MUTE"
        const val ACTION_REMOTE_CALL_TOGGLE_HOLD = "com.omni.bridge.action.REMOTE_CALL_TOGGLE_HOLD"
        const val ACTION_REMOTE_CALL_TOGGLE_SPEAKER = "com.omni.bridge.action.REMOTE_CALL_TOGGLE_SPEAKER"
        const val ACTION_REMOTE_ACTION_GRANT = "com.omni.bridge.action.REMOTE_ACTION_GRANT"
        const val ACTION_REMOTE_ACTION_DENY = "com.omni.bridge.action.REMOTE_ACTION_DENY"
        const val EXTRA_REMOTE_ACTION_REQUEST_ID = "extra_remote_action_request_id"
        const val ACTION_REFRESH_NOTIFICATION_THEME = "com.omni.bridge.action.REFRESH_NOTIFICATION_THEME"
        const val EXTRA_CALL_ID = "extra_remote_call_id"

        const val EXTRA_HUB_MODE = "extra_hub_mode"
        const val EXTRA_BACKPACK_MODE = "extra_backpack_mode"

        @Volatile
        var activeRouter: TransportRouter? = null
            private set

        private val _isServiceRunning = MutableStateFlow(false)
        val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

        fun formatCleanNotificationStatus(
            peerNames: List<String>,
            hasWifiLink: Boolean,
            hasBluetoothLink: Boolean,
            isBackpackMode: Boolean,
            isLowBatterySaver: Boolean = false,
            activeTransferFileName: String? = null,
            activeTransferPercent: Int? = null,
            isSharingAudio: Boolean = false,
            primaryBatteryPct: Int? = null,
            primaryTempCelsius: Int? = null
        ): Pair<String, String> {
            if (peerNames.isEmpty()) {
                val standbyBody = when {
                    isBackpackMode && isLowBatterySaver -> "Backpack Mode · Battery Saver"
                    isBackpackMode -> "Backpack Mode · Waiting for nearby devices"
                    isLowBatterySaver -> "Battery Saver · Waiting for nearby devices"
                    else -> "Waiting for nearby devices"
                }
                return "Bridge · Ready" to standbyBody
            }

            val title = if (peerNames.size == 1) {
                "Connected to ${peerNames.first()}"
            } else {
                "Connected to ${peerNames.size} devices"
            }

            if (!activeTransferFileName.isNullOrBlank()) {
                val pct = (activeTransferPercent ?: 0).coerceIn(0, 100)
                return title to "Sharing $activeTransferFileName ($pct%)"
            }

            val linkLabel = when {
                hasWifiLink -> "Wi-Fi"
                hasBluetoothLink -> "Bluetooth"
                else -> "Direct Link"
            }

            val activityLabel = when {
                isSharingAudio -> "Sharing Audio"
                isBackpackMode -> "Backpack Eco"
                isLowBatterySaver -> "Battery Saver"
                else -> "Active"
            }

            val telemetrySuffix = buildString {
                if (primaryBatteryPct != null && primaryBatteryPct > 0) append(" · ${primaryBatteryPct}%")
                if (primaryTempCelsius != null && primaryTempCelsius > 0) append(" · ${primaryTempCelsius}°C")
            }

            val body = if (peerNames.size == 1) {
                "$linkLabel$telemetrySuffix · $activityLabel"
            } else {
                "${peerNames.take(2).joinToString(", ")} · $activityLabel"
            }
            return title to body
        }

        private inline fun <T> safeRunLogged(
            tag: String,
            category: AppErrorCategory = AppErrorCategory.SYSTEM,
            reportToBus: Boolean = false,
            block: () -> T
        ): T? {
            return try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "$tag failed: ${t.message}", t)
                if (reportToBus) {
                    AppErrorReporter.reportException(
                        category = category,
                        userTitle = "$tag Recovered",
                        throwable = t
                    )
                }
                null
            }
        }

        fun start(context: Context, hubMode: Boolean = true, backpackMode: Boolean = false) {
            val intent = Intent(context, HybridTransportService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_HUB_MODE, hubMode)
                putExtra(EXTRA_BACKPACK_MODE, backpackMode)
            }
            val startedForeground = safeRunLogged("StartForegroundService", category = AppErrorCategory.TRANSPORT) {
                ContextCompat.startForegroundService(context, intent)
                true
            } ?: false
            if (!startedForeground) {
                safeRunLogged("StartServiceFallback", category = AppErrorCategory.TRANSPORT, reportToBus = true) {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, HybridTransportService::class.java).apply {
                action = ACTION_STOP
            }
            safeRunLogged("StopService", category = AppErrorCategory.TRANSPORT) {
                context.startService(intent)
            }
        }

        fun refreshNotificationTheme(context: Context) {
            if (!_isServiceRunning.value) return
            val intent = Intent(context.applicationContext, HybridTransportService::class.java).apply {
                action = ACTION_REFRESH_NOTIFICATION_THEME
            }
            safeRunLogged("RefreshNotificationTheme", category = AppErrorCategory.SYSTEM) {
                context.applicationContext.startService(intent)
            }
        }

        fun shutDownApp(context: Context) {
            val appCtx = context.applicationContext
            if (_isServiceRunning.value || activeRouter != null) {
                val intent = Intent(appCtx, HybridTransportService::class.java).apply {
                    action = ACTION_SHUTDOWN_APP
                }
                val dispatched = safeRunLogged("ShutDownAppService", category = AppErrorCategory.SYSTEM) {
                    appCtx.startService(intent)
                    true
                } ?: false
                if (dispatched) return
            }
            runCatching { AudioCaptureForegroundService.stop(appCtx) }
            runCatching {
                appCtx.stopService(Intent(appCtx, CompanionInternetVpnService::class.java))
            }
            runCatching {
                appCtx.getSystemService(NotificationManager::class.java)?.cancelAll()
            }
            runCatching {
                appCtx.sendBroadcast(
                    Intent(MainActivity.ACTION_FINISH_FOR_SHUTDOWN).apply {
                        setPackage(appCtx.packageName)
                    }
                )
            }
            Thread {
                runCatching { Thread.sleep(220L) }
                Process.killProcess(Process.myPid())
            }.start()
        }
    }
}
