package com.omni.bridge.transport

import com.omni.bridge.TransportType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

enum class RadioLeaseReason(
    val requiresWifiDataPlane: Boolean,
    val requiresActiveDiscovery: Boolean
) {
    MANUAL_WIFI_MODE(requiresWifiDataPlane = true, requiresActiveDiscovery = false),
    CHAT_FILE_TRANSFER(requiresWifiDataPlane = true, requiresActiveDiscovery = false),
    FILE_EXPLORER(requiresWifiDataPlane = true, requiresActiveDiscovery = false),
    AUDIO_STREAM(requiresWifiDataPlane = true, requiresActiveDiscovery = false),
    CAST_SESSION(requiresWifiDataPlane = true, requiresActiveDiscovery = false),
    REMOTE_SCREEN(requiresWifiDataPlane = true, requiresActiveDiscovery = false),
    TEMP_BROADCAST(requiresWifiDataPlane = true, requiresActiveDiscovery = true),
    STUDIO_BROADCAST_SCAN(requiresWifiDataPlane = false, requiresActiveDiscovery = true),
    ACTIVE_DEVICE_SCAN(requiresWifiDataPlane = false, requiresActiveDiscovery = true)
}

data class RadioLeaseSnapshot(
    val activeLeases: Set<RadioLeaseReason> = emptySet(),
    val initialTransportByPeer: Map<String, TransportType> = emptyMap(),
    val isWifiLeaseActive: Boolean = false,
    val isDiscoveryLeaseActive: Boolean = false
)

data class LeaseReleaseOutcome(
    val shouldStopWifiDirectSearch: Boolean,
    val shouldQuiesceLanDiscovery: Boolean,
    val peerToRevert: String? = null,
    val revertToTransport: TransportType? = null
)

/**
 * Central Collaborative Radio Lease Coordinator for Bridge.
 *
 * Ensures high-power radios (Wi-Fi Direct peer discovery, LAN UDP/mDNS discovery beacons,
 * temporary Wi-Fi data links, and background HTTP servers) only stay active while at least
 * one subsystem holds a lease. When a transient task such as Chat File Transfer completes,
 * any peer that started on low-power Bluetooth immediately reverts to its initial transport
 * mode and idle Wi-Fi Direct search stops cleanly—without interrupting other active leases.
 */
class CollaborativeRadioLeaseManager(
    private val onStopIdleWifiDirectSearch: () -> Unit = {},
    private val onQuiesceIdleLanDiscovery: () -> Unit = {},
    private val onResumeDiscovery: () -> Unit = {},
    private val onRevertPeerToInitialTransport: (peerId: String, initialTransport: TransportType) -> Unit = { _, _ -> }
) {
    private val leaseRefCounts = ConcurrentHashMap<RadioLeaseReason, Int>()
    private val initialTransportByPeer = ConcurrentHashMap<String, TransportType>()
    private val escalatedPeersByReason = ConcurrentHashMap<RadioLeaseReason, MutableSet<String>>()

    private val _snapshot = MutableStateFlow(RadioLeaseSnapshot())
    val snapshot: StateFlow<RadioLeaseSnapshot> = _snapshot.asStateFlow()

    @Synchronized
    fun acquireLease(
        reason: RadioLeaseReason,
        peerId: String? = null,
        initialTransport: TransportType? = null
    ) {
        val wasDiscovering = hasActiveDiscoveryLease()
        leaseRefCounts[reason] = (leaseRefCounts[reason] ?: 0) + 1

        val cleanPeerId = peerId?.trim().orEmpty()
        if (cleanPeerId.isNotEmpty()) {
            escalatedPeersByReason.getOrPut(reason) { LinkedHashSet() }.add(cleanPeerId)
            if (initialTransport != null && initialTransport != TransportType.NONE) {
                initialTransportByPeer.putIfAbsent(cleanPeerId, initialTransport)
            }
        }
        publishSnapshot()

        if (!wasDiscovering && reason.requiresActiveDiscovery) {
            onResumeDiscovery()
        }
    }

    @Synchronized
    fun recordInitialTransportIfAbsent(peerId: String, transport: TransportType) {
        val clean = peerId.trim()
        if (clean.isEmpty() || transport == TransportType.NONE) return
        initialTransportByPeer.putIfAbsent(clean, transport)
        publishSnapshot()
    }

    @Synchronized
    fun clearInitialTransport(peerId: String) {
        val clean = peerId.trim()
        if (clean.isEmpty()) return
        initialTransportByPeer.remove(clean)
        publishSnapshot()
    }

    @Synchronized
    fun getInitialTransport(peerId: String): TransportType? {
        return initialTransportByPeer[peerId.trim()]
    }

    @Synchronized
    fun releaseLease(
        reason: RadioLeaseReason,
        peerId: String? = null
    ): LeaseReleaseOutcome {
        val current = leaseRefCounts[reason] ?: 0
        if (current <= 1) {
            leaseRefCounts.remove(reason)
        } else {
            leaseRefCounts[reason] = current - 1
        }

        val cleanPeerId = peerId?.trim().orEmpty()
        if (cleanPeerId.isNotEmpty()) {
            escalatedPeersByReason[reason]?.remove(cleanPeerId)
        } else if (!leaseRefCounts.containsKey(reason)) {
            escalatedPeersByReason.remove(reason)
        }

        val stillNeedsWifi = hasActiveWifiDataLease()
        val stillNeedsDiscovery = hasActiveDiscoveryLease()

        var peerToRevert: String? = null
        var revertTransport: TransportType? = null

        if (!stillNeedsWifi && cleanPeerId.isNotEmpty()) {
            val initial = initialTransportByPeer.remove(cleanPeerId)
            if (initial != null && isLowPowerBluetoothTransport(initial)) {
                peerToRevert = cleanPeerId
                revertTransport = initial
            }
        }

        publishSnapshot()

        val shouldStopWifiDirectSearch = !stillNeedsDiscovery && !stillNeedsWifi
        val shouldQuiesceLan = !stillNeedsDiscovery

        if (shouldStopWifiDirectSearch) {
            onStopIdleWifiDirectSearch()
        }
        if (shouldQuiesceLan) {
            onQuiesceIdleLanDiscovery()
        }
        if (peerToRevert != null && revertTransport != null) {
            onRevertPeerToInitialTransport(peerToRevert, revertTransport)
        }

        return LeaseReleaseOutcome(
            shouldStopWifiDirectSearch = shouldStopWifiDirectSearch,
            shouldQuiesceLanDiscovery = shouldQuiesceLan,
            peerToRevert = peerToRevert,
            revertToTransport = revertTransport
        )
    }

    @Synchronized
    fun releaseAllLeasesForReason(reason: RadioLeaseReason): LeaseReleaseOutcome {
        leaseRefCounts.remove(reason)
        val trackedPeer = escalatedPeersByReason.remove(reason)?.firstOrNull()
        val stillNeedsWifi = hasActiveWifiDataLease()
        val stillNeedsDiscovery = hasActiveDiscoveryLease()
        var peerToRevert: String? = null
        var revertTransport: TransportType? = null
        if (!stillNeedsWifi && !trackedPeer.isNullOrBlank()) {
            val initial = initialTransportByPeer.remove(trackedPeer)
            if (initial != null && isLowPowerBluetoothTransport(initial)) {
                peerToRevert = trackedPeer
                revertTransport = initial
            }
        }
        publishSnapshot()
        val shouldStopWfd = !stillNeedsDiscovery && !stillNeedsWifi
        val shouldQuiesceLan = !stillNeedsDiscovery
        if (shouldStopWfd) onStopIdleWifiDirectSearch()
        if (shouldQuiesceLan) onQuiesceIdleLanDiscovery()
        if (peerToRevert != null && revertTransport != null) {
            onRevertPeerToInitialTransport(peerToRevert, revertTransport)
        }
        return LeaseReleaseOutcome(
            shouldStopWifiDirectSearch = shouldStopWfd,
            shouldQuiesceLanDiscovery = shouldQuiesceLan,
            peerToRevert = peerToRevert,
            revertToTransport = revertTransport
        )
    }

    @Synchronized
    fun hasActiveWifiDataLease(): Boolean {
        return leaseRefCounts.entries.any { (reason, count) ->
            count > 0 && reason.requiresWifiDataPlane
        }
    }

    @Synchronized
    fun hasActiveDiscoveryLease(): Boolean {
        return leaseRefCounts.entries.any { (reason, count) ->
            count > 0 && reason.requiresActiveDiscovery
        }
    }

    @Synchronized
    fun activeLeaseReasons(): Set<RadioLeaseReason> {
        return leaseRefCounts.entries.filter { it.value > 0 }.map { it.key }.toSet()
    }

    private fun isLowPowerBluetoothTransport(type: TransportType): Boolean {
        return type == TransportType.BLUETOOTH_RFCOMM || type == TransportType.BLE_GATT
    }

    private fun publishSnapshot() {
        val active = leaseRefCounts.entries.filter { it.value > 0 }.map { it.key }.toSet()
        _snapshot.value = RadioLeaseSnapshot(
            activeLeases = active,
            initialTransportByPeer = HashMap(initialTransportByPeer),
            isWifiLeaseActive = active.any { it.requiresWifiDataPlane },
            isDiscoveryLeaseActive = active.any { it.requiresActiveDiscovery }
        )
    }
}
