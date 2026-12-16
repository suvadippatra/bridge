package com.omni.bridge.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.R
import com.omni.bridge.TransportType

/**
 * Persistent top navigation bar for the Right Workspace Pane on Tablets, Foldables, and Android Desktop/DeX.
 * Guarantees an always-reachable `48dp` clickable `[← Back]` mouse button, clear breadcrumb trail,
 * live [RadioLeaseStatusPill], sidebar toggle, and Settings shortcut.
 */
@Composable
fun DesktopNavigationHeaderBar(
    breadcrumb: String,
    canGoBack: Boolean,
    isLeftRailVisible: Boolean,
    activeTransport: TransportType,
    activePeerCount: Int,
    activeLeaseSummary: String? = null,
    onBackClick: () -> Unit,
    onToggleLeftRail: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag("desktop_navigation_header_bar")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 54.dp)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 1. Always-visible 48dp clickable Back button for mouse/DeX navigation
            FilledTonalIconButton(
                onClick = onBackClick,
                enabled = canGoBack,
                modifier = Modifier
                    .size(48.dp)
                    .alpha(if (canGoBack) 1f else 0.38f)
                    .testTag("desktop_mouse_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Navigate back",
                    modifier = Modifier.size(20.dp)
                )
            }

            // 2. Toggle Left Device Rail button
            IconButton(
                onClick = onToggleLeftRail,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("desktop_toggle_left_rail_button")
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_phone_android),
                    contentDescription = if (isLeftRailVisible) "Hide device panel" else "Show device panel",
                    tint = if (isLeftRailVisible) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp)
                )
            }

            // 3. Breadcrumb Title (e.g., "Files › DCIM › Camera" or "Messages › Mom")
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = breadcrumb,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .testTag("desktop_navigation_breadcrumb")
                )
            }

            // 4. Live Radio Lease Status Pill
            RadioLeaseStatusPill(
                activeTransport = activeTransport,
                activePeerCount = activePeerCount,
                activeLeaseSummary = activeLeaseSummary
            )

            // 5. Settings shortcut
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("desktop_header_settings_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Settings",
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
