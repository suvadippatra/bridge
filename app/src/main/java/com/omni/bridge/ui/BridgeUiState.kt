package com.omni.bridge.ui

import android.graphics.Bitmap
import com.omni.bridge.AudioEngineState
import com.omni.bridge.BackpackFirewallState
import com.omni.bridge.CallBridgeState
import com.omni.bridge.ControlPacket
import com.omni.bridge.DiscoveredBtDevice
import com.omni.bridge.DiscoveredLanPeer
import com.omni.bridge.FileExplorerUiState
import com.omni.bridge.HeadphoneHandoffState
import com.omni.bridge.HotspotBand
import com.omni.bridge.InstalledAppEntry
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.PersonalDataUiState
import com.omni.bridge.RemoteAppEntry
import com.omni.bridge.data.ActivityLogEntry
import com.omni.bridge.data.DeviceChatHubUiState
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.TopologyMode
import com.omni.bridge.TransportHealthState
import com.omni.bridge.WifiDirectPeerInfo
import com.omni.bridge.audio.WalkieTalkieUiState
import com.omni.bridge.audioaccessory.AudioAccessoryHubUiState
import com.omni.bridge.cast.RemoteScreenHostUiState
import com.omni.bridge.cast.RemoteScreenViewerUiState
import com.omni.bridge.cast.UniversalCastUiState
import com.omni.bridge.clipboard.ClipboardAndQuickShareUiState
import com.omni.bridge.data.ConnectionPriority
import com.omni.bridge.data.DeviceFormFactor
import com.omni.bridge.desktop.DesktopPresentationUiState
import com.omni.bridge.desktop.DesktopWorkspaceState
import com.omni.bridge.mesh.OfflineMeshUiState
import com.omni.bridge.power.AndroidOsCapabilityReport
import com.omni.bridge.power.AndroidVersionCapabilityGate
import com.omni.bridge.power.PowerTaskGateState
import com.omni.bridge.security.SecurityTrustUiState
import com.omni.bridge.transport.IncomingRemoteActionRequest
import com.omni.bridge.transport.NetworkTelemetryDashboardState
import com.omni.bridge.transport.TempNearbyUiState
import com.omni.bridge.transport.UnifiedStudioScannerState
import com.omni.bridge.ui.onboarding.MissingRequirementItem
import com.omni.bridge.ui.onboarding.PreConnectScope
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.MaterialThemePalette

enum class PacketSampleKind(val label: String) {
    CLOCK_PING_PONG("NTP Clock Ping"),
    HEARTBEAT_BURST("Heartbeat Burst"),
    DIAL_COMMAND("Dial Command"),
    CALL_EVENT("Call Event"),
    SMS_SEND_REQUEST("SMS Send"),
    AUDIO_BROADCAST_METADATA("Audio Metadata"),
    HOTSPOT_WAKE_COMMAND("Hotspot Wake"),
    POWER_SAVER_COMMAND("Power Saver Command")
}

data class CapabilityStatus(
    val id: String = "",
    val title: String,
    val detail: String,
    val isAvailable: Boolean = true,
    val isGranted: Boolean = isAvailable,
    val isSystemSetting: Boolean = false
)

enum class BackpackScopeMode(val label: String) {
    LOCAL("This Device"),
    REMOTE("Remote Peer"),
    OFF("Off")
}

data class PacketTrafficEntry(
    val timestampMs: Long,
    val direction: String,
    val packetType: String,
    val transport: String,
    val summary: String,
    val json: String = ""
)

data class BridgeUiState(
    val localNode: PeerDeviceState,
    val isBridgeServiceActive: Boolean = false,
    val isHubRole: Boolean = true,
    val topologyMode: TopologyMode = TopologyMode.SIMULTANEOUS,
    val deviceFormFactor: DeviceFormFactor = DeviceFormFactor.PHONE,
    val connectionPriority: ConnectionPriority = ConnectionPriority.WIFI_HOTSPOT_FIRST,
    val selectedHotspotBand: HotspotBand = HotspotBand.BAND_5GHZ,
    val hotspotAutoWakeEnabled: Boolean = true,
    val allowHotspotPasswordSharing: Boolean = true,
    val lanHttpPortalEnabled: Boolean = false,
    val autoSwitchSameWifiEnabled: Boolean = true,
    val chatAutoSwitchWifiForFiles: Boolean = true,
    val chatAutoDownloadIncomingFiles: Boolean = true,
    val savedPeers: List<SavedPeerRecord> = emptyList(),
    val mirrorAllNotifications: Boolean = false,
    val notificationFilterMode: NotificationFilterMode = NotificationFilterMode.EXCLUDE_FROM_CHOSEN,
    val installedApps: List<InstalledAppEntry> = emptyList(),
    val isLoadingInstalledApps: Boolean = false,
    val allowedNotificationPackages: Set<String> = emptySet(),
    val hiddenNotificationPackages: Set<String> = emptySet(),
    val mirroredNotifications: List<ControlPacket.MirroredNotificationPacket> = emptyList(),
    val isNotificationListenerConnected: Boolean = false,
    val backpackSpeakerFirewallEnabled: Boolean = true,
    val dismissedPreFlightBanner: Boolean = false,
    val dismissedCommsCapabilityNotice: Boolean = false,
    val dismissedFilesStorageNotice: Boolean = false,
    val dismissedDialerInfoNotice: Boolean = false,
    val dismissedNotificationsInfoNotice: Boolean = false,
    val dismissedAudioInfoNotice: Boolean = false,
    val developerDiagnosticsEnabled: Boolean = false,
    val selectedWorkspacePeerId: String? = null,
    val backpackScopeMode: BackpackScopeMode = BackpackScopeMode.OFF,
    val themeMode: AppThemeMode = AppThemeMode.NIGHT,
    val fontPreset: AppFontPreset = AppFontPreset.PREMIUM,
    val dynamicColor: Boolean = true,
    val materialPalette: MaterialThemePalette = MaterialThemePalette.COBALT_BRIDGE,
    val isCallOverlayDismissed: Boolean = false,
    val isQrCameraScanning: Boolean = false,
    val isQrGroupPreparing: Boolean = false,
    val qrScanStatus: String = "Ready to scan Bridge QR code",
    val qrPreviewFrameBitmap: Bitmap? = null,
    val transportHealth: TransportHealthState = TransportHealthState(),
    val backpackFirewall: BackpackFirewallState = BackpackFirewallState(),
    val audioEngine: AudioEngineState = AudioEngineState(),
    val callBridge: CallBridgeState = CallBridgeState(),
    val headphoneHandoff: HeadphoneHandoffState = HeadphoneHandoffState(),
    val personalData: PersonalDataUiState = PersonalDataUiState(),
    val localPersonalData: PersonalDataUiState = PersonalDataUiState(),
    val fileExplorer: FileExplorerUiState = FileExplorerUiState(),
    val discoveredBtDevices: List<DiscoveredBtDevice> = emptyList(),
    val discoveredLanPeers: List<DiscoveredLanPeer> = emptyList(),
    val discoveredWifiDirectPeers: List<WifiDirectPeerInfo> = emptyList(),
    val selectedPacketKind: PacketSampleKind = PacketSampleKind.CLOCK_PING_PONG,
    val serializedPacketJson: String = "",
    val roundTripVerified: Boolean = true,
    val recentTraffic: List<PacketTrafficEntry> = emptyList(),
    val capabilities: List<CapabilityStatus> = emptyList(),
    val hasCompletedPermissionOnboarding: Boolean = false,
    val pauseForBankingAppsEnabled: Boolean = true,
    val isBankingCapturePaused: Boolean = false,
    val activeBankingAppLabel: String? = null,
    val allowReceiverStudioBroadcast: Boolean = false,
    val requireFileAcceptConfirmation: Boolean = false,
    val autoCopyIncomingOtp: Boolean = true,
    val twoWayNotificationDismissSync: Boolean = true,
    val preferredOutgoingSimSlot: Int = -1,
    val autoPlayOpenGroupAudio: Boolean = true,
    val localSpeakerMonitorEnabled: Boolean = true,
    val localQrPairingPayload: ControlPacket.QrPairingPayload? = null,
    val missingPreConnectItems: List<MissingRequirementItem> = emptyList(),
    val preConnectScope: PreConnectScope? = null,
    val powerTaskGate: PowerTaskGateState = PowerTaskGateState(),
    val osCapabilities: AndroidOsCapabilityReport = AndroidVersionCapabilityGate.evaluateCurrentDevice(),
    val clipboardQuickShare: ClipboardAndQuickShareUiState = ClipboardAndQuickShareUiState(),
    val universalCast: UniversalCastUiState = UniversalCastUiState(),
    val showQuickShareSheet: Boolean = false,
    val pendingOpenStudioTab: Boolean = false,
    val backgroundAutoReconnectDefault: Boolean = true,
    val wakeOnDemandCommandsEnabled: Boolean = true,
    val activityLogEntries: List<ActivityLogEntry> = emptyList(),
    val walkieTalkie: WalkieTalkieUiState = WalkieTalkieUiState(),
    val tempNearby: TempNearbyUiState = TempNearbyUiState(),
    val hasConnectedInSession: Boolean = false,
    val isCastReceiverFullScreenOpen: Boolean = false,
    val isConnectingPeerId: String? = null,
    val audioAccessoryHub: AudioAccessoryHubUiState = AudioAccessoryHubUiState(),
    val remoteScreenHost: RemoteScreenHostUiState = RemoteScreenHostUiState(),
    val remoteScreenViewer: RemoteScreenViewerUiState = RemoteScreenViewerUiState(),
    val desktopPresentation: DesktopPresentationUiState = DesktopPresentationUiState(),
    val desktopWorkspace: DesktopWorkspaceState = DesktopWorkspaceState(),
    val showRemoteHostDialog: Boolean = false,
    val securityTrust: SecurityTrustUiState = SecurityTrustUiState(),
    val offlineMesh: OfflineMeshUiState = OfflineMeshUiState(),
    val securityDialogPeerId: String? = null,
    val showDeviceLatencyTelemetry: Boolean = false,
    val networkTelemetry: NetworkTelemetryDashboardState = NetworkTelemetryDashboardState(),
    val remoteAppCatalog: List<RemoteAppEntry> = emptyList(),
    val announceCallerIdOnReceiver: Boolean = true,
    val announceCallerIdOnHostAccessories: Boolean = true,
    val autoReadIncomingSmsAloud: Boolean = false,
    val isSpeakingVoiceAnnouncement: Boolean = false,
    val activeSpeakingSmsMessageId: Long? = null,
    val deviceChatHub: DeviceChatHubUiState = DeviceChatHubUiState(),
    val pendingRemoteActionRequest: IncomingRemoteActionRequest? = null,
    val studioScannerState: UnifiedStudioScannerState = UnifiedStudioScannerState(),
    val connectAttempt: com.omni.bridge.ConnectAttemptState? = null,
    val discoveryHealth: com.omni.bridge.DiscoveryHealthStatus = com.omni.bridge.DiscoveryHealthStatus(),
    val showAllDiscoveryRoles: Boolean = true,
    val defaultAccessPermissions: com.omni.bridge.PeerAccessPermissions = com.omni.bridge.PeerAccessPermissions()
)
