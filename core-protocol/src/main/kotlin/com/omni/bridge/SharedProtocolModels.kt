package com.omni.bridge

import kotlinx.serialization.Serializable

data class WifiDirectStatus(
    val isSupported: Boolean = false,
    val isP2pEnabled: Boolean = false,
    val isGroupFormed: Boolean = false,
    val isGroupOwner: Boolean = false,
    val groupOwnerIp: String? = null,
    val groupNetworkName: String? = null,
    val discoveredPeerCount: Int = 0
)

data class HotspotWakeState(
    val isActive: Boolean = false,
    val isSystemTetheredHotspot: Boolean = false,
    val activeBand: HotspotBand = HotspotBand.BAND_5GHZ,
    val ssid: String? = null,
    val passphrase: String? = null,
    val isClientBoundToRemoteHotspot: Boolean = false,
    val boundRemoteHotspotSsid: String? = null,
    val boundRemoteTargetIp: String? = null,
    val needsHotspotPasswordFromHost: Boolean = false,
    val pendingRemoteHotspotSsid: String? = null,
    val pendingRemoteHotspotIp: String? = null,
    val hotspotPasswordDenialReason: String? = null,
    val isInternetProxyRunning: Boolean = true,
    val proxyPort: Int = 45458,
    val isTransitioning: Boolean = false,
    val statusNote: String = "Standby"
)

@Serializable
data class RemoteFileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: Long,
    val mimeType: String,
    val childCount: Int = 0,
    val bucketName: String = "",
    val sealedResourceToken: String = "",
    val sealedThumbnailToken: String = ""
)

@Serializable
data class RemoteDirectoryListing(
    val currentPath: String,
    val parentPath: String?,
    val freeSpaceBytes: Long,
    val totalSpaceBytes: Long,
    val entries: List<RemoteFileEntry>,
    val mediaRevision: String = ""
)

enum class AudioTransportMode {
    IDLE,
    WIFI_UDP_PCM48,
    BLUETOOTH_RFCOMM_MONO16
}
