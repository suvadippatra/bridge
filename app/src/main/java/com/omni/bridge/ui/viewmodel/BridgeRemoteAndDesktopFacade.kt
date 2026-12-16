package com.omni.bridge.ui.viewmodel

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.net.Uri
import android.util.Base64
import android.view.Surface
import androidx.core.content.ContextCompat
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.StudioStreamType
import com.omni.bridge.data.DeviceChatFilter
import com.omni.bridge.data.DeviceChatItem
import com.omni.bridge.data.PendingExternalShareRequest
import com.omni.bridge.audioaccessory.AccessoryEqPreset
import com.omni.bridge.audioaccessory.AncMode
import com.omni.bridge.audioaccessory.BluetoothAudioCandidate
import com.omni.bridge.audioaccessory.ButtonConfigEntry
import com.omni.bridge.cast.CastOperatingMode
import com.omni.bridge.desktop.DesktopWindowManager
import com.omni.bridge.desktop.DesktopWorkspaceState
import com.omni.bridge.desktop.ResizeZone
import com.omni.bridge.desktop.TouchpadAction
import com.omni.bridge.service.AudioCaptureForegroundService
import com.omni.bridge.ui.BridgeUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Handles Remote Screen Host/Viewer, Desktop Trackpad & Presentation, Zero-Trust Security,
 * Offline Mesh Chat, Bluetooth Audio Accessories, Walkie-Talkie, Quick Share, and Device Chat Hub.
 */
class BridgeRemoteAndDesktopFacade(
    private val app: Application,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<BridgeUiState>,
    private val connectedPeers: MutableStateFlow<List<PeerDeviceState>>,
    private val registry: BridgeSubsystemRegistry,
    private val onStartBtAndWifiDiscovery: () -> Unit
) {
    // Security & Offline Mesh
    fun openSecurityVerificationDialog(peerId: String?) {
        uiState.update { it.copy(securityDialogPeerId = peerId) }
    }
    fun togglePeerManuallyVerified(peerId: String, verified: Boolean) {
        registry.activeDeviceTlsKeystore().markPeerManuallyVerified(peerId, verified)
    }
    fun acceptChangedPeerCertificate(peerId: String, peerName: String, newFingerprint: String) {
        registry.activeDeviceTlsKeystore().acceptChangedPeerKey(peerId, peerName, newFingerprint)
    }
    fun dismissMitmSecurityAlert() {
        registry.activeDeviceTlsKeystore().dismissMitmAlert()
        uiState.update { it.copy(securityDialogPeerId = null) }
    }
    fun sendOfflineMeshMessage(text: String, targetDeviceId: String = "*") {
        registry.activeOfflineMeshCoordinator().sendChatMessage(text, isVoiceNote = false, targetDeviceId = targetDeviceId)
    }
    fun sendOfflineMeshTyping(isTyping: Boolean) {
        registry.activeOfflineMeshCoordinator().sendTypingPulse(isTyping)
    }
    fun sendOfflineMeshVoiceMarker(targetDeviceId: String = "*") {
        val hasMic = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val mesh = registry.activeOfflineMeshCoordinator()
        registry.activeWalkieTalkieController().toggleOfflineMeshVoiceCapture(
            hasMicPermission = hasMic,
            onRecordingStateChanged = { recording -> mesh.setVoicePttRecordingState(recording) },
            onClipCaptured = { adpcmBytes, durationMs ->
                mesh.sendVoicePttClip(adpcmBytes, durationMs, targetDeviceId = targetDeviceId)
            }
        )
    }
    fun playOfflineMeshVoiceClip(adpcmBase64: String) {
        val raw = runCatching { Base64.decode(adpcmBase64, Base64.DEFAULT) }.getOrNull() ?: return
        if (raw.isNotEmpty()) {
            registry.activeWalkieTalkieController().playOfflineMeshVoiceClip(raw)
        }
    }

    // Remote Screen Control & Desktop Trackpad
    fun setRemoteHostDialogVisible(visible: Boolean) {
        uiState.update { it.copy(showRemoteHostDialog = visible) }
    }
    fun startRemoteScreenHost(mediaProjection: MediaProjection?) {
        registry.activeRemoteScreenHost().startHosting(mediaProjection = mediaProjection)
    }
    fun stopRemoteScreenHost() {
        registry.activeRemoteScreenHost().stopHosting()
        val state = uiState.value
        val castIdle = state.universalCast.mode == CastOperatingMode.IDLE
        if (castIdle && !state.audioEngine.isCapturing && !state.audioEngine.isLiveMicCapturing && !state.walkieTalkie.isActive) {
            runCatching { AudioCaptureForegroundService.stop(app) }
        }
    }
    fun connectNativeRemoteViewer(hostIp: String, pairingCode: String, deviceName: String = hostIp) {
        uiState.update { it.copy(showRemoteHostDialog = false) }
        registry.activeNativeRemoteViewer().openAndConnect(
            hostIp = hostIp,
            pairingCode = pairingCode,
            deviceName = deviceName
        )
    }
    fun closeNativeRemoteViewer() = registry.activeNativeRemoteViewer().disconnect(keepViewerOpen = false)
    fun attachRemoteViewerSurface(surface: Surface?) = registry.activeNativeRemoteViewer().attachSurface(surface)
    fun sendRemoteViewerTap(normX: Float, normY: Float) = registry.activeNativeRemoteViewer().sendTap(normX, normY)
    fun sendRemoteViewerTouch(action: String, normX: Float, normY: Float) = registry.activeNativeRemoteViewer().sendTouch(action, normX, normY)
    fun sendRemoteViewerKey(key: String) = registry.activeNativeRemoteViewer().sendKey(key)
    fun sendRemoteViewerText(text: String) = registry.activeNativeRemoteViewer().sendText(text)
    fun requestRemoteViewerKeyframe() = registry.activeNativeRemoteViewer().requestKeyFrame()
    fun toggleRemoteViewerMute(muted: Boolean) = registry.activeNativeRemoteViewer().setAudioMuted(muted)

    fun updateDesktopWorkspace(next: DesktopWorkspaceState) = registry.activeDesktopPresentation().updateWorkspace(next)
    fun moveDesktopTrackpadCursor(dx: Float, dy: Float) {
        val mgr = registry.activeDesktopPresentation()
        mgr.moveCursor(dx, dy)
        if (uiState.value.remoteScreenViewer.isConnected) {
            val (nx, ny) = mgr.normalizedCursorPosition()
            registry.activeNativeRemoteViewer().sendTouch("move", nx, ny)
        }
    }
    fun sendDesktopTrackpadTap() {
        val mgr = registry.activeDesktopPresentation()
        val ws = mgr.workspaceState.value
        val hit = ws.windows
            .filterNot { it.isMinimized }
            .sortedByDescending { it.zIndex }
            .firstOrNull { it.bounds.contains(ws.cursorPosition.x, ws.cursorPosition.y) }
        if (hit != null) {
            mgr.updateWorkspace(DesktopWindowManager.focusWindow(ws, hit.id))
        }
        if (uiState.value.remoteScreenViewer.isConnected) {
            val (nx, ny) = mgr.normalizedCursorPosition()
            registry.activeNativeRemoteViewer().sendTap(nx, ny)
        }
    }
    fun sendDesktopTrackpadSecondaryTap() {
        if (uiState.value.remoteScreenViewer.isConnected) {
            registry.activeNativeRemoteViewer().sendKey("back")
        }
    }
    fun sendDesktopTrackpadScroll(dx: Float, dy: Float) {
        if (uiState.value.remoteScreenViewer.isConnected) {
            val (nx, ny) = registry.activeDesktopPresentation().normalizedCursorPosition()
            registry.activeNativeRemoteViewer().sendScroll(nx, ny, dx, dy)
        }
    }
    fun handleDesktopTrackpadPinchZoom(scaleFactor: Float) {
        val mgr = registry.activeDesktopPresentation()
        val ws = mgr.workspaceState.value
        val activeId = ws.activeWindowId ?: return
        val win = ws.windows.firstOrNull { it.id == activeId && !it.isMinimized } ?: return
        val clampedScale = scaleFactor.coerceIn(0.8f, 1.25f)
        val dx = win.bounds.width * (clampedScale - 1f)
        val dy = win.bounds.height * (clampedScale - 1f)
        mgr.updateWorkspace(
            DesktopWindowManager.resizeWindow(
                state = ws,
                windowId = activeId,
                zone = ResizeZone.BOTTOM_RIGHT,
                dx = dx,
                dy = dy
            )
        )
    }
    fun sendDesktopTrackpadThreeFingerAction(action: TouchpadAction) {
        if (!uiState.value.remoteScreenViewer.isConnected) return
        when (action) {
            TouchpadAction.ThreeFingerRecents -> registry.activeNativeRemoteViewer().sendKey("recents")
            TouchpadAction.ThreeFingerHome -> registry.activeNativeRemoteViewer().sendKey("home")
            else -> Unit
        }
    }
    fun startCableDesktopPresentation(activityContext: Context) = registry.activeDesktopPresentation().startExternalPresentation(activityContext)
    fun stopCableDesktopPresentation() = registry.activeDesktopPresentation().stopExternalPresentation()
    fun refreshExternalDisplays() = registry.activeDesktopPresentation().refreshExternalDisplays()
    fun openDeveloperOptionsForDesktop(ctx: Context) = registry.activeDesktopPresentation().openDeveloperOptions(ctx)

    // Audio Accessories
    fun startBluetoothAudioAccessoryScan() = registry.activeAudioAccessoryCoordinator().startBluetoothAudioScan()
    fun stopBluetoothAudioAccessoryScan() = registry.activeAudioAccessoryCoordinator().stopBluetoothAudioScan()
    fun refreshDetectedAudioAccessories() = registry.activeAudioAccessoryCoordinator().refreshDetectedAccessories()
    fun addBluetoothAudioAccessory(candidate: BluetoothAudioCandidate) {
        val saved = registry.activeAudioAccessoryCoordinator().addBluetoothAudioAccessory(candidate)
        openAudioAccessoryWorkspace(saved.macAddress)
    }
    fun removeAudioAccessory(macAddress: String) = registry.activeAudioAccessoryCoordinator().removeAudioAccessory(macAddress)
    fun renameAudioAccessory(macAddress: String, newAlias: String) = registry.activeAudioAccessoryCoordinator().renameAudioAccessory(macAddress, newAlias)
    fun openAudioAccessoryWorkspace(macAddress: String) {
        uiState.update { it.copy(selectedWorkspacePeerId = null) }
        registry.activeAudioAccessoryCoordinator().selectAccessory(macAddress)
    }
    fun closeAudioAccessoryWorkspace() = registry.activeAudioAccessoryCoordinator().selectAccessory(null)
    fun connectAudioAccessory(macAddress: String) {
        scope.launch { registry.activeAudioAccessoryCoordinator().connectAccessory(macAddress) }
    }
    fun disconnectAudioAccessory(macAddress: String) {
        scope.launch { registry.activeAudioAccessoryCoordinator().disconnectAccessory(macAddress) }
    }
    fun refreshAudioAccessory(macAddress: String) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.refreshAll() }
    fun setAccessoryAncMode(macAddress: String, mode: AncMode) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setAncMode(mode) }
    fun setAccessoryWindNoise(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setWindNoiseReduction(enabled) }
    fun setAccessoryVocalBoost(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setVocalBoost(enabled) }
    fun setAccessoryEqPreset(macAddress: String, preset: AccessoryEqPreset) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setEqPreset(preset) }
    fun setAccessoryCustom10BandEq(macAddress: String, gainsDb: List<Int>) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setCustomEq10Band(gainsDb) }
    fun setAccessorySpatialAudio(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setSpatialAudio(enabled) }
    fun setAccessoryDynamicBass(macAddress: String, enabled: Boolean, level: Int) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setDynamicBass(enabled, level) }
    fun setAccessoryVolumeEnhancer(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setVolumeEnhancer(enabled) }
    fun setAccessoryDualConnection(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setDualConnectionEnabled(enabled) }
    fun refreshAccessoryPairedHosts(macAddress: String) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.refreshPairedHosts().map { } }
    fun connectAccessorySecondaryHost(macAddress: String, hostMac: ByteArray) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.connectSecondaryHost(hostMac) }
    fun disconnectAccessorySecondaryHost(macAddress: String, hostMac: ByteArray) = registry.activeAudioAccessoryCoordinator().disconnectMultipointHost(macAddress, hostMac)
    fun swapAccessorySecondaryHost(macAddress: String, currentMac: ByteArray, targetMac: ByteArray) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.swapSecondaryHost(currentMac, targetMac) }
    fun setAccessoryControlMapping(macAddress: String, entries: List<ButtonConfigEntry>) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setControlMapping(entries) }
    fun setAccessoryDualTouchGameMode(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setDualTouchGameMode(enabled) }
    fun setAccessoryGameMode(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setGameMode(enabled) }
    fun setAccessoryAutoAnswer(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setAutoAnswer(enabled) }
    fun setAccessoryFindMyPhone(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setFindMyPhoneEnabled(enabled) }
    fun setAccessoryInEarDetection(macAddress: String, enabled: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setInEarDetection(enabled) }
    fun startAccessoryFitTest(macAddress: String) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.startFitTest() }
    fun setAccessoryFindEarbuds(macAddress: String, ringing: Boolean) = registry.activeAudioAccessoryCoordinator().executeControl(macAddress) { it.setFindEarbuds(ringing) }
    fun dismissAccessoryFindMyPhone() = registry.activeAudioAccessoryCoordinator().dismissFindMyPhoneAlert()
    fun openSystemMediaOutputSwitcher() = registry.activeHeadphoneController().launchSystemMediaOutputSwitcherSlice()

    // Walkie-Talkie & Quick Share / Device Chat
    fun toggleWalkieTalkieForPeer(peerId: String, hasMicPermission: Boolean): Boolean {
        val controller = registry.activeWalkieTalkieController()
        val result = controller.toggleWalkieTalkie(peerId, connectedPeers.value, hasMicPermission)
        uiState.update { it.copy(walkieTalkie = controller.uiState.value) }
        return result
    }
    fun stopWalkieTalkie() {
        val controller = registry.activeWalkieTalkieController()
        controller.stopSession(notifyPeer = true)
        uiState.update { it.copy(walkieTalkie = controller.uiState.value) }
    }
    fun openQuickShareSheet() {
        registry.activeRouter()?.ensureFileServerStarted() ?: registry.activeFileServer().startServer()
        registry.activeClipboardQuickShareManager().refreshAuthenticatedWebDropUrl()
        uiState.update { it.copy(showQuickShareSheet = true) }
    }
    fun closeQuickShareSheet() { uiState.update { it.copy(showQuickShareSheet = false) } }
    fun requestOpenStudioVideoTab() {
        val engine = registry.activeAudioEngine()
        val invite = engine.state.value.incomingGroupInvite
        if (invite != null && !invite.isGroupClosed && !invite.isPasswordProtected && invite.streamType == StudioStreamType.LOCAL_VIDEO) {
            engine.respondToStudioGroupInvite(accept = true)
        }
        uiState.update { it.copy(pendingOpenStudioTab = true) }
    }
    fun shareQuickFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        registry.activeClipboardQuickShareManager().hostQuickShareUris(uris)
        uiState.update { it.copy(showQuickShareSheet = true) }
    }
    fun onExternalShareReceived(uris: List<Uri>, sharedText: String = "") {
        if (uris.isEmpty() && sharedText.isBlank()) return
        if (uris.isNotEmpty()) {
            registry.activeClipboardQuickShareManager().hostQuickShareUris(uris)
        }
        registry.activeDeviceChatHubStore().setPendingExternalShare(
            PendingExternalShareRequest(uris = uris, sharedText = sharedText)
        )
        onStartBtAndWifiDiscovery()
    }
    fun confirmExternalShareToPeers(targets: List<Pair<String, String>>) {
        val pending = uiState.value.deviceChatHub.pendingExternalShare ?: return
        val store = registry.activeDeviceChatHubStore()
        store.setPendingExternalShare(null)
        targets.forEach { (peerId, displayName) ->
            if (pending.sharedText.isNotBlank()) store.sendTextMessage(peerId = peerId, text = pending.sharedText)
            pending.uris.forEach { uri ->
                store.sendMediaUriToPeer(peerId = peerId, peerDisplayName = displayName, sourceUri = uri)
            }
        }
    }
    fun dismissExternalShareAndForwardSheet() {
        val store = registry.activeDeviceChatHubStore()
        store.setForwardCandidate(null)
        store.setPendingExternalShare(null)
    }
    fun setDeviceChatFilter(filter: DeviceChatFilter) = registry.activeDeviceChatHubStore().setFilter(filter)
    fun readClipboardForDeviceChat(): String = registry.activeDeviceChatHubStore().readClipboardText()
    fun copyDeviceChatText(text: String) = registry.activeDeviceChatHubStore().copyTextToClipboard(text)
    fun sendDeviceChatText(peerId: String, text: String) = registry.activeDeviceChatHubStore().sendTextMessage(peerId, text)
    fun sendDeviceChatMediaUris(peerId: String, peerDisplayName: String, uris: List<Uri>) {
        val store = registry.activeDeviceChatHubStore()
        uris.forEach { uri -> store.sendMediaUriToPeer(peerId, peerDisplayName, uri) }
    }
    fun startDeviceChatVoiceRecording(peerId: String): Boolean = registry.activeDeviceChatHubStore().startVoiceNoteRecording(peerId)
    fun stopDeviceChatVoiceRecording(sendToPeer: Boolean, peerDisplayName: String) =
        registry.activeDeviceChatHubStore().stopVoiceNoteRecording(sendToPeer, peerDisplayName)
    fun togglePlayDeviceChatAudio(item: DeviceChatItem) = registry.activeDeviceChatHubStore().togglePlayVoiceOrAudioItem(item)
    fun saveDeviceChatItemToDownloads(item: DeviceChatItem) = registry.activeDeviceChatHubStore().saveItemToPublicDownloads(item)
    fun requestForwardDeviceChatItem(item: DeviceChatItem) {
        registry.activeDeviceChatHubStore().setForwardCandidate(item)
        onStartBtAndWifiDiscovery()
    }
    fun confirmForwardDeviceChatItem(targetPeerId: String, targetDisplayName: String, sourceDisplayName: String) {
        val candidate = uiState.value.deviceChatHub.forwardCandidateItem ?: return
        registry.activeDeviceChatHubStore().forwardItemToPeer(candidate, targetPeerId, targetDisplayName, sourceDisplayName)
    }
    fun deleteDeviceChatItem(peerId: String, messageId: String) = registry.activeDeviceChatHubStore().deleteChatItem(peerId, messageId)
    fun clearDeviceChatBanner() = registry.activeDeviceChatHubStore().clearStatusBanner()
    fun clearQuickShareHosting() = registry.activeClipboardQuickShareManager().clearHostedQuickShareItems()
    fun toggleStandaloneFtpServer(): Boolean = registry.activeClipboardQuickShareManager().toggleFtpServer()
    fun setStandaloneFtpServerEnabled(enabled: Boolean): Boolean = registry.activeClipboardQuickShareManager().setFtpServerEnabled(enabled)
    fun shareFilesViaBluetoothOpp(uris: List<Uri>): Boolean = registry.activeClipboardQuickShareManager().shareFilesViaBluetoothOpp(uris)
    fun shareViaSystemAppChooser(uris: List<Uri> = emptyList(), text: String? = null): Boolean =
        registry.activeClipboardQuickShareManager().shareViaSystemAppChooser(uris, text)
    fun sendClipboardNow(customText: String? = null): Boolean = registry.activeClipboardQuickShareManager().sendLocalClipboardToPeers(customText)
    fun setAutoSyncClipboard(enabled: Boolean) = registry.activeClipboardQuickShareManager().setAutoSyncClipboard(enabled)
    fun copyClipboardHistoryEntry(text: String) = registry.activeClipboardQuickShareManager().copyHistoryItemToClipboard(text)
}
