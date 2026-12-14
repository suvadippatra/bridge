package com.omni.bridge.transport

import com.omni.bridge.StudioGroupSummary
import com.omni.bridge.StudioStreamType
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.cast.DiscoveredCastSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class StudioBroadcastCategory(val label: String) {
    ALL("All"),
    CAST("Cast"),
    AUDIO_CAST("Audio Cast"),
    SYNC_PLAY("Sync Play"),
    GROUP("Group"),
    QUICK_SHARE("Quick Share")
}

enum class BroadcastTrustSource {
    CONNECTED,
    SAVED_PAIRED,
    NEARBY_TEMP
}

enum class BroadcastChannelBadge(val label: String) {
    WIFI_LAN("Wi-Fi"),
    WIFI_DIRECT("Wi-Fi Direct"),
    BLE("BLE"),
    BLUETOOTH("Bluetooth")
}

data class UnifiedBroadcastSource(
    val id: String,
    val title: String,
    val senderName: String,
    val category: StudioBroadcastCategory,
    val trustSource: BroadcastTrustSource,
    val channelBadge: BroadcastChannelBadge,
    val isPasswordProtected: Boolean,
    val signalBars: Int,
    val isConnected: Boolean,
    val subtitleTag: String = "",
    val lastSeenMs: Long = System.currentTimeMillis(),
    val tempBroadcast: DiscoveredTempBroadcast? = null,
    val studioGroup: StudioGroupSummary? = null,
    val castSink: DiscoveredCastSink? = null
)

data class UnifiedStudioScannerState(
    val isScanning: Boolean = false,
    val selectedCategory: StudioBroadcastCategory = StudioBroadcastCategory.ALL,
    val connectedItems: List<UnifiedBroadcastSource> = emptyList(),
    val savedItems: List<UnifiedBroadcastSource> = emptyList(),
    val availableNearbyItems: List<UnifiedBroadcastSource> = emptyList(),
    val lastScanEpochMs: Long = 0L
) {
    val totalCount: Int
        get() = connectedItems.size + savedItems.size + availableNearbyItems.size
}

/**
 * Unifies all Studio broadcast receivers (Cast sinks, Audio Cast, Sync Play, Studio Groups,
 * and Quick Share temp broadcasts) into a single Android Wi-Fi-Settings-style scanner model.
 *
 * Coordinates [RadioLeaseReason.STUDIO_BROADCAST_SCAN] so BLE / Wi-Fi Direct / LAN discovery
 * stops cleanly the instant the user turns scanning off.
 */
class StudioBroadcastDiscoveryCoordinator(
    private val scope: CoroutineScope,
    private val radioLeaseManagerProvider: () -> CollaborativeRadioLeaseManager? = { null },
    private val onStartTempScan: () -> Unit = {},
    private val onStopTempScan: () -> Unit = {},
    private val onStartCastDiscovery: () -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val _state = MutableStateFlow(UnifiedStudioScannerState())
    val state: StateFlow<UnifiedStudioScannerState> = _state.asStateFlow()

    private var latestGroups: List<StudioGroupSummary> = emptyList()
    private var latestTempBroadcasts: List<DiscoveredTempBroadcast> = emptyList()
    private var latestCastSinks: List<DiscoveredCastSink> = emptyList()
    private var latestActiveGroupId: String? = null
    private var latestActiveGuestSessionId: String? = null
    private var latestActiveCastSinkId: String? = null
    private var latestSavedPeerIds: Set<String> = emptySet()

    private var pruneTickerJob: Job? = null

    @Synchronized
    fun setScanning(enabled: Boolean) {
        if (enabled) startScan() else stopScan()
    }

    @Synchronized
    fun startScan() {
        val alreadyScanning = _state.value.isScanning
        if (!alreadyScanning) {
            radioLeaseManagerProvider()?.acquireLease(RadioLeaseReason.STUDIO_BROADCAST_SCAN)
        }
        _state.update { it.copy(isScanning = true, lastScanEpochMs = clockMs()) }
        onStartTempScan()
        onStartCastDiscovery()
        startPruneTickerIfNeeded()
        recomputeLocked()
    }

    @Synchronized
    fun stopScan() {
        val wasScanning = _state.value.isScanning
        pruneTickerJob?.cancel()
        pruneTickerJob = null
        _state.update { it.copy(isScanning = false) }
        onStopTempScan()
        if (wasScanning) {
            radioLeaseManagerProvider()?.releaseLease(RadioLeaseReason.STUDIO_BROADCAST_SCAN)
        }
        recomputeLocked()
    }

    @Synchronized
    fun refreshScan() {
        if (!_state.value.isScanning) {
            startScan()
            return
        }
        _state.update { it.copy(lastScanEpochMs = clockMs()) }
        onStartTempScan()
        onStartCastDiscovery()
        recomputeLocked()
    }

    @Synchronized
    fun selectCategory(category: StudioBroadcastCategory) {
        _state.update { it.copy(selectedCategory = category) }
        recomputeLocked()
    }

    @Synchronized
    fun updateInputs(
        ongoingGroups: List<StudioGroupSummary>,
        tempBroadcasts: List<DiscoveredTempBroadcast>,
        castSinks: List<DiscoveredCastSink>,
        activeGroupId: String?,
        activeGuestSessionId: String?,
        activeCastSinkId: String?,
        savedPeerIds: Set<String>
    ) {
        latestGroups = ongoingGroups
        latestTempBroadcasts = tempBroadcasts
        latestCastSinks = castSinks
        latestActiveGroupId = activeGroupId
        latestActiveGuestSessionId = activeGuestSessionId
        latestActiveCastSinkId = activeCastSinkId
        latestSavedPeerIds = savedPeerIds
        recomputeLocked()
    }

    private fun startPruneTickerIfNeeded() {
        if (pruneTickerJob?.isActive == true) return
        pruneTickerJob = scope.launch(Dispatchers.Default) {
            while (isActive && _state.value.isScanning) {
                delay(PRUNE_TICK_INTERVAL_MS)
                synchronized(this@StudioBroadcastDiscoveryCoordinator) {
                    recomputeLocked()
                }
            }
        }
    }

    private fun recomputeLocked() {
        val cur = _state.value
        val merged = mergeAndRankBroadcasts(
            nowMs = clockMs(),
            isScanning = cur.isScanning,
            selectedCategory = cur.selectedCategory,
            lastScanEpochMs = cur.lastScanEpochMs,
            ongoingGroups = latestGroups,
            tempBroadcasts = latestTempBroadcasts,
            castSinks = latestCastSinks,
            activeGroupId = latestActiveGroupId,
            activeGuestSessionId = latestActiveGuestSessionId,
            activeCastSinkId = latestActiveCastSinkId,
            savedPeerIds = latestSavedPeerIds
        )
        _state.value = merged
    }

    companion object {
        const val STALE_BROADCAST_TIMEOUT_MS = 12_000L
        private const val PRUNE_TICK_INTERVAL_MS = 2_000L

        /**
         * Maps real BLE/Wi-Fi RSSI (dBm) into a 1..4 signal bar strength value.
         */
        fun rssiToSignalBars(rssiDbm: Int): Int = when {
            rssiDbm >= -55 -> 4
            rssiDbm >= -67 -> 3
            rssiDbm >= -79 -> 2
            else -> 1
        }

        fun channelBadgeFromSource(sourceChannel: String): BroadcastChannelBadge {
            val normalized = sourceChannel.uppercase()
            return when {
                normalized.contains("DIRECT") || normalized.contains("P2P") -> BroadcastChannelBadge.WIFI_DIRECT
                normalized.contains("BLE") -> BroadcastChannelBadge.BLE
                normalized.contains("BT") || normalized.contains("BLUETOOTH") -> BroadcastChannelBadge.BLUETOOTH
                else -> BroadcastChannelBadge.WIFI_LAN
            }
        }

        fun mapTempKindToCategory(kind: TempBroadcastKind): StudioBroadcastCategory = when (kind) {
            TempBroadcastKind.CAST_STREAM -> StudioBroadcastCategory.CAST
            TempBroadcastKind.AUDIO_SHARE -> StudioBroadcastCategory.AUDIO_CAST
            TempBroadcastKind.SYNC_PLAY -> StudioBroadcastCategory.SYNC_PLAY
            TempBroadcastKind.STUDIO_GROUP -> StudioBroadcastCategory.GROUP
            TempBroadcastKind.QUICK_SHARE -> StudioBroadcastCategory.QUICK_SHARE
        }

        fun mapGroupStreamTypeToCategory(streamType: StudioStreamType): StudioBroadcastCategory = when (streamType) {
            StudioStreamType.SYSTEM_AUDIO, StudioStreamType.LIVE_MIC -> StudioBroadcastCategory.AUDIO_CAST
            StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO -> StudioBroadcastCategory.SYNC_PLAY
        }

        /**
         * Pure deterministic merger, deduplicator, category filter, and staleness pruner.
         */
        fun mergeAndRankBroadcasts(
            nowMs: Long,
            isScanning: Boolean,
            selectedCategory: StudioBroadcastCategory,
            lastScanEpochMs: Long = 0L,
            ongoingGroups: List<StudioGroupSummary>,
            tempBroadcasts: List<DiscoveredTempBroadcast>,
            castSinks: List<DiscoveredCastSink>,
            activeGroupId: String?,
            activeGuestSessionId: String?,
            activeCastSinkId: String?,
            savedPeerIds: Set<String>,
            staleTimeoutMs: Long = STALE_BROADCAST_TIMEOUT_MS
        ): UnifiedStudioScannerState {
            val dedupMap = LinkedHashMap<String, UnifiedBroadcastSource>()

            fun upsert(candidate: UnifiedBroadcastSource) {
                val key = "${candidate.id}::${candidate.category.name}"
                val existing = dedupMap[key]
                if (existing == null || shouldReplace(existing, candidate)) {
                    dedupMap[key] = candidate
                }
            }

            // 1. Paired ongoing Studio Groups (Sync Play / Audio Cast / Group)
            ongoingGroups.forEach { group ->
                val isConnected = group.isJoinedOrHostedByMe ||
                    (!activeGroupId.isNullOrBlank() && group.groupId == activeGroupId)
                val category = if (group.activeMemberCount > 1) {
                    StudioBroadcastCategory.GROUP
                } else {
                    mapGroupStreamTypeToCategory(group.streamType)
                }
                val trust = when {
                    isConnected -> BroadcastTrustSource.CONNECTED
                    savedPeerIds.contains(group.hostDeviceId) -> BroadcastTrustSource.SAVED_PAIRED
                    else -> BroadcastTrustSource.SAVED_PAIRED
                }
                upsert(
                    UnifiedBroadcastSource(
                        id = "group:${group.groupId}",
                        title = group.groupName.ifBlank { group.mediaTitle?.takeIf { it.isNotBlank() } ?: "Studio Group" },
                        senderName = group.hostName.ifBlank { "Paired Device" },
                        category = category,
                        trustSource = trust,
                        channelBadge = BroadcastChannelBadge.WIFI_LAN,
                        isPasswordProtected = group.isPasswordProtected,
                        signalBars = 4,
                        isConnected = isConnected,
                        subtitleTag = "${group.activeMemberCount} active",
                        lastSeenMs = lastScanEpochMs,
                        studioGroup = group
                    )
                )
            }

            // 2. Temp Nearby Broadcasts (BLE + Wi-Fi Direct + LAN multicast) with 12s stale pruning
            tempBroadcasts.forEach { temp ->
                val isConnected = !activeGuestSessionId.isNullOrBlank() && temp.sessionId == activeGuestSessionId
                val ageMs = nowMs - temp.lastSeenMs
                if (!isConnected && ageMs > staleTimeoutMs) {
                    return@forEach
                }
                val category = mapTempKindToCategory(temp.kind)
                val isSaved = savedPeerIds.contains(temp.senderDeviceId)
                val trust = when {
                    isConnected -> BroadcastTrustSource.CONNECTED
                    isSaved -> BroadcastTrustSource.SAVED_PAIRED
                    else -> BroadcastTrustSource.NEARBY_TEMP
                }
                upsert(
                    UnifiedBroadcastSource(
                        id = "temp:${temp.sessionId}",
                        title = temp.title.ifBlank { temp.kind.label },
                        senderName = temp.senderName.ifBlank { "Nearby Device" },
                        category = category,
                        trustSource = trust,
                        channelBadge = channelBadgeFromSource(temp.sourceChannel),
                        isPasswordProtected = temp.requiresPasscode,
                        signalBars = rssiToSignalBars(temp.rssiDbm),
                        isConnected = isConnected,
                        subtitleTag = if (temp.memberCount > 1) "${temp.memberCount} joined" else "",
                        lastSeenMs = temp.lastSeenMs,
                        tempBroadcast = temp
                    )
                )
            }

            // 3. Discovered Cast Display Sinks (Google Cast V2, Miracast WFD, Bridge Direct)
            castSinks.forEach { sink ->
                val isConnected = !activeCastSinkId.isNullOrBlank() && sink.id == activeCastSinkId
                val channel = when (sink.protocol) {
                    CastProtocolType.MIRACAST_WFD -> BroadcastChannelBadge.WIFI_DIRECT
                    CastProtocolType.GOOGLE_CAST, CastProtocolType.BRIDGE_DIRECT -> BroadcastChannelBadge.WIFI_LAN
                }
                val isSaved = savedPeerIds.any { it.equals(sink.id, ignoreCase = true) }
                val trust = when {
                    isConnected -> BroadcastTrustSource.CONNECTED
                    isSaved -> BroadcastTrustSource.SAVED_PAIRED
                    else -> BroadcastTrustSource.NEARBY_TEMP
                }
                upsert(
                    UnifiedBroadcastSource(
                        id = "cast:${sink.id}",
                        title = sink.friendlyName.ifBlank { sink.ipAddress },
                        senderName = sink.protocol.label,
                        category = StudioBroadcastCategory.CAST,
                        trustSource = trust,
                        channelBadge = channel,
                        isPasswordProtected = false,
                        signalBars = 4,
                        isConnected = isConnected,
                        subtitleTag = sink.ipAddress,
                        lastSeenMs = lastScanEpochMs,
                        castSink = sink
                    )
                )
            }

            val filtered = dedupMap.values.filter { item ->
                selectedCategory == StudioBroadcastCategory.ALL || item.category == selectedCategory
            }

            val comparator = compareByDescending<UnifiedBroadcastSource> { it.signalBars }
                .thenBy { it.title.lowercase() }

            return UnifiedStudioScannerState(
                isScanning = isScanning,
                selectedCategory = selectedCategory,
                connectedItems = filtered.filter { it.trustSource == BroadcastTrustSource.CONNECTED }.sortedWith(comparator),
                savedItems = filtered.filter { it.trustSource == BroadcastTrustSource.SAVED_PAIRED }.sortedWith(comparator),
                availableNearbyItems = filtered.filter { it.trustSource == BroadcastTrustSource.NEARBY_TEMP }.sortedWith(comparator),
                lastScanEpochMs = lastScanEpochMs
            )
        }

        private fun shouldReplace(
            existing: UnifiedBroadcastSource,
            candidate: UnifiedBroadcastSource
        ): Boolean {
            if (candidate.isConnected && !existing.isConnected) return true
            if (!candidate.isConnected && existing.isConnected) return false
            if (candidate.trustSource.ordinal < existing.trustSource.ordinal) return true
            if (candidate.trustSource.ordinal > existing.trustSource.ordinal) return false
            return candidate.signalBars > existing.signalBars
        }
    }
}
