package com.omni.bridge.transport

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.omni.bridge.ControlPacket
import com.omni.bridge.RemoteActionType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class IncomingRemoteActionRequest(
    val requestId: String,
    val senderDeviceId: String,
    val senderDeviceName: String,
    val actionType: RemoteActionType,
    val reason: String,
    val targetPath: String = "",
    val receivedAtMs: Long = System.currentTimeMillis()
)

/**
 * Coordinates the silent collaborative Remote Action Protocol across paired devices.
 *
 * When Device A needs Storage Permission (after HTTP 403), Remote Hotspot activation,
 * Accessibility Service for Touchpad/Cursor, Notification Access, or Cast Consent on Device B,
 * Device A silently sends [ControlPacket.RemoteActionRequestPacket].
 *
 * On Device B:
 * - If Bridge is open in the foreground -> surfaces a clean Material 3 in-app dialog via [pendingForegroundRequest].
 * - If Bridge is backgrounded or locked -> posts a high-priority Material-themed Android notification
 *   with direct Grant / Deny actions via [onPostBackgroundNotification].
 *
 * Once Device B responds, it sends back an encrypted [ControlPacket.RemoteActionResponsePacket]
 * so Device A automatically retries the pending operation.
 */
class RemoteActionCoordinator(
    private val appContext: Context,
    private val localDeviceId: String,
    private val localDeviceNameProvider: () -> String,
    private val onSendPacketToPeer: (peerId: String, packet: ControlPacket) -> Boolean,
    private val onPostBackgroundNotification: (IncomingRemoteActionRequest) -> Unit = {},
    private val onDismissBackgroundNotification: (String) -> Unit = {},
    private val onRemoteActionGrantedByPeer: (ControlPacket.RemoteActionResponsePacket) -> Unit = {},
    private val onRequestLocalHotspotActivation: () -> Boolean = { false }
) {
    @Volatile
    var isAppInForeground: Boolean = true

    private val _pendingForegroundRequest = MutableStateFlow<IncomingRemoteActionRequest?>(null)
    val pendingForegroundRequest: StateFlow<IncomingRemoteActionRequest?> = _pendingForegroundRequest.asStateFlow()

    private val _lastOutgoingStatus = MutableStateFlow<String?>(null)
    val lastOutgoingStatus: StateFlow<String?> = _lastOutgoingStatus.asStateFlow()

    private val activeRequestsById = ConcurrentHashMap<String, IncomingRemoteActionRequest>()
    private val outgoingThrottleMs = ConcurrentHashMap<String, Long>()

    fun sendSilentActionRequest(
        peerId: String,
        actionType: RemoteActionType,
        reason: String,
        targetPath: String = ""
    ): String? {
        if (peerId.isBlank()) return null
        val throttleKey = "$peerId:${actionType.name}"
        val now = System.currentTimeMillis()
        val lastSent = outgoingThrottleMs[throttleKey] ?: 0L
        if (now - lastSent < REQUEST_THROTTLE_MS) return null
        outgoingThrottleMs[throttleKey] = now

        val requestId = UUID.randomUUID().toString()
        val packet = ControlPacket.RemoteActionRequestPacket(
            requestId = requestId,
            requesterDeviceId = localDeviceId,
            requesterName = localDeviceNameProvider(),
            actionType = actionType,
            detailMessage = reason,
            targetPath = targetPath
        )
        val sent = onSendPacketToPeer(peerId, packet)
        if (sent) {
            _lastOutgoingStatus.value = "Requested ${actionLabel(actionType)} on peer"
            return requestId
        }
        return null
    }

    fun onIncomingRemoteActionRequest(packet: ControlPacket.RemoteActionRequestPacket) {
        val req = IncomingRemoteActionRequest(
            requestId = packet.requestId.ifBlank { UUID.randomUUID().toString() },
            senderDeviceId = packet.requesterDeviceId,
            senderDeviceName = packet.requesterName.ifBlank { "Paired Device" },
            actionType = packet.actionType,
            reason = packet.detailMessage,
            targetPath = packet.targetPath
        )
        activeRequestsById[req.requestId] = req
        if (isAppInForeground) {
            _pendingForegroundRequest.value = req
        } else {
            onPostBackgroundNotification(req)
        }
    }

    fun respondToRequest(requestId: String, granted: Boolean, launchSystemPrompt: Boolean = true): Boolean {
        val req = activeRequestsById.remove(requestId)
            ?: _pendingForegroundRequest.value?.takeIf { it.requestId == requestId }
            ?: return false

        if (_pendingForegroundRequest.value?.requestId == requestId) {
            _pendingForegroundRequest.value = null
        }
        onDismissBackgroundNotification(requestId)

        var detail = if (granted) "Approved by user" else "Declined by user"
        if (granted && launchSystemPrompt) {
            detail = executeGrantedAction(req.actionType)
        }

        val response = ControlPacket.RemoteActionResponsePacket(
            requestId = req.requestId,
            responderDeviceId = localDeviceId,
            responderName = localDeviceNameProvider(),
            actionType = req.actionType,
            granted = granted,
            message = detail,
            targetPath = req.targetPath
        )
        return onSendPacketToPeer(req.senderDeviceId, response)
    }

    fun onIncomingRemoteActionResponse(packet: ControlPacket.RemoteActionResponsePacket) {
        _lastOutgoingStatus.value = if (packet.granted) {
            "${actionLabel(packet.actionType)} approved on other device"
        } else {
            "${actionLabel(packet.actionType)} declined on other device"
        }
        if (packet.granted) {
            onRemoteActionGrantedByPeer(packet)
        }
    }

    fun executeGrantedAction(actionType: RemoteActionType): String {
        return when (actionType) {
            RemoteActionType.STORAGE_PERMISSION -> {
                launchIntentSafely(buildStoragePermissionIntent())
                "Opened storage access settings"
            }
            RemoteActionType.REMOTE_HOTSPOT -> {
                val started = runCatching { onRequestLocalHotspotActivation() }.getOrDefault(false)
                if (started) {
                    "Local hotspot started"
                } else {
                    launchIntentSafely(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                    "Opened hotspot settings"
                }
            }
            RemoteActionType.ACCESSIBILITY_SERVICE -> {
                launchIntentSafely(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                "Opened accessibility settings"
            }
            RemoteActionType.NOTIFICATION_ACCESS -> {
                launchIntentSafely(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                "Opened notification access settings"
            }
            RemoteActionType.CAST_CONSENT -> {
                "Cast session approved"
            }
            RemoteActionType.UNSAVED_PEER_UPLOAD -> {
                "Incoming file transfer approved"
            }
        }
    }

    private fun buildStoragePermissionIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${appContext.packageName}")
            )
        } else {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${appContext.packageName}")
            )
        }
    }

    private fun launchIntentSafely(intent: Intent) {
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
        }
    }

    companion object {
        private const val REQUEST_THROTTLE_MS = 6_000L

        fun actionLabel(type: RemoteActionType): String = when (type) {
            RemoteActionType.STORAGE_PERMISSION -> "File Storage Access"
            RemoteActionType.REMOTE_HOTSPOT -> "High-Speed Hotspot"
            RemoteActionType.NOTIFICATION_ACCESS -> "Notification Access"
            RemoteActionType.ACCESSIBILITY_SERVICE -> "Touchpad & Cursor Control"
            RemoteActionType.CAST_CONSENT -> "Screen Cast Session"
            RemoteActionType.UNSAVED_PEER_UPLOAD -> "Incoming File Approval"
        }
    }
}
