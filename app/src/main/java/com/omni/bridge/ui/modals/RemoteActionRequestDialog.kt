package com.omni.bridge.ui.modals

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omni.bridge.R
import com.omni.bridge.RemoteActionType
import com.omni.bridge.transport.IncomingRemoteActionRequest
import com.omni.bridge.transport.RemoteActionCoordinator

/**
 * Minimalist Material 3 foreground dialog shown when a paired device silently requests
 * storage permission, remote hotspot activation, accessibility control, or cast consent.
 */
@Composable
fun RemoteActionRequestDialog(
    request: IncomingRemoteActionRequest,
    onGrant: (String) -> Unit,
    onDeny: (String) -> Unit
) {
    val iconPainter = when (request.actionType) {
        RemoteActionType.STORAGE_PERMISSION -> painterResource(R.drawable.ic_folder)
        RemoteActionType.REMOTE_HOTSPOT -> painterResource(R.drawable.ic_wifi_tethering)
        RemoteActionType.NOTIFICATION_ACCESS -> rememberVectorPainter(Icons.Default.Notifications)
        RemoteActionType.ACCESSIBILITY_SERVICE -> painterResource(R.drawable.ic_touch_app)
        RemoteActionType.CAST_CONSENT -> rememberVectorPainter(Icons.Default.Settings)
        RemoteActionType.UNSAVED_PEER_UPLOAD -> painterResource(R.drawable.ic_folder)
    }
    val actionTitle = RemoteActionCoordinator.actionLabel(request.actionType)

    AlertDialog(
        onDismissRequest = { onDeny(request.requestId) },
        icon = {
            Icon(
                painter = iconPainter,
                contentDescription = actionTitle,
                modifier = Modifier.size(28.dp),
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(
                text = actionTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Text(
                text = "${request.senderDeviceName}: ${request.reason.ifBlank { "Allow $actionTitle?" }}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = { onGrant(request.requestId) },
                modifier = Modifier.testTag("remote_action_grant_button")
            ) {
                Text("Allow")
            }
        },
        dismissButton = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TextButton(
                    onClick = { onDeny(request.requestId) },
                    modifier = Modifier.testTag("remote_action_deny_button")
                ) {
                    Text("Deny")
                }
            }
        }
    )
}
