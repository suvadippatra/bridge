package com.omni.bridge.ui.device

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.omni.bridge.R
import com.omni.bridge.RemoteEngineMode
import com.omni.bridge.ui.MultiTouchTrackpadSurface
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.BridgeTheme
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import com.omni.bridge.ui.theme.MaterialThemePalette
import com.omni.bridge.ui.theme.resolveUseDarkTheme

/**
 * Dedicated full-screen edge-to-edge Dialog hosting [MultiTouchTrackpadSurface]
 * with Back/Home/Recents/Keyboard controls, accessibility status indicator, and inline theme switch.
 */
@Composable
fun DedicatedTrackpadDialog(
    displayName: String,
    engineMode: RemoteEngineMode,
    isHostAccessibilityReady: Boolean = true,
    appThemeMode: AppThemeMode = AppThemeMode.NIGHT,
    appFontPreset: AppFontPreset = AppFontPreset.PREMIUM,
    dynamicColor: Boolean = true,
    materialPalette: MaterialThemePalette = MaterialThemePalette.COBALT_BRIDGE,
    onSendRemoteInputJson: (String) -> Unit,
    onRequestHostAccessibility: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val initialDark = resolveUseDarkTheme(appThemeMode)
    var isPadDark by remember(initialDark) { mutableStateOf(initialDark) }
    var showKeyboardRow by remember { mutableStateOf(false) }
    var keyboardDraft by remember { mutableStateOf("") }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        BridgeTheme(
            themeMode = if (isPadDark) AppThemeMode.NIGHT else AppThemeMode.DAY,
            fontPreset = appFontPreset,
            dynamicColor = dynamicColor,
            materialPalette = materialPalette
        ) {
            val semantic = LocalBridgeSemanticColors.current
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("dedicated_trackpad_dialog"),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .systemBarsPadding()
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        tonalElevation = 2.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isHostAccessibilityReady) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                semantic.statusWarning
                                            }
                                        )
                                        .testTag("dedicated_trackpad_accessibility_dot")
                                )
                                Text(
                                    text = displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { onSendRemoteInputJson("""{"type":"key","key":"back"}""") },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_back")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Back",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { onSendRemoteInputJson("""{"type":"key","key":"home"}""") },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_home")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Home,
                                        contentDescription = "Home",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { onSendRemoteInputJson("""{"type":"key","key":"recents"}""") },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_recents")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_view_carousel),
                                        contentDescription = "Recents",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { showKeyboardRow = !showKeyboardRow },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_keyboard")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_keyboard),
                                        contentDescription = "Remote Keyboard",
                                        tint = if (showKeyboardRow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { isPadDark = !isPadDark },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_theme_toggle")
                                ) {
                                    Icon(
                                        painter = painterResource(
                                            if (isPadDark) R.drawable.ic_light_mode else R.drawable.ic_dark_mode
                                        ),
                                        contentDescription = if (isPadDark) "Switch Trackpad to Light Mode" else "Switch Trackpad to Dark Mode",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                IconButton(
                                    onClick = onDismiss,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("dedicated_trackpad_close_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Exit Trackpad",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    AnimatedVisibility(visible = showKeyboardRow) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = keyboardDraft,
                                    onValueChange = { keyboardDraft = it },
                                    placeholder = { Text("Type text to send...", maxLines = 1) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("dedicated_trackpad_keyboard_input")
                                )
                                Button(
                                    onClick = {
                                        val clean = keyboardDraft
                                        if (clean.isNotEmpty()) {
                                            val escaped = org.json.JSONObject.quote(clean)
                                            onSendRemoteInputJson("""{"type":"text","value":$escaped}""")
                                            keyboardDraft = ""
                                        }
                                    },
                                    enabled = keyboardDraft.isNotEmpty(),
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("dedicated_trackpad_keyboard_send")
                                ) {
                                    Text("Send", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }

                    if (!isHostAccessibilityReady) {
                        Surface(
                            onClick = onRequestHostAccessibility,
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("dedicated_trackpad_accessibility_notice")
                        ) {
                            Text(
                                text = "Tap to request Accessibility Control on $displayName",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    MultiTouchTrackpadSurface(
                        engineMode = engineMode,
                        onSendRemoteInputJson = onSendRemoteInputJson,
                        fullScreenMode = true,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                }
            }
        }
    }
}
