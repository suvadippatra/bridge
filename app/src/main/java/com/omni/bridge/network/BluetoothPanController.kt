package com.omni.bridge.network

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.reflect.Method

/**
 * Controller for Bluetooth PAN (Personal Area Network, profile `5`) tethering and client connections.
 *
 * Uses [BluetoothAdapter.getProfileProxy] with [PROFILE_PAN] (`5`) and reflection against the
 * system `BluetoothPan` proxy so both Host (`setBluetoothTethering`) and Client (`connect` /
 * `disconnect`) flows work across Android 8.0–15 without requiring hidden-API compile stubs.
 */
class BluetoothPanController(context: Context) {

    private val appContext: Context = context.applicationContext
    private val bluetoothAdapter: BluetoothAdapter? =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter

    @Volatile
    private var panProxy: BluetoothProfile? = null

    @Volatile
    private var pendingProxyDeferred: CompletableDeferred<BluetoothProfile?>? = null

    private val _isProxyReady = MutableStateFlow(false)
    val isProxyReady: StateFlow<Boolean> = _isProxyReady.asStateFlow()

    private val _isTetheringEnabled = MutableStateFlow(false)
    val isTetheringEnabled: StateFlow<Boolean> = _isTetheringEnabled.asStateFlow()

    private val _connectedDevices = MutableStateFlow<List<BluetoothDevice>>(emptyList())
    val connectedDevices: StateFlow<List<BluetoothDevice>> = _connectedDevices.asStateFlow()

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != PROFILE_PAN) return
            panProxy = proxy
            _isProxyReady.value = true
            _isTetheringEnabled.value = readTetheringState(proxy)
            refreshConnectedDevices(proxy)
            pendingProxyDeferred?.complete(proxy)
            pendingProxyDeferred = null
            Log.i(TAG, "Bluetooth PAN profile proxy connected (tethering=${_isTetheringEnabled.value})")
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != PROFILE_PAN) return
            panProxy = null
            _isProxyReady.value = false
            _isTetheringEnabled.value = false
            _connectedDevices.value = emptyList()
            Log.i(TAG, "Bluetooth PAN profile proxy disconnected")
        }
    }

    /**
     * Requests the [BluetoothProfile] proxy for [PROFILE_PAN] (`5`) if not already connected.
     */
    @SuppressLint("MissingPermission")
    fun ensureProxy(): Boolean {
        if (panProxy != null) return true
        val adapter = bluetoothAdapter ?: return false
        if (!adapter.isEnabled) return false
        if (pendingProxyDeferred == null) {
            pendingProxyDeferred = CompletableDeferred()
        }
        return runCatching {
            adapter.getProfileProxy(appContext, serviceListener, PROFILE_PAN)
        }.getOrElse { e ->
            Log.w(TAG, "getProfileProxy(PAN) failed: ${e.message}")
            pendingProxyDeferred?.complete(null)
            pendingProxyDeferred = null
            false
        }
    }

    /**
     * Suspends until the PAN profile proxy is ready or [timeoutMs] elapses.
     */
    suspend fun awaitProxy(timeoutMs: Long = 3_000L): BluetoothProfile? {
        panProxy?.let { return it }
        if (!ensureProxy()) return null
        val deferred = pendingProxyDeferred ?: return panProxy
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: panProxy
    }

    /**
     * Host-side: enables or disables Bluetooth PAN tethering (`BluetoothPan.setBluetoothTethering`).
     */
    @SuppressLint("MissingPermission")
    fun setBluetoothTethering(enabled: Boolean): Boolean {
        val proxy = panProxy ?: run {
            ensureProxy()
            return false
        }
        return invokeBooleanMethod(proxy, "setBluetoothTethering", arrayOf(Boolean::class.javaPrimitiveType!!), arrayOf(enabled))
            .also { ok ->
                if (ok) {
                    _isTetheringEnabled.value = enabled
                } else {
                    _isTetheringEnabled.value = readTetheringState(proxy)
                }
            }
    }

    /**
     * Suspend variant that awaits the PAN proxy before toggling Bluetooth tethering.
     */
    suspend fun setBluetoothTetheringAsync(enabled: Boolean, timeoutMs: Long = 3_000L): Boolean {
        val proxy = awaitProxy(timeoutMs) ?: return false
        return invokeBooleanMethod(proxy, "setBluetoothTethering", arrayOf(Boolean::class.javaPrimitiveType!!), arrayOf(enabled))
            .also { ok ->
                _isTetheringEnabled.value = if (ok) enabled else readTetheringState(proxy)
            }
    }

    /**
     * Client-side: initiates a PAN connection to [device].
     */
    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice): Boolean {
        val proxy = panProxy ?: run {
            ensureProxy()
            return false
        }
        val started = invokeBooleanMethod(proxy, "connect", arrayOf(BluetoothDevice::class.java), arrayOf(device))
        refreshConnectedDevices(proxy)
        return started
    }

    /**
     * Client-side: disconnects an active PAN connection to [device].
     */
    @SuppressLint("MissingPermission")
    fun disconnect(device: BluetoothDevice): Boolean {
        val proxy = panProxy ?: return false
        val stopped = invokeBooleanMethod(proxy, "disconnect", arrayOf(BluetoothDevice::class.java), arrayOf(device))
        refreshConnectedDevices(proxy)
        return stopped
    }

    @SuppressLint("MissingPermission")
    fun getConnectionState(device: BluetoothDevice): Int {
        val proxy = panProxy ?: return BluetoothProfile.STATE_DISCONNECTED
        return runCatching { proxy.getConnectionState(device) }
            .getOrDefault(BluetoothProfile.STATE_DISCONNECTED)
    }

    @SuppressLint("MissingPermission")
    fun refreshConnectedDevices(proxy: BluetoothProfile? = panProxy): List<BluetoothDevice> {
        val activeProxy = proxy ?: return emptyList()
        val devices = runCatching { activeProxy.connectedDevices }.getOrDefault(emptyList())
        _connectedDevices.value = devices
        return devices
    }

    fun release() {
        val proxy = panProxy
        panProxy = null
        _isProxyReady.value = false
        _isTetheringEnabled.value = false
        _connectedDevices.value = emptyList()
        pendingProxyDeferred?.cancel()
        pendingProxyDeferred = null
        if (proxy != null) {
            runCatching { bluetoothAdapter?.closeProfileProxy(PROFILE_PAN, proxy) }
        }
    }

    private fun readTetheringState(proxy: BluetoothProfile): Boolean {
        return runCatching {
            val method = findMethod(proxy.javaClass, "isTetheringOn") ?: return false
            (method.invoke(proxy) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun invokeBooleanMethod(
        target: Any,
        methodName: String,
        paramTypes: Array<Class<*>>,
        args: Array<Any>
    ): Boolean {
        return runCatching {
            val method = findMethod(target.javaClass, methodName, *paramTypes) ?: return false
            when (val result = method.invoke(target, *args)) {
                is Boolean -> result
                else -> true // Void methods like setBluetoothTethering(boolean) return null on success
            }
        }.getOrElse { e ->
            Log.w(TAG, "BluetoothPan.$methodName failed: ${e.message}")
            false
        }
    }

    private fun findMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        return runCatching {
            clazz.getMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "BluetoothPanController"
        const val PROFILE_PAN = 5
    }
}
