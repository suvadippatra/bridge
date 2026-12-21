package com.omni.bridge.ui.modals

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.ConnectAttemptStage
import com.omni.bridge.ConnectAttemptState
import com.omni.bridge.DiscoveryHealthStatus
import com.omni.bridge.PeerAccessPermission
import com.omni.bridge.PeerAccessPermissions
import com.omni.bridge.R
import com.omni.bridge.TopologyMode

/**
 * Minimalist Host/Receiver/Both discovery filter strip with Show-all toggle and hidden counter.
 * All interactive elements enforce a minimum 48.dp touch target.
 */
@Composable
fun RoleFilterStrip(
    currentMode: TopologyMode,
    showAllRoles: Boolean,
    hiddenByRoleCount: Int,
    onSelectMode: (TopologyMode) -> Unit,
    onToggleShowAllRoles: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(
                TopologyMode.SIMULTANEOUS to "Both",
                TopologyMode.HOST to "Host",
                TopologyMode.RECEIVER to "Receiver"
            ).forEach { (mode, label) ->
                FilterChip(
                    selected = currentMode == mode,
                    onClick = { onSelectMode(mode) },
                    label = { Text(label, maxLines = 1, softWrap = false) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("role_filter_${mode.name.lowercase()}")
                )
            }
            FilterChip(
                selected = showAllRoles,
                onClick = { onToggleShowAllRoles(!showAllRoles) },
                leadingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_filter_list),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                label = {
                    val countSuffix = if (!showAllRoles && hiddenByRoleCount > 0) " (+$hiddenByRoleCount)" else ""
                    Text("All roles$countSuffix", maxLines = 1, softWrap = false)
                },
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("show_all_roles_chip")
            )
        }
    }
}

/**
 * Live typed connection progress banner shared by Permanent Pairing and Quick Share.
 */
@Composable
fun ConnectAttemptProgressBanner(
    attempt: ConnectAttemptState?,
    onCancel: () -> Unit,
    onRetry: (() -> Unit)? = null,
    onDismiss: () -> Unit = onCancel,
    modifier: Modifier = Modifier
) {
    val visible = attempt != null && attempt.stage != ConnectAttemptStage.IDLE
    AnimatedVisibility(visible = visible, modifier = modifier) {
        val current = attempt ?: return@AnimatedVisibility
        val isError = current.stage == ConnectAttemptStage.FAILED
        val isConnected = current.stage == ConnectAttemptStage.CONNECTED
        val isCancelled = current.stage == ConnectAttemptStage.CANCELLED
        val containerColor = when {
            isError -> MaterialTheme.colorScheme.errorContainer
            isConnected -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
        val contentColor = when {
            isError -> MaterialTheme.colorScheme.onErrorContainer
            isConnected -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        }
        val progressFraction = when (current.stage) {
            ConnectAttemptStage.RESOLVING -> 0.2f
            ConnectAttemptStage.JOINING_LINK -> 0.4f
            ConnectAttemptStage.CONNECTING -> 0.6f
            ConnectAttemptStage.AUTH_VERIFY -> 0.8f
            ConnectAttemptStage.SYNCING -> 0.92f
            ConnectAttemptStage.CONNECTED -> 1f
            else -> 0f
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = containerColor,
            border = BorderStroke(
                1.dp,
                if (isError) MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                else MaterialTheme.colorScheme.outlineVariant
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("connect_progress_banner")
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when {
                        isError -> Icon(
                            painter = painterResource(R.drawable.ic_error_outline),
                            contentDescription = "Failed",
                            tint = contentColor,
                            modifier = Modifier.size(20.dp)
                        )
                        isConnected -> Icon(Icons.Outlined.CheckCircle, contentDescription = "Connected", tint = contentColor, modifier = Modifier.size(20.dp))
                        isCancelled -> Icon(Icons.Outlined.Close, contentDescription = "Cancelled", tint = contentColor, modifier = Modifier.size(20.dp))
                        else -> CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = contentColor)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = current.peerName.ifBlank { current.stage.label },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = current.errorReason?.takeIf { isError }
                                ?: current.detail.ifBlank { current.stage.label },
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor.copy(alpha = 0.85f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (current.isActive) {
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("connect_cancel_button"),
                            colors = ButtonDefaults.textButtonColors(contentColor = contentColor)
                        ) {
                            Text("Cancel")
                        }
                    } else if (isError && onRetry != null) {
                        TextButton(
                            onClick = onRetry,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("connect_retry_button"),
                            colors = ButtonDefaults.textButtonColors(contentColor = contentColor)
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Retry")
                        }
                    } else {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("connect_dismiss_button"),
                            colors = ButtonDefaults.textButtonColors(contentColor = contentColor)
                        ) {
                            Text("Done")
                        }
                    }
                }
                if (current.isActive) {
                    LinearProgressIndicator(
                        progress = { progressFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp),
                        color = contentColor
                    )
                }
            }
        }
    }
}

/**
 * Surfaces actionable BLE / NSD / Wi-Fi Direct discovery errors without spamming logs.
 */
@Composable
fun DiscoveryDiagnosticChips(
    health: DiscoveryHealthStatus,
    modifier: Modifier = Modifier
) {
    val notes = buildList<String> {
        val bleErr = health.bleAdvertiseError
        if (!bleErr.isNullOrBlank()) add(bleErr)
        else if (!health.bleAdvertiseSupported) add("BLE advertise unsupported")
        else if (!health.bleAdvertisePermissionGranted) add("Allow BT advertise")
        val nsdErr = health.nsdError
        if (!nsdErr.isNullOrBlank()) add(nsdErr)
        val p2pErr = health.wifiDirectError
        if (!p2pErr.isNullOrBlank()) add(p2pErr)
    }
    if (notes.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        notes.take(2).forEach { message ->
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("discovery_diagnostic_chip")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Text(
                        text = message,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * Compact 4-toggle Allow strip for Calls, Contacts, Messages (SMS), and Files.
 * Enforces 48.dp touch target height on every chip.
 */
@Composable
fun PeerAccessToggleChips(
    permissions: PeerAccessPermissions,
    onToggle: (PeerAccessPermission, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    testTagPrefix: String = "access"
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AccessChip(
            label = "Calls",
            icon = Icons.Outlined.Call,
            checked = permissions.allowCalls,
            onClick = { onToggle(PeerAccessPermission.CALLS, !permissions.allowCalls) },
            testTag = "${testTagPrefix}_calls_toggle"
        )
        AccessChip(
            label = "Contacts",
            icon = Icons.Outlined.Person,
            checked = permissions.allowContacts,
            onClick = { onToggle(PeerAccessPermission.CONTACTS, !permissions.allowContacts) },
            testTag = "${testTagPrefix}_contacts_toggle"
        )
        AccessChip(
            label = "SMS",
            painter = painterResource(R.drawable.ic_sms),
            checked = permissions.allowSms,
            onClick = { onToggle(PeerAccessPermission.SMS, !permissions.allowSms) },
            testTag = "${testTagPrefix}_sms_toggle"
        )
        AccessChip(
            label = "Files",
            painter = painterResource(R.drawable.ic_folder),
            checked = permissions.allowFiles,
            onClick = { onToggle(PeerAccessPermission.FILES, !permissions.allowFiles) },
            testTag = "${testTagPrefix}_files_toggle"
        )
    }
}

@Composable
private fun AccessChip(
    label: String,
    checked: Boolean,
    onClick: () -> Unit,
    testTag: String,
    icon: ImageVector? = null,
    painter: Painter? = null
) {
    FilterChip(
        selected = checked,
        onClick = onClick,
        leadingIcon = {
            when {
                icon != null -> Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(16.dp))
                painter != null -> Icon(painter = painter, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        },
        label = { Text(label, maxLines = 1, softWrap = false) },
        modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag(testTag)
    )
}

/**
 * Compact switch row for Settings default nearby peer permissions (no verbose sub-headings).
 */
@Composable
fun DefaultPeerAccessRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    painter: Painter? = null
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        when {
            icon != null -> Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            painter != null -> Icon(
                painter = painter,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
            maxLines = 1
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
