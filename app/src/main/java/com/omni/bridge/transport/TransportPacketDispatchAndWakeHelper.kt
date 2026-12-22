package com.omni.bridge

import android.content.Context
import com.omni.bridge.data.ActivityLogCategory
import com.omni.bridge.transport.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Packet dispatch, wake-on-demand command queue, Express-Lane prioritization, BT audio frame
 * broadcast, notification replay, and remote app catalog/launch helper extracted from [TransportRouter].
 */
internal class TransportPacketDispatchAndWakeHelper(
    private val context: Context,
    private val router: TransportRouter
) {
    private data class QueuedWakeCommand(
        val packet: ControlPacket,
        val targetDeviceId: String?,
        val preferLowPowerBt: Boolean,
        val enqueuedAtMs: Long = System.currentTimeMillis()
    )

    private val pendingWakeCommandQueue = ArrayDeque<QueuedWakeCommand>()
    private val wakeQueueLock = Any()
    private val lastExpressPacketEpochMs = AtomicLong(0L)

    fun pendingWakeCommandCount(): Int = synchronized(wakeQueueLock) { pendingWakeCommandQueue.size }

    fun isExpressPriorityPacket(packet: ControlPacket): Boolean = when (packet) {
        is ControlPacket.CallEventPacket,
        is ControlPacket.CallActionCommand,
        is ControlPacket.MirroredNotificationPacket,
        is ControlPacket.NotificationActionCommand,
        is ControlPacket.NotificationDismissCommand,
        is ControlPacket.SendSmsCommand,
        is ControlPacket.SmsDeliveryUpdatePacket,
        is ControlPacket.ClipboardSyncPacket -> true
        else -> false
    }

    private fun isWakeEligibleCommand(packet: ControlPacket): Boolean = when (packet) {
        is ControlPacket.CallActionCommand,
        is ControlPacket.SendSmsCommand,
        is ControlPacket.DataSyncRequest,
        is ControlPacket.DeltaSyncRequestPacket,
        is ControlPacket.NotificationActionCommand,
        is ControlPacket.NotificationDismissCommand -> true
        is ControlPacket.BtFileListPacket -> packet.listing == null
        is ControlPacket.BtSmallFileTransferPacket -> packet.isDownloadRequest
        else -> false
    }

    fun sendBtAudioFrame(framedPayload: ByteArray, allowedPeerIds: Set<String>? = null): Boolean {
        if (router.activeBtAudioStreams.isEmpty()) return false
        var sentAny = false
        router.activeBtAudioStreams.forEach { (peerKey, pair) ->
            if (allowedPeerIds != null && allowedPeerIds.isNotEmpty() && !allowedPeerIds.contains(peerKey)) return@forEach
            val ok = runCatching {
                synchronized(pair.second) {
                    pair.second.write(framedPayload)
                    pair.second.flush()
                }
                true
            }.getOrDefault(false)
            if (ok) {
                sentAny = true
                router.networkTelemetrySampler.recordTransportBytes(txDeltaBytes = framedPayload.size.toLong())
            } else {
                router.activeBtAudioStreams.remove(peerKey)
            }
        }
        return sentAny
    }

    fun wakeAndReconnectDefaultPeer(preferredPeerId: String? = null): Boolean {
        if (router.isDestroyed) return false
        val savedList = router.settingsStore.savedPeers.value
        if (savedList.isEmpty()) return false
        val targetRecord = preferredPeerId?.takeIf { it.isNotBlank() }?.let { id ->
            savedList.firstOrNull { it.deviceId.equals(id, ignoreCase = true) }
        } ?: router.settingsStore.resolvePrimarySavedPeer() ?: return false

        var wokeAny = false
        if (targetRecord.btMac.isNotBlank() && !router._health.value.isBluetoothPausedOnHotspot) {
            runCatching {
                if (!router.bluetoothTransport.isRunning) router.bluetoothTransport.start()
                router.bluetoothTransport.connectToDevice(targetRecord.btMac)
                wokeAny = true
            }
        }
        val savedIp = targetRecord.lastIp
        if (!savedIp.isNullOrBlank()) {
            runCatching {
                if (!router.lanTransport.isRunning) {
                    router.lanTransport.start(router._health.value.isHubRole, router.settingsStore.topologyMode.value)
                }
                router.ensureFileServerStarted()
                router.lanTransport.connectToHost(
                    host = savedIp,
                    port = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                    expectedPeerId = targetRecord.deviceId
                )
                wokeAny = true
            }
        }
        if (wokeAny && !router.isDestroyed) {
            router.refreshHealthInternal("Waking ${targetRecord.customName ?: targetRecord.deviceId}...")
        }
        return wokeAny
    }

    fun sendHeartbeatPulseNow(preferredPeerId: String? = null): Boolean {
        val pulseSent = sendPacket(
            ControlPacket.HeartbeatPacket(
                state = router.getLocalPeerSnapshot(),
                sentAtEpochMs = System.currentTimeMillis()
            ),
            targetDeviceId = preferredPeerId?.takeIf { it.isNotBlank() }
        )
        val woke = if (!pulseSent) wakeAndReconnectDefaultPeer(preferredPeerId) else false
        if (pulseSent) {
            router.refreshHealthInternal("Heartbeat keep-alive pulse sent")
        }
        return pulseSent || woke
    }

    fun flushPendingWakeCommands(connectedPeerId: String? = null) {
        val now = System.currentTimeMillis()
        val toSend = mutableListOf<QueuedWakeCommand>()
        val remainingCount: Int
        synchronized(wakeQueueLock) {
            val iterator = pendingWakeCommandQueue.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (now - item.enqueuedAtMs > WAKE_COMMAND_TTL_MS) {
                    iterator.remove()
                } else if (connectedPeerId == null || item.targetDeviceId.isNullOrBlank() || item.targetDeviceId == connectedPeerId) {
                    toSend.add(item)
                    iterator.remove()
                }
            }
            remainingCount = pendingWakeCommandQueue.size
        }
        if (toSend.isNotEmpty()) {
            var delivered = 0
            for (cmd in toSend) {
                if (sendPacketDirectInternal(cmd.packet, cmd.targetDeviceId ?: connectedPeerId, cmd.preferLowPowerBt)) {
                    delivered++
                }
            }
            router.activityLogStore.log(
                ActivityLogCategory.HEALS,
                "Queue flushed",
                "Dispatched $delivered/${toSend.size} queued task(s) after wake",
                isError = delivered == 0
            )
        }
        router._health.value = router._health.value.copy(pendingWakeCommandCount = remainingCount)
    }

    fun sendPacketDirectInternal(packet: ControlPacket, targetDeviceId: String? = null, preferLowPowerBt: Boolean = false): Boolean {
        val forceBt = preferLowPowerBt ||
            packet is ControlPacket.HeartbeatBurstPing ||
            packet is ControlPacket.HotspotWakeCommand ||
            packet is ControlPacket.HotspotPasswordRequestPacket ||
            packet is ControlPacket.HotspotPasswordResponsePacket
        val sent = if (forceBt) {
            router.bluetoothTransport.sendPacket(targetDeviceId, packet) || router.lanTransport.sendPacket(targetDeviceId, packet)
        } else {
            router.lanTransport.sendPacket(targetDeviceId, packet) || router.bluetoothTransport.sendPacket(targetDeviceId, packet)
        }
        if (sent) router.txPacketCounter.incrementAndGet()
        return sent
    }

    fun sendPacket(packet: ControlPacket, targetDeviceId: String? = null, preferLowPowerBt: Boolean = false): Boolean {
        if (router.isDestroyed) return false
        if (isExpressPriorityPacket(packet)) {
            lastExpressPacketEpochMs.set(System.currentTimeMillis())
        }
        if (packet !is ControlPacket.HeartbeatPacket && packet !is ControlPacket.HeartbeatBurstPing && packet !is ControlPacket.ClockPingPong) {
            router.idlePowerController.notifyUserActivity()
        }
        val isMainThread = runCatching {
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        }.getOrDefault(false)
        if (isMainThread) {
            if (router.peerMap.isEmpty()) {
                val queued = enqueueWakeCommandIfEligible(packet, targetDeviceId, preferLowPowerBt)
                if (queued) {
                    router.scope.launch(Dispatchers.IO) {
                        if (!router.isDestroyed) runCatching { wakeAndReconnectDefaultPeer(targetDeviceId) }
                    }
                }
                return queued
            }
            router.scope.launch(Dispatchers.IO) {
                if (!router.isDestroyed) {
                    runCatching { sendPacketInternalWithWakeFallback(packet, targetDeviceId, preferLowPowerBt) }
                }
            }
            return true
        }
        return sendPacketInternalWithWakeFallback(packet, targetDeviceId, preferLowPowerBt)
    }

    private fun enqueueWakeCommandIfEligible(
        packet: ControlPacket,
        targetDeviceId: String?,
        preferLowPowerBt: Boolean
    ): Boolean {
        if (!router.settingsStore.wakeOnDemandCommandsEnabled.value ||
            !isWakeEligibleCommand(packet) ||
            router.settingsStore.savedPeers.value.isEmpty()
        ) {
            return false
        }
        val now = System.currentTimeMillis()
        val queueSize: Int
        synchronized(wakeQueueLock) {
            pendingWakeCommandQueue.removeAll { now - it.enqueuedAtMs > WAKE_COMMAND_TTL_MS }
            if (pendingWakeCommandQueue.size >= MAX_WAKE_QUEUE_SIZE) {
                pendingWakeCommandQueue.removeFirst()
            }
            pendingWakeCommandQueue.addLast(QueuedWakeCommand(packet, targetDeviceId, preferLowPowerBt, now))
            queueSize = pendingWakeCommandQueue.size
        }
        router._health.value = router._health.value.copy(pendingWakeCommandCount = queueSize)
        router.activityLogStore.log(
            ActivityLogCategory.HEALS,
            "Queued task for wake",
            "Queued ${packet::class.simpleName} ($queueSize pending)"
        )
        return true
    }

    private fun sendPacketInternalWithWakeFallback(
        packet: ControlPacket,
        targetDeviceId: String?,
        preferLowPowerBt: Boolean
    ): Boolean {
        if (router.isDestroyed) return false
        val sent = sendPacketDirectInternal(packet, targetDeviceId, preferLowPowerBt)
        if (!sent && enqueueWakeCommandIfEligible(packet, targetDeviceId, preferLowPowerBt)) {
            wakeAndReconnectDefaultPeer(targetDeviceId)
            return true
        }
        return sent
    }

    fun handleIncomingPacket(
        peerKey: String,
        btAddress: String?,
        fallbackName: String?,
        rawPacket: ControlPacket,
        transport: TransportType
    ) {
        router.rxPacketCounter.incrementAndGet()
        val effective = router.packetCoordinator.handleIncomingPacket(peerKey, btAddress, fallbackName, rawPacket, transport)
        if (effective is ControlPacket.CapabilityMatrixPacket && !handleCapabilityMatrixPacket(peerKey, effective)) {
            return
        }
        val handledByCore = dispatchCoreControlPacket(btAddress, fallbackName, effective)
        if (!handledByCore) {
            dispatchFeaturePacket(peerKey, effective)
        }
        router.emitPacketInternal(effective)
    }

    private fun dispatchCoreControlPacket(
        btAddress: String?,
        fallbackName: String?,
        packet: ControlPacket
    ): Boolean = when (packet) {
        is ControlPacket.HandshakeHelloPacket -> {
            handleHandshakeHelloPacket(packet, btAddress)
            true
        }
        is ControlPacket.SecurityProofPacket -> {
            router.authenticatedPeers.add(packet.senderDeviceId)
            router.healthAndPowerHelper.sendCapabilityMatrixIfAuthenticated(packet.senderDeviceId)
            true
        }
        is ControlPacket.CapabilityMatrixPacket -> true
        is ControlPacket.PeerLifecycleSignalPacket -> {
            handlePeerLifecycleSignalPacket(packet, btAddress)
            true
        }
        is ControlPacket.SafetyNumberSyncPacket -> {
            handleSafetyNumberSyncPacket(fallbackName, packet)
            true
        }
        else -> false
    }

    private fun handleHandshakeHelloPacket(packet: ControlPacket.HandshakeHelloPacket, btAddress: String?) {
        router.clearDormantStoppedPeer(packet.deviceId, btAddress)
        val peerFp = packet.capabilities.certFingerprintSha256
        if (peerFp.isNotBlank()) {
            val verified = router.deviceTlsKeystore.verifyOrPinPeerFingerprint(
                peerId = packet.deviceId,
                peerName = packet.deviceName,
                observedFingerprintSha256 = peerFp
            )
            if (verified) {
                router.authenticatedPeers.add(packet.deviceId)
                router.healthAndPowerHelper.sendCapabilityMatrixIfAuthenticated(packet.deviceId)
            }
        }
        router.offlineMeshCoordinator.onBridgePeerConnected(packet.deviceId, packet.deviceName)
    }

    private fun handleCapabilityMatrixPacket(peerKey: String, packet: ControlPacket.CapabilityMatrixPacket): Boolean {
        val isAuth = router.authenticatedPeers.contains(packet.senderDeviceId) ||
            router.authenticatedPeers.contains(peerKey)
        if (!isAuth) {
            android.util.Log.w(
                "TransportRouter",
                "Rejected CapabilityMatrixPacket from unauthenticated peer ${packet.senderDeviceId} ($peerKey)"
            )
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "TransportPacketDispatch",
                summary = "Rejected CapabilityMatrixPacket from unauthenticated peer"
            )
            return false
        }
        val profile = NegotiatedSessionProfile.intersect(
            local = router.healthAndPowerHelper.buildLocalCapabilityMatrixPacket(),
            remote = packet
        )
        router.putNegotiatedProfileInternal(packet.senderDeviceId, profile)
        return true
    }

    private fun handlePeerLifecycleSignalPacket(packet: ControlPacket.PeerLifecycleSignalPacket, btAddress: String?) {
        when (packet.signal) {
            PeerLifecycleSignal.PEER_SERVICE_STOPPED,
            PeerLifecycleSignal.PEER_MANUAL_DISCONNECT -> {
                router.markPeerDormantStoppedInternal(packet.senderDeviceId, btAddress)
                router.authenticatedPeers.remove(packet.senderDeviceId)
                router.removeNegotiatedProfileInternal(packet.senderDeviceId)
                router.peerMap.remove(packet.senderDeviceId)
                router.hotspotCoordinator.onPeerServiceStopped(packet.senderDeviceId)
                router.publishPeersInternal()
                router.refreshHealthInternal("${packet.senderDeviceId} stopped cleanly (${packet.signal.name})")
            }
            PeerLifecycleSignal.PEER_FORGOT_TRUST -> {
                router.forgetPeerPermanently(peerId = packet.senderDeviceId, notifyRemotePeer = false)
            }
            PeerLifecycleSignal.PEER_SLEEP -> {
                router.refreshHealthInternal("${packet.senderDeviceId} entered low-power sleep")
            }
            PeerLifecycleSignal.PEER_RESUMED -> {
                router.clearDormantStoppedPeer(packet.senderDeviceId, btAddress)
                router.refreshHealthInternal("${packet.senderDeviceId} resumed")
            }
        }
    }

    private fun handleSafetyNumberSyncPacket(fallbackName: String?, packet: ControlPacket.SafetyNumberSyncPacket) {
        if (packet.senderCertFingerprintSha256.isNotBlank()) {
            router.deviceTlsKeystore.verifyOrPinPeerFingerprint(
                peerId = packet.senderDeviceId,
                peerName = fallbackName ?: packet.senderDeviceId,
                observedFingerprintSha256 = packet.senderCertFingerprintSha256
            )
        }
    }

    private fun dispatchFeaturePacket(peerKey: String, packet: ControlPacket) {
        if (packet is ControlPacket.ModeToggleCommand &&
            (packet.targetDeviceId == "*" || packet.targetDeviceId == router.localDeviceId) &&
            packet.moduleToggles.isNotEmpty()
        ) {
            router.applyFeatureModuleToggles(packet.moduleToggles)
        }
        when (packet) {
            is ControlPacket.MeshEnvelopePacket -> router.offlineMeshCoordinator.onIncomingMeshEnvelope(packet)
            is ControlPacket.MeshStoreDigestPacket -> router.offlineMeshCoordinator.onIncomingStoreDigest(packet)
            is ControlPacket.TypingIndicatorPacket -> router.offlineMeshCoordinator.onIncomingTypingIndicator(packet)
            is ControlPacket.RemoteInputCommandPacket -> AutoBypassAccessibilityService.executeRemoteInputCommand(packet.commandJson)
            else -> Unit
        }
        router.scope.launch(Dispatchers.IO) {
            router.featureModuleRegistry.dispatchPacket(peerKey, packet)
        }
    }

    fun triggerAutoPersonalDataSyncOnConnect(peerId: String) {
        if (peerId.isBlank() || peerId.startsWith("bt-") || peerId.startsWith("lan-")) return
        router.personalDataSyncManager.setActivePeerId(peerId)
        replayActiveNotificationsToPeer(peerId)
        router.scope.launch {
            delay(150L)
            if (System.currentTimeMillis() - lastExpressPacketEpochMs.get() < 400L) delay(250L)
            router.personalDataSyncManager.syncSmsThreadsToPeers()
            delay(120L)
            if (System.currentTimeMillis() - lastExpressPacketEpochMs.get() < 400L) delay(250L)
            router.personalDataSyncManager.syncCallHistoryToPeers()
            delay(120L)
            router.personalDataSyncManager.syncContactsToPeers()
            delay(80L)
            router.personalDataSyncManager.requestAllDataFromHost(DataSyncScope.ALL)
            sendPacket(
                ControlPacket.RemoteAppCatalogRequestPacket(requesterDeviceId = router.localDeviceId),
                targetDeviceId = peerId
            )
        }
    }

    fun replayActiveNotificationsToPeer(peerId: String) {
        val target = peerId.takeUnless { it.isBlank() }
        router.scope.launch {
            val activePackets = CallNotificationListener.collectActiveMirroredNotifications(
                context = context.applicationContext,
                settingsStore = router.settingsStore
            )
            activePackets.forEach { pkt ->
                sendPacket(pkt.copy(sourceDeviceId = router.localDeviceId), targetDeviceId = target)
            }
        }
    }

    fun requestInstantNotificationSync(targetPeerId: String? = null) {
        val cleanTarget = targetPeerId?.takeIf { it.isNotBlank() }
        sendPacket(ControlPacket.DataSyncRequest(scope = DataSyncScope.ALL), targetDeviceId = cleanTarget)
        replayActiveNotificationsToPeer(cleanTarget.orEmpty())
    }

    fun sendNotificationAction(
        notifKey: String,
        dismiss: Boolean = false,
        replyText: String? = null,
        targetDeviceId: String? = null,
        actionLabel: String? = null
    ): Boolean {
        val resolvedTarget = targetDeviceId?.takeIf { it.isNotBlank() && router.peerMap.containsKey(it) }
        val sent = sendPacket(
            ControlPacket.NotificationActionCommand(
                notifKey = notifKey,
                dismiss = dismiss,
                replyText = replyText,
                actionLabel = actionLabel
            ),
            targetDeviceId = resolvedTarget
        )
        if (dismiss) {
            router.notificationFilterManager.removeLocalNotification(notifKey)
            MirroredNotificationPoster.cancelMirroredNotification(context, notifKey)
        }
        return sent
    }

    fun requestRemoteHotspotOverBt(targetPeerKey: String?, enableHotspot: Boolean, preferredBand: HotspotBand): Boolean {
        val sent = router.bluetoothTransport.sendHotspotWake(
            targetPeerKey = targetPeerKey,
            enableHotspot = enableHotspot,
            preferredBand = preferredBand
        )
        router.refreshHealthInternal(
            if (sent) "Sent Hotspot wake (${preferredBand.label}) over Bluetooth RFCOMM"
            else "No Bluetooth peer for HotspotWakeCommand"
        )
        return sent
    }

    fun queryLocalLaunchableApps(): List<RemoteAppEntry> = runCatching {
        val pm = context.packageManager
        val mainIntent = android.content.Intent(android.content.Intent.ACTION_MAIN, null).apply {
            addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        }
        pm.queryIntentActivities(mainIntent, 0).asSequence()
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != context.packageName }
                    ?: return@mapNotNull null
                val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault(pkg).ifBlank { pkg }
                val isSys = ((info.activityInfo?.applicationInfo?.flags ?: 0) and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                RemoteAppEntry(
                    packageName = pkg,
                    label = label,
                    category = if (isSys) "System" else "App",
                    isSystemApp = isSys
                )
            }
            .distinctBy { it.packageName }
            .sortedWith(compareBy<RemoteAppEntry> { it.isSystemApp }.thenBy { it.label.lowercase() })
            .take(80)
            .toList()
    }.getOrDefault(emptyList())

    fun handleRemoteAppCatalogRequest(peerKey: String) {
        router.scope.launch {
            val apps = queryLocalLaunchableApps()
            val target = peerKey.takeUnless { it.startsWith("bt-") || it.startsWith("lan-") }
            sendPacket(
                ControlPacket.RemoteAppCatalogResponsePacket(hostDeviceId = router.localDeviceId, apps = apps),
                targetDeviceId = target
            )
        }
    }

    fun handleLaunchRemoteAppCommand(cmd: ControlPacket.LaunchRemoteAppCommand) {
        runCatching {
            val launchedOnVirtual = if (cmd.preferVirtualDisplay && router.desktopPresentationManager.state.value.isPresentationActive) {
                router.desktopPresentationManager.launchAppOnExternalDisplay(cmd.packageName)
            } else {
                false
            }
            if (!launchedOnVirtual) {
                val launchIntent = context.packageManager.getLaunchIntentForPackage(cmd.packageName)?.apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (launchIntent != null) {
                    context.startActivity(launchIntent)
                }
            }
            router.refreshHealthInternal("Streaming app: ${cmd.appLabel.ifBlank { cmd.packageName }}")
        }.onFailure { err ->
            AppErrorReporter.reportException(
                category = AppErrorCategory.AUDIO_STREAM,
                userTitle = "Unable to launch ${cmd.appLabel.ifBlank { cmd.packageName }}",
                throwable = err
            )
        }
    }

    fun requestRemoteAppCatalog(targetPeerId: String? = null): Boolean =
        sendPacket(
            ControlPacket.RemoteAppCatalogRequestPacket(requesterDeviceId = router.localDeviceId),
            targetDeviceId = targetPeerId
        )

    fun launchRemoteAppOnPeer(app: RemoteAppEntry, targetPeerId: String? = null): Boolean {
        val sent = sendPacket(
            ControlPacket.LaunchRemoteAppCommand(
                packageName = app.packageName,
                appLabel = app.label,
                preferVirtualDisplay = true
            ),
            targetDeviceId = targetPeerId
        )
        if (sent) {
            val peerIp = targetPeerId?.let { router.peerMap[it]?.ipAddress }
                ?: router.peers.value.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress
            if (!peerIp.isNullOrBlank() && !router.nativeRemoteViewer.state.value.isConnected) {
                val token = router.qrPairingManager.getOrCreateSessionAuthToken()
                router.nativeRemoteViewer.openAndConnect(
                    hostIp = peerIp,
                    port = com.omni.bridge.remote.RemoteScreenWebSocketServer.WS_PORT,
                    pairingCode = token
                )
            } else if (peerIp.isNullOrBlank()) {
                router.requestHighBandwidthLink()
            }
            router.refreshHealthInternal("Launching ${app.label} on connected device...")
        }
        return sent
    }

    companion object {
        private const val WAKE_COMMAND_TTL_MS = 60_000L
        private const val MAX_WAKE_QUEUE_SIZE = 32
    }
}
