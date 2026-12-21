package com.omni.bridge.telephony

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.telecom.CallAudioState
import android.util.Log
import com.omni.bridge.AudioRouteTarget
import com.omni.bridge.service.BridgeInCallService

/**
 * Modern Android 12+ [AudioManager.setCommunicationDevice] / [AudioDeviceInfo] call audio router
 * with clean pre-API-31 fallback and Bluetooth HFP/SCO sink probing for Tier-1 call relay.
 */
class TelecomAudioRouteManager(private val context: Context) {

    private val audioManager: AudioManager?
        get() = context.getSystemService(AudioManager::class.java)

    /**
     * Returns true when a Bluetooth HFP/SCO or LE Audio communication headset/sink is connected
     * and ready to receive native carrier call audio.
     */
    @Suppress("DEPRECATION")
    fun isBluetoothHfpSinkAvailable(): Boolean {
        val am = audioManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.availableCommunicationDevices.any { device ->
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
            } else {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "BT HFP sink probe failed: ${t.message}")
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
                feature = "TelecomAudioRouteManager",
                summary = "BT HFP sink probe failed",
                detail = "exception=${t.javaClass.simpleName}"
            )
            false
        }
    }

    /**
     * Routes active call audio to the requested target using [BridgeInCallService] (when Default Dialer)
     * plus modern API 31+ [AudioManager.setCommunicationDevice] (or legacy API 26-30 calls).
     */
    @Suppress("DEPRECATION")
    fun applyRoute(
        target: AudioRouteTarget,
        inCallService: BridgeInCallService? = BridgeInCallService.activeInstance
    ) {
        if (inCallService != null) {
            val routeMask = when (target) {
                AudioRouteTarget.BLUETOOTH_HEADSET -> CallAudioState.ROUTE_BLUETOOTH
                AudioRouteTarget.SPEAKER -> CallAudioState.ROUTE_SPEAKER
                AudioRouteTarget.EARPIECE -> CallAudioState.ROUTE_WIRED_OR_EARPIECE
                AudioRouteTarget.BRIDGE_AUDIO_RELAY -> {
                    if (isBluetoothHfpSinkAvailable()) CallAudioState.ROUTE_BLUETOOTH
                    else CallAudioState.ROUTE_SPEAKER
                }
                AudioRouteTarget.AUTO -> CallAudioState.ROUTE_BLUETOOTH or CallAudioState.ROUTE_WIRED_OR_EARPIECE
            }
            runCatching { inCallService.setAudioRoute(routeMask) }
                .onFailure {
                    Log.w(TAG, "InCallService.setAudioRoute failed: ${it.message}")
                    com.omni.bridge.diagnostics.BugReportRecorder.record(
                        level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                        category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
                        feature = "TelecomAudioRouteManager",
                        summary = "InCallService setAudioRoute failed",
                        detail = "target=${target.name} exception=${it.javaClass.simpleName}"
                    )
                }
        }

        val am = audioManager ?: return
        runCatching {
            when (target) {
                AudioRouteTarget.SPEAKER -> routeToSpeaker(am)
                AudioRouteTarget.EARPIECE -> routeToEarpiece(am)
                AudioRouteTarget.BLUETOOTH_HEADSET,
                AudioRouteTarget.AUTO -> routeToBluetoothOrDefault(am)
                AudioRouteTarget.BRIDGE_AUDIO_RELAY -> {
                    if (isBluetoothHfpSinkAvailable()) {
                        routeToBluetoothOrDefault(am)
                    } else {
                        routeToSpeaker(am)
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "applyRoute($target) failed: ${it.message}")
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
                feature = "TelecomAudioRouteManager",
                summary = "Call audio route apply failed",
                detail = "target=${target.name} exception=${it.javaClass.simpleName}"
            )
        }
    }

    @Suppress("DEPRECATION")
    fun routeForAcousticRelay() {
        val am = audioManager ?: return
        runCatching {
            routeToSpeaker(am)
        }.onFailure {
            Log.w(TAG, "routeForAcousticRelay failed: ${it.message}")
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
                feature = "TelecomAudioRouteManager",
                summary = "Acoustic relay speaker route failed",
                detail = "exception=${it.javaClass.simpleName}"
            )
        }
    }

    @Suppress("DEPRECATION")
    fun releaseRouteOverrides() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                am.isSpeakerphoneOn = false
                if (am.isBluetoothScoOn) {
                    am.stopBluetoothSco()
                    am.isBluetoothScoOn = false
                }
            }
        }.onFailure {
            Log.w(TAG, "releaseRouteOverrides failed: ${it.message}")
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
                feature = "TelecomAudioRouteManager",
                summary = "Call audio route release failed",
                detail = "exception=${it.javaClass.simpleName}"
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun routeToSpeaker(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speaker = am.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            if (speaker != null) {
                am.setCommunicationDevice(speaker)
            }
        } else {
            am.isSpeakerphoneOn = true
        }
    }

    @Suppress("DEPRECATION")
    private fun routeToEarpiece(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val earpiece = am.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            if (earpiece != null) {
                am.setCommunicationDevice(earpiece)
            } else {
                am.clearCommunicationDevice()
            }
        } else {
            am.isSpeakerphoneOn = false
            am.stopBluetoothSco()
            am.isBluetoothScoOn = false
        }
    }

    @Suppress("DEPRECATION")
    private fun routeToBluetoothOrDefault(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btDevice = am.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (btDevice != null) {
                am.setCommunicationDevice(btDevice)
            }
        } else {
            am.isSpeakerphoneOn = false
            am.startBluetoothSco()
            am.isBluetoothScoOn = true
        }
    }

    companion object {
        private const val TAG = "TelecomAudioRouteMgr"
    }
}
