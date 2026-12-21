package com.omni.bridge.transport

import android.net.ConnectivityManager
import com.omni.bridge.DiscoveryHealthStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single owner coordinating shared Android radio resources between permanent Pairing
 * and Quick Share / Temp Nearby so concurrent advertising, scans, Wi-Fi Direct calls,
 * and `bindProcessToNetwork(null)` teardowns do not stomp on each other.
 */
class UnifiedDiscoveryArbiter {

    private val _health = MutableStateFlow(DiscoveryHealthStatus())
    val health: StateFlow<DiscoveryHealthStatus> = _health.asStateFlow()

    private val activeNetworkLeases = ConcurrentHashMap.newKeySet<String>()
    private val bleAdvertiserPausedForQuickShare = AtomicBoolean(false)
    private val activeConnectRadioLease = AtomicBoolean(false)

    @Volatile
    private var pauseBridgeBleCallback: (() -> Unit)? = null

    @Volatile
    private var resumeBridgeBleCallback: (() -> Unit)? = null

    fun registerBridgeBleHooks(
        onPauseForQuickShare: () -> Unit,
        onResumeAfterQuickShare: () -> Unit
    ) {
        pauseBridgeBleCallback = onPauseForQuickShare
        resumeBridgeBleCallback = onResumeAfterQuickShare
    }

    /**
     * Called once only if Quick Share hits `ADVERTISE_FAILED_TOO_MANY_ADVERTISERS`.
     * Avoids tight stop/start time-slicing loops that trigger OEM BLE rate limits.
     */
    fun yieldBleSlotToQuickShare(): Boolean {
        if (bleAdvertiserPausedForQuickShare.compareAndSet(false, true)) {
            runCatching { pauseBridgeBleCallback?.invoke() }
            return true
        }
        return false
    }

    fun releaseBleSlotFromQuickShare() {
        if (bleAdvertiserPausedForQuickShare.compareAndSet(true, false)) {
            runCatching { resumeBridgeBleCallback?.invoke() }
        }
    }

    fun setConnectRadioLease(active: Boolean) {
        activeConnectRadioLease.set(active)
    }

    fun isConnectRadioLeaseActive(): Boolean = activeConnectRadioLease.get()

    fun acquireNetworkBindingLease(leaseId: String) {
        if (leaseId.isNotBlank()) activeNetworkLeases.add(leaseId)
    }

    /**
     * Releases a scoped Wi-Fi Direct / hotspot binding lease and clears the process-wide
     * network binding only when NO other active session still holds a lease.
     */
    fun releaseNetworkBindingLease(leaseId: String, connectivityManager: ConnectivityManager?): Boolean {
        if (leaseId.isNotBlank()) {
            activeNetworkLeases.remove(leaseId)
        }
        if (activeNetworkLeases.isEmpty()) {
            runCatching { connectivityManager?.bindProcessToNetwork(null) }
            return true
        }
        return false
    }

    fun activeNetworkLeaseCount(): Int = activeNetworkLeases.size

    fun canClearGlobalNetworkBinding(): Boolean = activeNetworkLeases.isEmpty()

    fun updateBleAdvertiseHealth(
        supported: Boolean = _health.value.bleAdvertiseSupported,
        permissionGranted: Boolean = _health.value.bleAdvertisePermissionGranted,
        error: String?
    ) {
        _health.update {
            it.copy(
                bleAdvertiseSupported = supported,
                bleAdvertisePermissionGranted = permissionGranted,
                bleAdvertiseError = error
            )
        }
    }

    fun updateBtDiscoverable(discoverable: Boolean) {
        _health.update { it.copy(isBtDiscoverable = discoverable) }
    }

    fun updateNsdHealth(healthy: Boolean, error: String? = null) {
        _health.update { it.copy(nsdHealthy = healthy, nsdError = error) }
    }

    fun updateWifiDirectError(error: String?) {
        _health.update { it.copy(wifiDirectError = error) }
    }

    fun markRefreshed(timestampMs: Long = System.currentTimeMillis()) {
        _health.update { it.copy(lastRefreshAtMs = timestampMs) }
    }
}
