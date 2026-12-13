package com.omni.bridge.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.InstalledAppEntry
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.ui.components.CompactSearchBar

/**
 * Dedicated Full-Screen Page for Notification Mirroring & App Filter with safe-area top margins,
 * direct 3-segment mode selector pills, and flat zero-shadow Material 3 app rows.
 */
@Composable
fun NotificationMirroringDedicatedPage(
    filterMode: NotificationFilterMode,
    installedApps: List<InstalledAppEntry>,
    allowedPackages: Set<String>,
    hiddenPackages: Set<String>,
    isListenerConnected: Boolean,
    isLoadingApps: Boolean,
    isHubRole: Boolean = true,
    onLoadApps: () -> Unit,
    onSelectFilterMode: (NotificationFilterMode) -> Unit,
    onSetAppAllowed: (String, Boolean) -> Unit,
    onSetAppExcluded: (String, Boolean) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var includeSystemApps by rememberSaveable { mutableStateOf(false) }

    BackHandler { onBack() }

    LaunchedEffect(Unit) {
        if (installedApps.isEmpty() && !isLoadingApps) {
            onLoadApps()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("notification_mirroring_dedicated_page")
    ) {
        com.omni.bridge.ui.components.SafeSubpageHeader(
            title = if (isHubRole) "App Notification Filter" else "Receiver Notification Filter",
            onBack = onBack,
            subtitleBadge = {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = "${allowedPackages.size}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            },
            actions = {
                IconButton(
                    onClick = onLoadApps,
                    modifier = Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("refresh_notif_apps_button")
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh Apps")
                }
            }
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {

        if (isHubRole && !isListenerConnected) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .clickable {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            )
                        }
                    }
                    .testTag("notif_listener_status_banner")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Notification Listener access required",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "Enable",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        // Direct 3-State Mode Selector Pills + System Apps Switch
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Forward Notifications",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Switch(
                        checked = filterMode != NotificationFilterMode.DISABLED,
                        onCheckedChange = { enabled ->
                            onSelectFilterMode(
                                if (enabled) NotificationFilterMode.ALL_APPS else NotificationFilterMode.DISABLED
                            )
                        },
                        modifier = Modifier.testTag("notif_forwarding_master_switch")
                    )
                }

                if (filterMode != NotificationFilterMode.DISABLED) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("notif_filter_mode_popup"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val modes = listOf(
                            NotificationFilterMode.ALL_APPS to "All Apps",
                            NotificationFilterMode.CHOOSE_APPS to "Selected Only",
                            NotificationFilterMode.EXCLUDE_FROM_CHOSEN to "Hide Selected"
                        )
                        modes.forEach { (mode, label) ->
                            val selected = filterMode == mode
                            FilterChip(
                                selected = selected,
                                onClick = { onSelectFilterMode(mode) },
                                label = {
                                    Text(
                                        text = label,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("notif_filter_mode_${mode.name.lowercase()}")
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Include System Apps",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Switch(
                            checked = includeSystemApps,
                            onCheckedChange = { includeSystemApps = it },
                            modifier = Modifier.testTag("notif_include_system_apps_chip")
                        )
                    }
                }
            }
        }

        if (filterMode != NotificationFilterMode.DISABLED) {
            CompactSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "Search apps...",
                testTag = "notif_filter_search_input"
            )

            val visibleApps = remember(
                installedApps,
                searchQuery,
                includeSystemApps,
                allowedPackages,
                hiddenPackages
            ) {
                val clean = searchQuery.trim().lowercase()
                installedApps.filter { app ->
                    val matchesSystem = includeSystemApps ||
                        !app.isSystemApp ||
                        allowedPackages.contains(app.packageName) ||
                        hiddenPackages.contains(app.packageName) ||
                        clean.isNotEmpty()
                    val matchesQuery = clean.isEmpty() ||
                        app.appName.lowercase().contains(clean) ||
                        app.packageName.lowercase().contains(clean)
                    matchesSystem && matchesQuery
                }
            }

            if (isLoadingApps && visibleApps.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                }
            } else if (visibleApps.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No matching apps found",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(visibleApps, key = { it.packageName }) { app ->
                        val isChecked = if (filterMode == NotificationFilterMode.EXCLUDE_FROM_CHOSEN) {
                            hiddenPackages.contains(app.packageName)
                        } else {
                            allowedPackages.contains(app.packageName)
                        }

                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .clickable {
                                    if (filterMode == NotificationFilterMode.EXCLUDE_FROM_CHOSEN) {
                                        onSetAppExcluded(app.packageName, !isChecked)
                                    } else {
                                        onSetAppAllowed(app.packageName, !isChecked)
                                    }
                                }
                                .testTag("app_filter_row_${app.packageName}"),
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = app.appName.take(1).uppercase(),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.appName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = app.packageName,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Switch(
                                    checked = isChecked,
                                    onCheckedChange = { checked ->
                                        if (filterMode == NotificationFilterMode.EXCLUDE_FROM_CHOSEN) {
                                            onSetAppExcluded(app.packageName, checked)
                                        } else {
                                            onSetAppAllowed(app.packageName, checked)
                                        }
                                    },
                                    modifier = Modifier.testTag("app_filter_switch_${app.packageName}")
                                )
                            }
                        }
                    }
                }
            }
        }
        }
    }
}
