package com.omni.bridge.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.R
import com.omni.bridge.transport.StudioBroadcastCategory
import com.omni.bridge.transport.UnifiedBroadcastSource
import com.omni.bridge.transport.UnifiedStudioScannerState

/**
 * Android Wi-Fi-Settings-style minimalist Broadcast Scanner for Studio Receive mode.
 * Displays a master Scan switch, hairline indeterminate scanning bar, category filter chips,
 * and grouped Connected / Saved Devices / Available Nearby broadcast lists with real signal bars
 * and password-lock indicators.
 */
@Composable
fun StudioBroadcastScannerPanel(
    state: UnifiedStudioScannerState,
    onToggleScan: (Boolean) -> Unit,
    onRefreshScan: () -> Unit,
    onSelectCategory: (StudioBroadcastCategory) -> Unit,
    onConnectSource: (UnifiedBroadcastSource, String) -> String?,
    onDisconnectSource: (UnifiedBroadcastSource) -> Unit,
    modifier: Modifier = Modifier
) {
    var passcodeTarget by remember { mutableStateOf<UnifiedBroadcastSource?>(null) }
    var passcodeDraft by remember { mutableStateOf("") }
    var passcodeError by remember { mutableStateOf<String?>(null) }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag("studio_broadcast_scanner_panel")
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // 1. Header Bar: Master Scan Switch + Refresh
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Scan Nearby Broadcasts",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    IconButton(
                        onClick = onRefreshScan,
                        modifier = Modifier.testTag("studio_scanner_refresh_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh nearby broadcasts",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    Switch(
                        checked = state.isScanning,
                        onCheckedChange = onToggleScan,
                        modifier = Modifier.testTag("studio_scanner_master_switch")
                    )
                }
            }

            // 2. Android Wi-Fi Settings hairline indeterminate progress bar while scanning
            AnimatedVisibility(visible = state.isScanning) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .testTag("studio_scanner_progress_bar")
                )
            }
            if (!state.isScanning) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            }

            // 3. Category Filter Chips
            LazyRow(
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_scanner_category_row")
            ) {
                items(StudioBroadcastCategory.entries, key = { it.name }) { category ->
                    FilterChip(
                        selected = state.selectedCategory == category,
                        onClick = { onSelectCategory(category) },
                        label = {
                            Text(
                                text = category.label,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1
                            )
                        },
                        modifier = Modifier.testTag("studio_scanner_chip_${category.name.lowercase()}")
                    )
                }
            }

            // 4. Grouped Sections: Connected -> Saved Devices -> Available Nearby
            if (state.connectedItems.isNotEmpty()) {
                ScannerSectionHeader(title = "Connected")
                state.connectedItems.forEach { item ->
                    BroadcastSourceRow(
                        item = item,
                        onClick = { onDisconnectSource(item) },
                        onDisconnect = { onDisconnectSource(item) }
                    )
                }
            }

            if (state.savedItems.isNotEmpty()) {
                if (state.connectedItems.isNotEmpty()) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    )
                }
                ScannerSectionHeader(title = "Saved Devices")
                state.savedItems.forEach { item ->
                    BroadcastSourceRow(
                        item = item,
                        onClick = {
                            if (item.isPasswordProtected) {
                                passcodeTarget = item
                                passcodeDraft = ""
                                passcodeError = null
                            } else {
                                onConnectSource(item, "")
                            }
                        },
                        onDisconnect = null
                    )
                }
            }

            if (state.availableNearbyItems.isNotEmpty()) {
                if (state.connectedItems.isNotEmpty() || state.savedItems.isNotEmpty()) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    )
                }
                ScannerSectionHeader(title = "Available Nearby")
                state.availableNearbyItems.forEach { item ->
                    BroadcastSourceRow(
                        item = item,
                        onClick = {
                            if (item.isPasswordProtected) {
                                passcodeTarget = item
                                passcodeDraft = ""
                                passcodeError = null
                            } else {
                                onConnectSource(item, "")
                            }
                        },
                        onDisconnect = null
                    )
                }
            }

            // 5. Minimalist Empty State
            if (state.totalCount == 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (state.isScanning) {
                            "Searching nearby broadcasts..."
                        } else {
                            "No active broadcasts"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (!state.isScanning) {
                        Spacer(modifier = Modifier.width(10.dp))
                        FilledTonalButton(
                            onClick = { onToggleScan(true) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("studio_scanner_empty_scan_button")
                        ) {
                            Text("Scan")
                        }
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(6.dp))
            }
        }
    }

    // Inline Passcode Unlock Prompt for Password-Protected Broadcasts
    val lockedTarget = passcodeTarget
    if (lockedTarget != null) {
        AlertDialog(
            onDismissRequest = { passcodeTarget = null },
            icon = {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "Locked broadcast",
                    tint = MaterialTheme.colorScheme.primary
                )
            },
            title = {
                Text(
                    text = lockedTarget.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = passcodeDraft,
                        onValueChange = {
                            passcodeDraft = it
                            passcodeError = null
                        },
                        label = { Text("Passcode") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        isError = passcodeError != null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("studio_scanner_passcode_input")
                    )
                    if (passcodeError != null) {
                        Text(
                            text = passcodeError.orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val err = onConnectSource(lockedTarget, passcodeDraft.trim())
                        if (err.isNullOrBlank()) {
                            passcodeTarget = null
                            passcodeDraft = ""
                            passcodeError = null
                        } else {
                            passcodeError = err
                        }
                    },
                    enabled = passcodeDraft.isNotBlank(),
                    modifier = Modifier.testTag("studio_scanner_passcode_join_button")
                ) {
                    Text("Join")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { passcodeTarget = null },
                    modifier = Modifier.testTag("studio_scanner_passcode_cancel_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun ScannerSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)
    )
}

@Composable
private fun BroadcastSourceRow(
    item: UnifiedBroadcastSource,
    onClick: () -> Unit,
    onDisconnect: (() -> Unit)?
) {
    val iconBg = if (item.isConnected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val iconTint = if (item.isConnected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("studio_scanner_row_${item.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = CircleShape,
            color = iconBg,
            modifier = Modifier.size(40.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painter = categoryIconPainter(item.category),
                    contentDescription = item.category.label,
                    tint = iconTint,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (item.isConnected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val metaParts = buildList {
                if (item.senderName.isNotBlank()) add(item.senderName)
                add(item.channelBadge.label)
                if (item.subtitleTag.isNotBlank()) add(item.subtitleTag)
            }.joinToString(" · ")
            Text(
                text = metaParts,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (item.isPasswordProtected) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "Password protected",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }

            SignalStrengthBars(
                bars = item.signalBars,
                activeColor = if (item.isConnected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                inactiveColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )

            if (item.isConnected && onDisconnect != null) {
                TextButton(
                    onClick = onDisconnect,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("studio_scanner_disconnect_${item.id}")
                ) {
                    Text("Leave")
                }
            } else if (!item.isConnected) {
                val actionLabel = if (item.castSink != null || item.category == StudioBroadcastCategory.CAST) {
                    "Watch"
                } else {
                    "Join"
                }
                FilledTonalButton(
                    onClick = onClick,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier
                        .heightIn(min = 40.dp)
                        .testTag("studio_scanner_connect_${item.id}")
                ) {
                    Text(actionLabel, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun SignalStrengthBars(
    bars: Int,
    activeColor: Color,
    inactiveColor: Color,
    modifier: Modifier = Modifier
) {
    val clamped = bars.coerceIn(1, 4)
    Canvas(
        modifier = modifier
            .size(width = 18.dp, height = 16.dp)
            .clip(RoundedCornerShape(2.dp))
    ) {
        val totalBars = 4
        val gap = size.width * 0.12f
        val barWidth = (size.width - gap * (totalBars - 1)) / totalBars
        for (i in 0 until totalBars) {
            val fraction = (i + 1) / totalBars.toFloat()
            val barHeight = size.height * (0.28f + 0.72f * fraction)
            val left = i * (barWidth + gap)
            val top = size.height - barHeight
            drawRoundRect(
                color = if (i < clamped) activeColor else inactiveColor,
                topLeft = Offset(left, top),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

@Composable
private fun categoryIconPainter(category: StudioBroadcastCategory): Painter = when (category) {
    StudioBroadcastCategory.CAST -> painterResource(R.drawable.ic_cast)
    StudioBroadcastCategory.AUDIO_CAST -> painterResource(R.drawable.ic_speaker_group)
    StudioBroadcastCategory.SYNC_PLAY -> rememberVectorPainter(Icons.Default.PlayArrow)
    StudioBroadcastCategory.GROUP -> painterResource(R.drawable.ic_hub)
    StudioBroadcastCategory.QUICK_SHARE -> rememberVectorPainter(Icons.Default.Share)
    StudioBroadcastCategory.ALL -> painterResource(R.drawable.ic_speaker_group)
}
