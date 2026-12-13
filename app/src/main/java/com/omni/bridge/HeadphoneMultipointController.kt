package com.omni.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.lang.reflect.InvocationTargetException

enum class HeadphoneHandoffPhase {
    IDLE,
    RELEASING_COMPANION,
    CONNECTING_SIM_HOST,
    IN_CALL_ON_SIM_HOST,
    RELEASING_SIM_HOST,
    RESTORING_COMPANION
}

data class BondedHeadphoneItem(
    val name: String,
    val macAddress: String,
    val isConnected: Boolean
)

data class HeadphoneHandoffState(
    val routingMode: HeadphoneRoutingMode = HeadphoneRoutingMode.MULTIPOINT,
    val phase: HeadphoneHandoffPhase = HeadphoneHandoffPhase.IDLE,
    val targetHeadphoneMac: String? = null,
    val targetHeadphoneName: String? = null,
    val bondedHeadphones: List<BondedHeadphoneItem> = emptyList(),
    val isA2dpProxyReady: Boolean = false,
    val isHeadsetProxyReady: Boolean = false,
    val usedFallbackRouting: Boolean = false,
    val lastHandoffNote: String = "Multipoint Mode active (zero-latency OS HFP takeover)"
) {
    val bondedAudioDevices: List<BondedHeadphoneItem>
        get() = bondedHeadphones
}

/**
 * Dual-Mode Bluetooth Headphone Controller supporting:
 * - **Mode A — Multipoint Mode (Default)**:
 *   Leaves Bluetooth A2DP/HFP connected to both the bagged SIM Host and the Secondary Hand Phone
 *   simultaneously so the headphone firmware automatically prioritizes SIM Host HFP when a call is answered.
 * - **Mode B — Single-Point Auto-Handover Bypass**:
 *   For older/budget TWS earbuds that can only connect to 1 device at a time:
 *   1. On incoming `RINGING` or outgoing `DIALING`:
 *      - The Secondary (Hand) Phone disconnects its `BluetoothA2dp` and `BluetoothHeadset` profiles
 *        for the saved headphone MAC and sends [ControlPacket.HeadsetHandoffCommand] (`CONNECT_FOR_CALL`).
 *      - The bagged SIM Host immediately connects `BluetoothHeadset` and `BluetoothA2dp` to grab call audio.
 *   2. On `DISCONNECTED` (Call Ended):
 *      - The bagged SIM Host disconnects the headphone and sends `RESTORE_COMPANION`.
 *      - The Secondary Hand Phone automatically reconnects `BluetoothA2dp` and `BluetoothHeadset`.
 *   3. Safe Reflection Fallback for Strict OEM ROMs:
 *      - Wraps hidden `BluetoothA2dp`/`BluetoothHeadset` `connect()`/`disconnect()` reflection in a safe
 *        `try/catch` catching `SecurityException`, `NoSuchMethodException`, `InvocationTargetException`,
 *        and `ReflectiveOperationException`, falling back to `AudioManager.setCommunicationDevice()` /
 *        `clearCommunicationDevice()` (API 31+) or Bluetooth SCO routing and launching the system
 *        Bluetooth media output switcher slice (`com.android.settings.panel.action.MEDIA_OUTPUT`) when needed.
 */
class HeadphoneMultipointController(
    private val context: Context,
    private val onSendPacket: (ControlPacket) -> Boolean
) {
    @Volatile
    var onHardwareMultipointAction: (suspend (headphoneMac: String, isClaimingForCall: Boolean) -> Boolean)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val audioManager: AudioManager? =
        context.getSystemService(AudioManager::class.java)

    private var a2dpProxy: BluetoothA2dp? = null
    private var headsetProxy: BluetoothHeadset? = null
    @Volatile
    private var isAclReceiverRegistered: Boolean = false

    private val _state = MutableStateFlow(HeadphoneHandoffState())
    val state: StateFlow<HeadphoneHandoffState> = _state.asStateFlow()

    private val bluetoothAclReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    refreshBondedDevices()
                    scope.launch {
                        delay(400L)
                        refreshBondedDevices()
                    }
                }

                BluetoothDevice.ACTION_ACL_DISCONNECTED,
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    refreshBondedDevices()
                }
            }
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dpProxy = proxy as? BluetoothA2dp
                BluetoothProfile.HEADSET -> headsetProxy = proxy as? BluetoothHeadset
            }
            refreshBondedDevices()
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dpProxy = null
                BluetoothProfile.HEADSET -> headsetProxy = null
            }
            updateState {
                copy(
                    isA2dpProxyReady = a2dpProxy != null,
                    isHeadsetProxyReady = headsetProxy != null
                )
            }
        }
    }

    fun start() {
        registerBluetoothAclReceiver()
        val adapter = bluetoothAdapter ?: return
        runCatching {
            adapter.getProfileProxy(context, profileListener, BluetoothProfile.A2DP)
            adapter.getProfileProxy(context, profileListener, BluetoothProfile.HEADSET)
        }
        refreshBondedDevices()
    }

    fun stop() {
        unregisterBluetoothAclReceiver()
        val adapter = bluetoothAdapter ?: return
        runCatching {
            a2dpProxy?.let { adapter.closeProfileProxy(BluetoothProfile.A2DP, it) }
            headsetProxy?.let { adapter.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        }
        a2dpProxy = null
        headsetProxy = null
    }

    private fun registerBluetoothAclReceiver() {
        if (isAclReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                bluetoothAclReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            isAclReceiverRegistered = true
        }
    }

    private fun unregisterBluetoothAclReceiver() {
        if (!isAclReceiverRegistered) return
        runCatching { context.unregisterReceiver(bluetoothAclReceiver) }
        isAclReceiverRegistered = false
    }

    fun destroy() {
        stop()
        scope.cancel()
    }

    /**
     * Switches between [HeadphoneRoutingMode.MULTIPOINT] and [HeadphoneRoutingMode.SINGLE_POINT_BYPASS].
     */
    fun setRoutingMode(mode: HeadphoneRoutingMode) {
        updateState {
            copy(
                routingMode = mode,
                phase = HeadphoneHandoffPhase.IDLE,
                lastHandoffNote = when (mode) {
                    HeadphoneRoutingMode.MULTIPOINT ->
                        "Multipoint Mode: Headphone stays paired to both devices; HFP auto-switches on Answer"
                    HeadphoneRoutingMode.SINGLE_POINT_BYPASS ->
                        "Single-Point Bypass: Auto-releases Companion & grabs SIM Host on Ring/Dial"
                    HeadphoneRoutingMode.DISABLED ->
                        "Headphone routing automation disabled"
                }
            )
        }
    }

    /**
     * Sets the target single-point or multipoint Bluetooth headphone by MAC address.
     */
    fun selectTargetHeadphone(macAddress: String, name: String? = null) {
        val resolvedName = name ?: _state.value.bondedHeadphones
            .firstOrNull { it.macAddress.equals(macAddress, ignoreCase = true) }
            ?.name
            ?: macAddress
        updateState {
            copy(
                targetHeadphoneMac = macAddress,
                targetHeadphoneName = resolvedName,
                lastHandoffNote = "Selected headphone: $resolvedName ($macAddress)"
            )
        }
    }

    /**
     * Refreshes the list of bonded Bluetooth audio devices and auto-selects the first connected
     * headphone if none has been chosen yet.
     */
    @SuppressLint("MissingPermission")
    fun refreshBondedDevices() {
        if (!hasConnectPermission()) return
        val adapter = bluetoothAdapter ?: return
        val bonded = runCatching { adapter.bondedDevices ?: emptySet() }.getOrDefault(emptySet())

        val connectedSet = mutableSetOf<String>()
        runCatching {
            a2dpProxy?.connectedDevices?.forEach { connectedSet.add(it.address) }
            headsetProxy?.connectedDevices?.forEach { connectedSet.add(it.address) }
        }

        val items = bonded.map { dev ->
            BondedHeadphoneItem(
                name = runCatching { dev.name }.getOrNull().orEmpty().ifBlank { dev.address },
                macAddress = dev.address,
                isConnected = connectedSet.contains(dev.address)
            )
        }.sortedWith(compareByDescending<BondedHeadphoneItem> { it.isConnected }.thenBy { it.name })

        val currentTarget = _state.value.targetHeadphoneMac
        val autoTarget = items.firstOrNull { it.isConnected } ?: items.firstOrNull()

        updateState {
            copy(
                bondedHeadphones = items,
                isA2dpProxyReady = a2dpProxy != null,
                isHeadsetProxyReady = headsetProxy != null,
                targetHeadphoneMac = currentTarget ?: autoTarget?.macAddress,
                targetHeadphoneName = targetHeadphoneName ?: autoTarget?.name
            )
        }
    }

    /**
     * Invoked on the SIM Host whenever local call state changes (`RINGING`, `DIALING`, `ACTIVE`, `DISCONNECTED`).
     */
    fun onCallStateUpdated(callId: String, callState: CallSyncState) {
        if (_state.value.routingMode != HeadphoneRoutingMode.SINGLE_POINT_BYPASS) {
            return
        }
        val mac = _state.value.targetHeadphoneMac ?: return
        val name = _state.value.targetHeadphoneName

        when (callState) {
            CallSyncState.RINGING, CallSyncState.DIALING -> {
                // Ask Secondary Hand Phone to release its single-point lock, then grab on SIM Host
                updateState {
                    copy(
                        phase = HeadphoneHandoffPhase.RELEASING_COMPANION,
                        lastHandoffNote = "Call ${callState.name} — signaling Companion to release $name"
                    )
                }
                onSendPacket(
                    ControlPacket.HeadsetHandoffCommand(
                        action = HeadsetHandoffAction.RELEASE_FROM_CALL,
                        headphoneMac = mac,
                        headphoneName = name,
                        callId = callId,
                        timestampMs = System.currentTimeMillis()
                    )
                )
                scope.launch {
                    delay(HANDOFF_SETTLE_DELAY_MS)
                    connectHeadphoneProfilesByMac(mac)
                    updateState {
                        copy(
                            phase = HeadphoneHandoffPhase.IN_CALL_ON_SIM_HOST,
                            lastHandoffNote = "SIM Host connected to ${name ?: mac} for call audio"
                        )
                    }
                }
            }

            CallSyncState.DISCONNECTED, CallSyncState.IDLE -> {
                if (_state.value.phase != HeadphoneHandoffPhase.IDLE) {
                    scope.launch {
                        updateState {
                            copy(
                                phase = HeadphoneHandoffPhase.RELEASING_SIM_HOST,
                                lastHandoffNote = "Call ended — releasing ${name ?: mac} from SIM Host"
                            )
                        }
                        disconnectHeadphoneProfilesByMac(mac)
                        delay(HANDOFF_SETTLE_DELAY_MS)
                        onSendPacket(
                            ControlPacket.HeadsetHandoffCommand(
                                action = HeadsetHandoffAction.RESTORE_COMPANION,
                                headphoneMac = mac,
                                headphoneName = name,
                                callId = callId,
                                timestampMs = System.currentTimeMillis()
                            )
                        )
                        updateState {
                            copy(
                                phase = HeadphoneHandoffPhase.IDLE,
                                lastHandoffNote = "Handed ${name ?: mac} back to Companion phone"
                            )
                        }
                    }
                }
            }

            else -> Unit
        }
    }

    /**
     * Invoked on the Secondary Companion device when a remote [ControlPacket.CallEventPacket]
     * arrives from the SIM Host.
     */
    fun onCompanionRemoteCallStateUpdated(callId: String, callState: CallSyncState) {
        if (_state.value.routingMode != HeadphoneRoutingMode.SINGLE_POINT_BYPASS) return
        val mac = _state.value.targetHeadphoneMac ?: return
        val name = _state.value.targetHeadphoneName

        when (callState) {
            CallSyncState.RINGING, CallSyncState.DIALING -> {
                scope.launch {
                    updateState {
                        copy(
                            phase = HeadphoneHandoffPhase.RELEASING_COMPANION,
                            lastHandoffNote = "Releasing ${name ?: mac} on Companion so SIM Host can take call"
                        )
                    }
                    disconnectHeadphoneProfilesByMac(mac)
                    onSendPacket(
                        ControlPacket.HeadsetHandoffCommand(
                            action = HeadsetHandoffAction.CONNECT_FOR_CALL,
                            headphoneMac = mac,
                            headphoneName = name,
                            callId = callId,
                            timestampMs = System.currentTimeMillis()
                        )
                    )
                }
            }

            CallSyncState.DISCONNECTED, CallSyncState.IDLE -> {
                if (_state.value.phase != HeadphoneHandoffPhase.IDLE) {
                    scope.launch {
                        delay(HANDOFF_RESTORE_DELAY_MS)
                        updateState {
                            copy(
                                phase = HeadphoneHandoffPhase.RESTORING_COMPANION,
                                lastHandoffNote = "Reconnecting ${name ?: mac} to Companion phone"
                            )
                        }
                        connectHeadphoneProfilesByMac(mac)
                        updateState {
                            copy(
                                phase = HeadphoneHandoffPhase.IDLE,
                                lastHandoffNote = "Restored ${name ?: mac} on Companion phone"
                            )
                        }
                    }
                }
            }

            else -> Unit
        }
    }

    /**
     * Invoked on the Secondary Companion device right before dispatching an outgoing `DIAL` command.
     */
    fun onCompanionOutgoingDial(callId: String) {
        if (_state.value.routingMode != HeadphoneRoutingMode.SINGLE_POINT_BYPASS) return
        onCompanionRemoteCallStateUpdated(callId, CallSyncState.DIALING)
    }

    /**
     * Handles an incoming [ControlPacket.HeadsetHandoffCommand] from the peer node.
     */
    fun handleRemoteHandoffCommand(command: ControlPacket.HeadsetHandoffCommand) {
        val mac = command.headphoneMac.ifBlank { _state.value.targetHeadphoneMac.orEmpty() }
        if (mac.isBlank()) return

        if (_state.value.targetHeadphoneMac == null) {
            selectTargetHeadphone(mac, command.headphoneName)
        }

        scope.launch {
            when (command.action) {
                HeadsetHandoffAction.RELEASE_FROM_CALL,
                HeadsetHandoffAction.RELEASE_TO_COMPANION -> {
                    // Received on Companion: coordinate vendor hardware multipoint release + OS A2DP/HFP release
                    updateState {
                        copy(
                            phase = HeadphoneHandoffPhase.RELEASING_COMPANION,
                            lastHandoffNote = "Releasing ${command.headphoneName ?: mac} for SIM Host call"
                        )
                    }
                    runCatching { onHardwareMultipointAction?.invoke(mac, false) }
                    disconnectHeadphoneProfilesByMac(mac)
                    onSendPacket(
                        ControlPacket.HeadsetHandoffCommand(
                            action = HeadsetHandoffAction.CONNECT_FOR_CALL,
                            headphoneMac = mac,
                            headphoneName = command.headphoneName,
                            callId = command.callId,
                            timestampMs = System.currentTimeMillis()
                        )
                    )
                }

                HeadsetHandoffAction.CONNECT_FOR_CALL,
                HeadsetHandoffAction.CLAIM_FOR_SIM_CALL -> {
                    // Received on SIM Host: trigger vendor hardware multipoint switch (if supported) + HFP/A2DP lock
                    updateState {
                        copy(
                            phase = HeadphoneHandoffPhase.CONNECTING_SIM_HOST,
                            lastHandoffNote = "Connecting SIM Host HFP/A2DP to ${command.headphoneName ?: mac}"
                        )
                    }
                    val hwSwitched = runCatching { onHardwareMultipointAction?.invoke(mac, true) == true }.getOrDefault(false)
                    delay(180L)
                    val ok = connectHeadphoneProfilesByMac(mac) || hwSwitched
                    updateState {
                        copy(
                            phase = HeadphoneHandoffPhase.IN_CALL_ON_SIM_HOST,
                            lastHandoffNote = if (ok) {
                                val modeTag = if (hwSwitched) " (HW Multipoint)" else ""
                                "SIM Host locked onto ${command.headphoneName ?: mac}$modeTag"
                            } else {
                                "Attempted HFP lock on ${command.headphoneName ?: mac}"
                            }
                        )
                    }
                }

                HeadsetHandoffAction.RESTORE_COMPANION -> {
                    // Received on Companion after call ends on SIM Host: restore vendor multipoint + A2DP/HFP
                    updateState {
                        copy(
                            phase = HeadphoneHandoffPhase.RESTORING_COMPANION,
                            lastHandoffNote = "Restoring ${command.headphoneName ?: mac} to Companion"
                        )
                    }
                    val hwRestored = runCatching { onHardwareMultipointAction?.invoke(mac, true) == true }.getOrDefault(false)
                    delay(250L)
                    val ok = connectHeadphoneProfilesByMac(mac) || hwRestored
                    updateState {
                        copy(
                            phase = HeadphoneHandoffPhase.IDLE,
                            lastHandoffNote = if (ok) {
                                "Reconnected ${command.headphoneName ?: mac} to Companion"
                            } else {
                                "Triggered reconnect for ${command.headphoneName ?: mac}"
                            }
                        )
                    }
                }

                HeadsetHandoffAction.QUERY_STATUS -> Unit
            }
            refreshBondedDevices()
        }
    }

    /**
     * Connects `BluetoothHeadset` (HFP) and `BluetoothA2dp` to [macAddress] using reflection
     * on hidden Android `BluetoothHeadset.connect(BluetoothDevice)` and `BluetoothA2dp.connect(BluetoothDevice)` APIs.
     * If hidden API reflection is blocked on a strict OEM ROM (`SecurityException`, `NoSuchMethodException`,
     * etc.), safely falls back to `AudioManager.setCommunicationDevice()` and system output switcher slice.
     */
    @SuppressLint("MissingPermission")
    fun connectHeadphoneProfilesByMac(macAddress: String): Boolean {
        val device = resolveBluetoothDevice(macAddress)
        if (device == null || !hasConnectPermission()) {
            return fallbackRouteAudioOrLaunchOutputSlice(
                connect = true,
                macAddress = macAddress,
                reason = "BluetoothDevice unavailable or BLUETOOTH_CONNECT missing"
            )
        }

        val hfpConnected = invokeProfileMethod(headsetProxy, "connect", device)
        val a2dpConnected = invokeProfileMethod(a2dpProxy, "connect", device)
        if (hfpConnected || a2dpConnected) {
            updateState { copy(usedFallbackRouting = false) }
            return true
        }

        return fallbackRouteAudioOrLaunchOutputSlice(
            connect = true,
            macAddress = macAddress,
            reason = "OEM ROM blocked BluetoothHeadset/A2DP connect() reflection"
        )
    }

    /**
     * Disconnects `BluetoothA2dp` and `BluetoothHeadset` (HFP) from [macAddress] using reflection
     * on hidden Android `disconnect(BluetoothDevice)` APIs, falling back safely to
     * `AudioManager.clearCommunicationDevice()` / Bluetooth output switcher slice on strict OEM ROMs.
     */
    @SuppressLint("MissingPermission")
    fun disconnectHeadphoneProfilesByMac(macAddress: String): Boolean {
        val device = resolveBluetoothDevice(macAddress)
        if (device == null || !hasConnectPermission()) {
            return fallbackRouteAudioOrLaunchOutputSlice(
                connect = false,
                macAddress = macAddress,
                reason = "BluetoothDevice unavailable or BLUETOOTH_CONNECT missing"
            )
        }

        val a2dpDisconnected = invokeProfileMethod(a2dpProxy, "disconnect", device)
        val hfpDisconnected = invokeProfileMethod(headsetProxy, "disconnect", device)
        if (a2dpDisconnected || hfpDisconnected) {
            updateState { copy(usedFallbackRouting = false) }
            return true
        }

        return fallbackRouteAudioOrLaunchOutputSlice(
            connect = false,
            macAddress = macAddress,
            reason = "OEM ROM blocked BluetoothHeadset/A2DP disconnect() reflection"
        )
    }

    private fun resolveBluetoothDevice(macAddress: String): BluetoothDevice? {
        val cleaned = macAddress.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(cleaned)) return null
        return runCatching { bluetoothAdapter?.getRemoteDevice(cleaned) }.getOrNull()
    }

    /**
     * Safely invokes hidden `connect(BluetoothDevice)` or `disconnect(BluetoothDevice)` on [proxy],
     * explicitly catching `SecurityException`, `NoSuchMethodException`, `InvocationTargetException`,
     * and `ReflectiveOperationException` on strict OEM ROMs.
     */
    private fun invokeProfileMethod(
        proxy: BluetoothProfile?,
        methodName: String,
        device: BluetoothDevice
    ): Boolean {
        if (proxy == null) return false
        return try {
            val method = proxy.javaClass.getMethod(methodName, BluetoothDevice::class.java)
            method.isAccessible = true
            (method.invoke(proxy, device) as? Boolean) == true
        } catch (se: SecurityException) {
            Log.w(TAG, "OEM SecurityException invoking $methodName on ${proxy.javaClass.simpleName}: ${se.message}")
            false
        } catch (nsm: NoSuchMethodException) {
            Log.w(TAG, "NoSuchMethodException invoking $methodName on ${proxy.javaClass.simpleName}: ${nsm.message}")
            false
        } catch (ite: InvocationTargetException) {
            Log.w(TAG, "InvocationTargetException invoking $methodName: ${ite.targetException?.message}")
            false
        } catch (roe: ReflectiveOperationException) {
            Log.w(TAG, "ReflectiveOperationException invoking $methodName: ${roe.message}")
            false
        } catch (t: Throwable) {
            Log.w(TAG, "Unexpected reflection error invoking $methodName: ${t.message}")
            false
        }
    }

    /**
     * Safe fallback when hidden profile reflection is blocked on strict OEM ROMs:
     * 1. Routes or clears Bluetooth communication audio via `AudioManager.setCommunicationDevice()`
     *    (Android 12+ / API 31+) or `startBluetoothSco()` / `stopBluetoothSco()` (API 29–30).
     * 2. Launches the system Bluetooth media output switcher slice (`com.android.settings.panel.action.MEDIA_OUTPUT`)
     *    with fallback to `Settings.ACTION_BLUETOOTH_SETTINGS` if needed.
     */
    @Suppress("DEPRECATION")
    internal fun fallbackRouteAudioOrLaunchOutputSlice(
        connect: Boolean,
        macAddress: String,
        reason: String
    ): Boolean {
        var routedViaAudioManager = false
        val am = audioManager
        if (am != null) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (connect) {
                        val btCommDevice = am.availableCommunicationDevices.firstOrNull { info ->
                            info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                                info.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        }
                        if (btCommDevice != null) {
                            routedViaAudioManager = am.setCommunicationDevice(btCommDevice)
                        }
                    } else {
                        am.clearCommunicationDevice()
                        routedViaAudioManager = true
                    }
                } else {
                    if (connect) {
                        am.startBluetoothSco()
                        am.isBluetoothScoOn = true
                        routedViaAudioManager = true
                    } else {
                        am.stopBluetoothSco()
                        am.isBluetoothScoOn = false
                        routedViaAudioManager = true
                    }
                }
            }
        }

        val launchedSlice = if (!routedViaAudioManager) {
            launchSystemMediaOutputSwitcherSlice()
        } else {
            false
        }

        updateState {
            copy(
                usedFallbackRouting = true,
                lastHandoffNote = when {
                    routedViaAudioManager ->
                        "Fallback AudioManager.setCommunicationDevice(${if (connect) "BT" else "clear"}) applied ($reason)"
                    launchedSlice ->
                        "Opened system Bluetooth output switcher for $macAddress ($reason)"
                    else ->
                        "Fallback audio routing attempted for $macAddress ($reason)"
                }
            )
        }
        return routedViaAudioManager || launchedSlice
    }

    /**
     * Launches the Android system Media Output Switcher slice panel
     * (`com.android.settings.panel.action.MEDIA_OUTPUT`), falling back to
     * `Settings.ACTION_BLUETOOTH_SETTINGS` if the OEM ROM does not host the slice panel.
     *
     * When the app is backgrounded (e.g. from an IO handoff coroutine), posts a
     * high-priority [PendingIntent] notification instead of calling `startActivity()`
     * from the background.
     */
    fun launchSystemMediaOutputSwitcherSlice(): Boolean {
        val sliceIntent = Intent(ACTION_MEDIA_OUTPUT_PANEL).apply {
            putExtra(EXTRA_PACKAGE_NAME, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val btSettingsIntent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pm = context.packageManager
        val targetIntent = if (sliceIntent.resolveActivity(pm) != null) {
            sliceIntent
        } else {
            btSettingsIntent
        }

        if (isAppInForeground()) {
            val launched = runCatching {
                context.startActivity(targetIntent)
                true
            }.getOrDefault(false)
            if (launched) return true
            if (targetIntent !== btSettingsIntent) {
                return runCatching {
                    context.startActivity(btSettingsIntent)
                    true
                }.getOrDefault(false)
            }
            return false
        }

        return postMediaOutputSwitcherNotification(targetIntent)
    }

    private fun isAppInForeground(): Boolean {
        val appProcessInfo = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(appProcessInfo)
        return appProcessInfo.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    @SuppressLint("MissingPermission")
    private fun postMediaOutputSwitcherNotification(targetIntent: Intent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (nm.getNotificationChannel(CHANNEL_ID_AUDIO_ROUTING) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID_AUDIO_ROUTING,
                "Bluetooth Audio Routing",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Prompts to switch Bluetooth headset audio output during calls"
            }
            nm.createNotificationChannel(channel)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_AUDIO_ROUTING,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(context, CHANNEL_ID_AUDIO_ROUTING)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Switch Bluetooth Audio Output")
            .setContentText("Tap to route call audio to your Bluetooth headset")
            .setCategory(Notification.CATEGORY_CALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        return runCatching {
            nm.notify(NOTIFICATION_ID_AUDIO_ROUTING, notification)
            true
        }.getOrDefault(false)
    }

    private fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private inline fun updateState(transform: HeadphoneHandoffState.() -> HeadphoneHandoffState) {
        _state.value = _state.value.transform()
    }

    companion object {
        private const val TAG = "HeadphoneMultipointCtrl"
        private const val CHANNEL_ID_AUDIO_ROUTING = "bridge_bt_audio_routing"
        private const val NOTIFICATION_ID_AUDIO_ROUTING = 45472
        const val ACTION_MEDIA_OUTPUT_PANEL = "com.android.settings.panel.action.MEDIA_OUTPUT"
        const val EXTRA_PACKAGE_NAME = "com.android.settings.panel.extra.PACKAGE_NAME"
        const val HANDOFF_SETTLE_DELAY_MS = 280L
        const val HANDOFF_RESTORE_DELAY_MS = 450L
    }
}
