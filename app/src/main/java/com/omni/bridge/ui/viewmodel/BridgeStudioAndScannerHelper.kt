package com.omni.bridge.ui.viewmodel

import android.app.Application
import android.content.Intent
import android.media.projection.MediaProjection
import android.net.Uri
import android.view.Surface
import com.omni.bridge.ConnectionLifecycleState
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.StudioStreamType
import com.omni.bridge.cast.CastContentMode
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.cast.DiscoveredCastSink
import com.omni.bridge.cast.UniversalCastEngine
import com.omni.bridge.transport.DiscoveredTempBroadcast
import com.omni.bridge.transport.TempBroadcastKind
import com.omni.bridge.transport.TempNearbyBroadcastEngine
import com.omni.bridge.transport.TransportRouter
import com.omni.bridge.transport.UnifiedBroadcastSource
import com.omni.bridge.ui.BridgeUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Coordinates Universal Cast sessions, Camera+Mic live casting, Temp Nearby Guest broadcasts,
 * and Unified Studio Receive Scanner source routing for [com.omni.bridge.ui.BridgeViewModel].
 */
class BridgeStudioAndScannerHelper(
    private val app: Application,
    private val uiState: MutableStateFlow<BridgeUiState>,
    private val connectedPeers: StateFlow<List<PeerDeviceState>>,
    private val studioController: StudioController,
    private val activeRouterProvider: () -> TransportRouter?,
    private val activeUniversalCastEngineProvider: () -> UniversalCastEngine,
    private val activeAudioEngineProvider: () -> MultiSpeakerAudioEngine,
    private val activeTempNearbyEngineProvider: () -> TempNearbyBroadcastEngine,
    private val onRespondToStudioGroupInvite: (accept: Boolean, passcode: String) -> Unit,
    private val onLeaveOrCloseBroadcastGroup: () -> Unit
) {

    fun setCastProtocol(protocol: CastProtocolType) {
        val engine = activeUniversalCastEngineProvider()
        engine.setSelectedProtocol(protocol)
        uiState.update { it.copy(universalCast = engine.uiState.value) }
    }

    fun setCastContentMode(mode: CastContentMode) {
        val engine = activeUniversalCastEngineProvider()
        engine.setSelectedContentMode(mode)
        uiState.update { it.copy(universalCast = engine.uiState.value) }
    }

    fun setCastReceiverEnabled(enabled: Boolean) {
        val engine = activeUniversalCastEngineProvider()
        engine.setReceiverModeEnabled(enabled)
        uiState.update {
            it.copy(
                universalCast = engine.uiState.value,
                isCastReceiverFullScreenOpen = if (!enabled) false else it.isCastReceiverFullScreenOpen
            )
        }
    }

    fun openCastReceiverFullScreen(open: Boolean) {
        val engine = activeUniversalCastEngineProvider()
        engine.setReceiverModeEnabled(open)
        val audioEngine = activeAudioEngineProvider()
        if (open && engine.uiState.value.selectedContentMode == CastContentMode.AUDIO_CAST) {
            if (!audioEngine.state.value.isReceiving) {
                audioEngine.startSecondaryReceiver()
            }
        } else if (!open &&
            engine.uiState.value.selectedContentMode == CastContentMode.AUDIO_CAST &&
            audioEngine.state.value.activeGroupId == null &&
            activeTempNearbyEngineProvider().state.value.activeGuestSession == null
        ) {
            if (audioEngine.state.value.isReceiving) {
                audioEngine.stopReceiverPipeline()
            }
        }
        uiState.update { it.copy(universalCast = engine.uiState.value, isCastReceiverFullScreenOpen = open) }
    }

    fun attachCastReceiverSurface(surface: Surface?) =
        activeUniversalCastEngineProvider().attachReceiverSurface(surface)

    fun startCastDiscovery() = activeUniversalCastEngineProvider().startDiscovery()

    fun startCastSenderSession(
        targetIp: String,
        protocol: CastProtocolType = uiState.value.universalCast.selectedProtocol,
        enableDesktopMode: Boolean = false,
        mediaProjection: MediaProjection? = null
    ) = activeUniversalCastEngineProvider().startSenderSession(
        targetIp = targetIp,
        protocol = protocol,
        enableDesktopMode = enableDesktopMode,
        mediaProjection = mediaProjection,
        contentMode = uiState.value.universalCast.selectedContentMode
    )

    fun startAudioCastToPeers() {
        val connected = connectedPeers.value.filter { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
        val isTempBroadcasting = uiState.value.tempNearby.isBroadcasting
        if (connected.isEmpty() && !isTempBroadcasting) return
        val castEngine = activeUniversalCastEngineProvider()
        castEngine.setSelectedContentMode(CastContentMode.AUDIO_CAST)
        val firstIp = connected.firstOrNull { !it.ipAddress.isNullOrBlank() }?.ipAddress.orEmpty()
        if (firstIp.isNotBlank()) {
            castEngine.startSenderSession(
                targetIp = firstIp,
                protocol = uiState.value.universalCast.selectedProtocol,
                enableDesktopMode = false,
                mediaProjection = null,
                contentMode = CastContentMode.AUDIO_CAST
            )
        }
        studioController.createBroadcastGroup(StudioStreamType.SYSTEM_AUDIO)
    }

    fun startCameraAndMicCast(targetIp: String, enableLocalMonitor: Boolean = false) {
        val cleanIp = targetIp.trim()
        if (connectedPeers.value.none { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED } && cleanIp.isEmpty()) {
            return
        }
        val castEngine = activeUniversalCastEngineProvider()
        castEngine.setSelectedContentMode(CastContentMode.CAMERA_MIC_CAST)
        studioController.startLiveMicCapture(enableLocalMonitor = enableLocalMonitor)
        if (cleanIp.isNotEmpty()) {
            castEngine.startSenderSession(
                targetIp = cleanIp,
                protocol = uiState.value.universalCast.selectedProtocol,
                enableDesktopMode = false,
                mediaProjection = null,
                contentMode = CastContentMode.CAMERA_MIC_CAST
            )
        }
    }

    fun stopCastSenderSession() = activeUniversalCastEngineProvider().stopSenderSession()

    fun respondToCastConsent(sessionId: String, accepted: Boolean) {
        val engine = activeUniversalCastEngineProvider()
        engine.respondToCastConsent(sessionId, accepted)
        uiState.update { it.copy(universalCast = engine.uiState.value) }
    }

    fun requestPeerCastScreen(targetIp: String) {
        val engine = activeUniversalCastEngineProvider()
        engine.requestPeerScreen(targetIp)
        uiState.update { it.copy(universalCast = engine.uiState.value) }
    }

    fun startTempNearbyBroadcast(
        kind: TempBroadcastKind,
        title: String = "",
        passcode: String = ""
    ) {
        if (kind == TempBroadcastKind.SYNC_PLAY ||
            kind == TempBroadcastKind.STUDIO_GROUP ||
            kind == TempBroadcastKind.QUICK_SHARE
        ) {
            activeRouterProvider()?.ensureFileServerStarted()
        } else if (kind == TempBroadcastKind.CAST_STREAM) {
            activeUniversalCastEngineProvider().setReceiverModeEnabled(true)
        }
        activeTempNearbyEngineProvider().startBroadcast(kind = kind, title = title, passcode = passcode)
    }

    fun joinTempNearbyBroadcast(
        broadcast: DiscoveredTempBroadcast,
        enteredPasscode: String = ""
    ): String? {
        val result = activeTempNearbyEngineProvider().joinDiscoveredBroadcast(broadcast, enteredPasscode)
        val guest = result.getOrElse { return it.message ?: "Incorrect passcode" }
        when (guest.kind) {
            TempBroadcastKind.AUDIO_SHARE,
            TempBroadcastKind.STUDIO_GROUP,
            TempBroadcastKind.SYNC_PLAY -> {
                if (!activeAudioEngineProvider().state.value.isReceiving) {
                    activeAudioEngineProvider().startSecondaryReceiver()
                }
            }
            TempBroadcastKind.QUICK_SHARE -> {
                if (guest.quickShareUrl.isNotBlank()) {
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(guest.quickShareUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        app.startActivity(intent)
                    }
                }
            }
            TempBroadcastKind.CAST_STREAM -> {
                val resolvedIp = guest.hostIp.ifBlank { "192.168.49.1" }
                activeUniversalCastEngineProvider().syncTempNearbyCastSinks(
                    listOf(
                        DiscoveredCastSink(
                            id = "temp-$resolvedIp",
                            friendlyName = guest.hostName.ifBlank { resolvedIp },
                            ipAddress = resolvedIp,
                            controlPort = UniversalCastEngine.CAST_CONTROL_PORT,
                            rtpPort = UniversalCastEngine.CAST_RTP_PORT,
                            protocol = CastProtocolType.BRIDGE_DIRECT,
                            supportsDesktopMode = true
                        )
                    )
                )
            }
        }
        return null
    }

    fun leaveTempGuestSession() {
        val activeKind = activeTempNearbyEngineProvider().state.value.activeGuestSession?.kind
        activeTempNearbyEngineProvider().leaveGuestSession()
        if (activeKind == TempBroadcastKind.CAST_STREAM) {
            activeUniversalCastEngineProvider().syncTempNearbyCastSinks(emptyList())
        } else if (activeKind != null && activeKind != TempBroadcastKind.QUICK_SHARE) {
            activeAudioEngineProvider().stopReceiverPipeline()
        }
    }

    fun connectUnifiedBroadcastSource(
        source: UnifiedBroadcastSource,
        passcode: String = ""
    ): String? {
        source.tempBroadcast?.let { temp ->
            return joinTempNearbyBroadcast(temp, passcode)
        }
        source.studioGroup?.let {
            if (activeAudioEngineProvider().state.value.incomingGroupInvite != null) {
                onRespondToStudioGroupInvite(true, passcode)
            } else {
                activeAudioEngineProvider().startSecondaryReceiver()
            }
            return null
        }
        source.castSink?.let { sink ->
            // In Receive scanner, tapping a peer Cast source pulls/watches their screen
            // instead of mistakenly starting a sender stream from this device.
            val engine = activeUniversalCastEngineProvider()
            if (!engine.uiState.value.receiverEnabled) {
                engine.setReceiverModeEnabled(true)
            }
            engine.requestPeerScreen(sink.ipAddress)
            uiState.update { it.copy(universalCast = engine.uiState.value, isCastReceiverFullScreenOpen = true) }
            return null
        }
        return "Broadcast source no longer available"
    }

    fun disconnectUnifiedBroadcastSource(source: UnifiedBroadcastSource) {
        when {
            source.tempBroadcast != null -> leaveTempGuestSession()
            source.studioGroup != null -> onLeaveOrCloseBroadcastGroup()
            source.castSink != null -> {
                stopCastSenderSession()
                setCastReceiverEnabled(false)
            }
        }
    }
}
