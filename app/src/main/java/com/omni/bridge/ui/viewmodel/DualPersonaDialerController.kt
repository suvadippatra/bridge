package com.omni.bridge.ui.viewmodel

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import android.telecom.TelecomManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Target source for Comms operations (Calls / SMS / Contacts):
 * - [ThisDeviceLocalSim]: Calls/SMS routed directly through this device's local SIM
 * - [RemotePeer]: Calls/SMS proxied through the connected remote companion peer
 */
sealed interface CommsSourceTarget {
    data object ThisDeviceLocalSim : CommsSourceTarget
    data class RemotePeer(val peerId: String, val peerName: String = "") : CommsSourceTarget
}

/**
 * Controller for Dual-Persona Dialer/SMS routing (<300 lines).
 * Checks role permissions, determines if Bridge is Default Dialer or SMS app,
 * and routes UI interactions between local device SIM and remote peers.
 */
class DualPersonaDialerController(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val _isLocalDefaultDialer = MutableStateFlow(false)
    val isLocalDefaultDialer: StateFlow<Boolean> = _isLocalDefaultDialer.asStateFlow()

    private val _isLocalDefaultSms = MutableStateFlow(false)
    val isLocalDefaultSms: StateFlow<Boolean> = _isLocalDefaultSms.asStateFlow()

    private val _isLocalDefaultDialerOrSms = MutableStateFlow(false)
    val isLocalDefaultDialerOrSms: StateFlow<Boolean> = _isLocalDefaultDialerOrSms.asStateFlow()

    private val _activeCommsSource = MutableStateFlow<CommsSourceTarget>(CommsSourceTarget.ThisDeviceLocalSim)
    val activeCommsSource: StateFlow<CommsSourceTarget> = _activeCommsSource.asStateFlow()

    init {
        refreshRoleStatus()
    }

    fun refreshRoleStatus() {
        val dialer = isDefaultDialer()
        val sms = isDefaultSms()
        _isLocalDefaultDialer.value = dialer
        _isLocalDefaultSms.value = sms
        _isLocalDefaultDialerOrSms.value = dialer || sms
        if (dialer || sms) {
            if (_activeCommsSource.value !is CommsSourceTarget.RemotePeer) {
                _activeCommsSource.value = CommsSourceTarget.ThisDeviceLocalSim
            }
        }
    }

    fun setCommsSource(target: CommsSourceTarget) {
        _activeCommsSource.value = target
    }

    fun selectRemotePeer(peerId: String, peerName: String = "") {
        _activeCommsSource.value = CommsSourceTarget.RemotePeer(peerId, peerName)
    }

    fun isDefaultDialer(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            roleManager?.isRoleHeld(RoleManager.ROLE_DIALER) == true
        } else {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            telecom?.defaultDialerPackage == context.packageName
        }
    }.getOrDefault(false)

    fun isDefaultSms(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            roleManager?.isRoleHeld(RoleManager.ROLE_SMS) == true
        } else {
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
        }
    }.getOrDefault(false)
}
