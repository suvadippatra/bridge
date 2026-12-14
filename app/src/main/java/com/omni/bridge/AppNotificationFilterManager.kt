package com.omni.bridge

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.data.BridgeSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class InstalledAppEntry(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean
)

/**
 * Manages Host-side app selection for opt-in Notification Mirroring
 * (Choose Apps, Exclude from Chosen, or Paused + instant search) and
 * Receiver-side mirrored notification history with dismiss/reply tracking.
 */
class AppNotificationFilterManager(
    private val context: Context,
    private val settingsStore: BridgeSettingsStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _installedApps = MutableStateFlow<List<InstalledAppEntry>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppEntry>> = _installedApps.asStateFlow()

    private val _isLoadingApps = MutableStateFlow(false)
    val isLoadingApps: StateFlow<Boolean> = _isLoadingApps.asStateFlow()

    private val _mirroredNotifications =
        MutableStateFlow<List<ControlPacket.MirroredNotificationPacket>>(emptyList())
    val mirroredNotifications: StateFlow<List<ControlPacket.MirroredNotificationPacket>> =
        _mirroredNotifications.asStateFlow()

    val filterMode: StateFlow<NotificationFilterMode> = settingsStore.notificationFilterMode
    val allowedPackages: StateFlow<Set<String>> = settingsStore.allowedNotificationPackages
    val hiddenPackages: StateFlow<Set<String>> = settingsStore.hiddenNotificationPackages

    @Volatile
    private var cachedLocalApps: List<InstalledAppEntry> = emptyList()

    fun loadInstalledApps(forceRefresh: Boolean = false) {
        if (_isLoadingApps.value) return
        if (!forceRefresh && _installedApps.value.isNotEmpty()) return
        _isLoadingApps.value = true
        scope.launch {
            val loaded = queryInstalledAppsSync(forceRefresh = forceRefresh)
            _installedApps.value = loaded
            _isLoadingApps.value = false
        }
    }

    fun queryInstalledAppsSync(forceRefresh: Boolean = false): List<InstalledAppEntry> {
        if (!forceRefresh && cachedLocalApps.isNotEmpty()) {
            return cachedLocalApps
        }
        val pm = context.packageManager
        val ownPackage = context.packageName
        val apps = runCatching {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0)
        }.getOrDefault(emptyList())

        val resolved = apps
            .asSequence()
            .filter { it.packageName != ownPackage }
            .map { info ->
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                val label = runCatching { pm.getApplicationLabel(info).toString() }
                    .getOrDefault(info.packageName)
                    .trim()
                    .ifEmpty { info.packageName }
                InstalledAppEntry(
                    packageName = info.packageName,
                    appName = label,
                    isSystemApp = isSystem
                )
            }
            .sortedBy { it.appName.lowercase() }
            .toList()
        cachedLocalApps = resolved
        if (_installedApps.value.isEmpty() || forceRefresh) {
            _installedApps.value = resolved
        }
        return resolved
    }

    fun filterApps(
        query: String,
        includeSystemApps: Boolean = false
    ): List<InstalledAppEntry> {
        val cleanQuery = query.trim().lowercase()
        return _installedApps.value.filter { app ->
            val matchesType = includeSystemApps ||
                !app.isSystemApp ||
                settingsStore.allowedNotificationPackages.value.contains(app.packageName) ||
                settingsStore.hiddenNotificationPackages.value.contains(app.packageName) ||
                cleanQuery.isNotEmpty()
            val matchesQuery = cleanQuery.isEmpty() ||
                app.appName.lowercase().contains(cleanQuery) ||
                app.packageName.lowercase().contains(cleanQuery)
            matchesType && matchesQuery
        }
    }

    fun setFilterMode(mode: NotificationFilterMode) {
        settingsStore.setNotificationFilterMode(mode)
    }

    fun setAppAllowed(packageName: String, allowed: Boolean) {
        settingsStore.setAppAllowedForMirroring(packageName, allowed)
    }

    fun setAppExcluded(packageName: String, excluded: Boolean) {
        settingsStore.setAppExcludedFromMirroring(packageName, excluded)
    }

    fun shouldForwardNotification(packageName: String): Boolean {
        return settingsStore.isNotificationAllowed(packageName)
    }

    fun onRemoteNotificationReceived(
        packet: ControlPacket.MirroredNotificationPacket,
        fallbackDeviceId: String = ""
    ) {
        val resolvedSource = packet.sourceDeviceId.ifBlank { fallbackDeviceId }
        val normalized = if (packet.sourceDeviceId == resolvedSource) {
            packet
        } else {
            packet.copy(sourceDeviceId = resolvedSource)
        }
        val current = _mirroredNotifications.value.toMutableList()
        if (normalized.isRemoved) {
            _mirroredNotifications.value = current.filterNot { it.notifKey == normalized.notifKey }
            return
        }
        val idx = current.indexOfFirst { it.notifKey == normalized.notifKey }
        if (idx >= 0) {
            current[idx] = normalized
        } else {
            current.add(0, normalized)
        }
        _mirroredNotifications.value = current
            .sortedByDescending { it.timestamp }
            .take(MAX_MIRRORED_NOTIFICATIONS)
    }

    fun removeLocalNotification(notifKey: String) {
        _mirroredNotifications.value = _mirroredNotifications.value.filterNot {
            it.notifKey == notifKey
        }
    }

    fun clearMirroredNotifications() {
        _mirroredNotifications.value = emptyList()
    }

    fun clearNotificationsForPeer(peerId: String) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        _mirroredNotifications.value = _mirroredNotifications.value.filterNot {
            it.sourceDeviceId.equals(cleanId, ignoreCase = true)
        }
    }

    fun notificationsForPeer(peerId: String): List<ControlPacket.MirroredNotificationPacket> {
        val list = _mirroredNotifications.value
        if (peerId.isBlank()) return list
        return list.filter { it.sourceDeviceId.isBlank() || it.sourceDeviceId == peerId }
    }

    fun destroy() {
        scope.cancel()
    }

    companion object {
        private const val MAX_MIRRORED_NOTIFICATIONS = 100
    }
}
