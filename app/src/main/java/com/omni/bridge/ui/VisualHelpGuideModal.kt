package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.omni.bridge.FeatureSearchEntry
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.SmartHelpEngine
import com.omni.bridge.TransportType
import kotlin.math.cos
import kotlin.math.sin

enum class HelpCategory(val label: String, val iconRes: Int) {
    ALL("All Features", R.drawable.ic_auto_awesome),
    ROLES("Roles & Pairing", R.drawable.ic_devices),
    COMMS("Calls & SMS", R.drawable.ic_phone_in_talk),
    STUDIO("Studio & Groups", R.drawable.ic_speaker_group),
    POWER("Backpack & Keep-Alive", R.drawable.ic_battery_saver)
}

data class VisualHelpItem(
    val id: String,
    val category: HelpCategory,
    val title: String,
    val badge: String,
    val summary: String,
    val howToUse: String,
    val sketchType: HelpSketchType
)

enum class HelpSketchType {
    ROLES_BRIDGE,
    CALL_SMS_RELAY,
    STUDIO_SYNC_GROUP,
    HEADPHONE_SWITCH,
    BACKPACK_SHIELD,
    KEEP_ALIVE_PULSE
}

private val VISUAL_HELP_ITEMS = listOf(
    VisualHelpItem(
        id = "role_modes",
        category = HelpCategory.ROLES,
        title = "Role Pairing, Live PIN & QR",
        badge = "Devices",
        summary = "Pick Host or Receiver and scan via Bluetooth or Wi-Fi with zero clutter. Tapping a live peer verifies a shared 6-digit PIN or connects automatically via QR.",
        howToUse = "Add a Device -> choose Bluetooth or Wi-Fi -> tap peer or QR",
        sketchType = HelpSketchType.ROLES_BRIDGE
    ),
    VisualHelpItem(
        id = "call_sms_bridge",
        category = HelpCategory.COMMS,
        title = "Phone Hub, Call Info & Dual-SIM",
        badge = "Phone",
        summary = "Manage Recents, Contacts, and Messages directly from any connected device. Tap the info button on any call for full details, or search contacts directly in New SMS.",
        howToUse = "Phone tab -> Recents, Contacts, or Messages -> tap i or +",
        sketchType = HelpSketchType.CALL_SMS_RELAY
    ),
    VisualHelpItem(
        id = "studio_groups",
        category = HelpCategory.STUDIO,
        title = "Studio Deck, Mixer & Cast",
        badge = "Studio",
        summary = "Play synchronized audio or video across connected devices with drift control. Switch between Audio Cast, Screen Cast, and Camera & Mic Cast or open the OLED receiver.",
        howToUse = "Studio tab -> pick Live Play, Speakers/8D, Tune, or Cast",
        sketchType = HelpSketchType.STUDIO_SYNC_GROUP
    ),
    VisualHelpItem(
        id = "headphone_routing",
        category = HelpCategory.STUDIO,
        title = "Headphone Multipoint & Bypass",
        badge = "Audio",
        summary = "Keep earbuds paired to one device while tunneling calls and media from a second device. Eliminates Bluetooth audio drops when switching phones.",
        howToUse = "Settings -> Audio & Headphones -> choose routing mode",
        sketchType = HelpSketchType.HEADPHONE_SWITCH
    ),
    VisualHelpItem(
        id = "backpack_mode",
        category = HelpCategory.POWER,
        title = "Quick Switch, Quick Share & Bag Guard",
        badge = "Top Bar",
        summary = "Switch active peers or wake Remote Hotspot from the top pill. Use Quick Share for instant file drops and clipboard sync, or Bag Guard to dim your OLED display.",
        howToUse = "Tap Top Bar pill to switch peers, Share to drop files, or Bag icon",
        sketchType = HelpSketchType.BACKPACK_SHIELD
    ),
    VisualHelpItem(
        id = "keep_alive_health",
        category = HelpCategory.POWER,
        title = "Instant Wi-Fi Switch & Auto-Reconnect",
        badge = "Network",
        summary = "Switch any linked device instantly between Bluetooth, Same-Wi-Fi LAN, and Wi-Fi Direct from either phone. Auto-upgrades on the same Wi-Fi, auto-switches to Wi-Fi for Chat file sends, and auto-downloads incoming files.",
        howToUse = "Menu -> Connection Mode -> tap Switch to Wi-Fi or Bluetooth",
        sketchType = HelpSketchType.KEEP_ALIVE_PULSE
    ),
    VisualHelpItem(
        id = "bt_audio_accessories",
        category = HelpCategory.STUDIO,
        title = "Headset ANC, Spatial Audio & EQ",
        badge = "Headsets",
        summary = "Lists nearby Bluetooth headsets without auto-connecting—tap any accessory to connect manually and control ANC, 360° Spatial Audio, Game Mode, Multipoint, and 10-band EQ.",
        howToUse = "Add a Device -> Audio Accessory -> tap headset to connect",
        sketchType = HelpSketchType.HEADPHONE_SWITCH
    ),
    VisualHelpItem(
        id = "nearby_studio_discovery",
        category = HelpCategory.STUDIO,
        title = "Nearby Studio Broadcast & Discovery",
        badge = "Studio",
        summary = "Discover non-connected Studio sessions for Audio Share, Group, Sync Play, and Quick Share simultaneously over BLE beacons, Wi-Fi Direct DNS-SD, and LAN multicast.",
        howToUse = "Studio tab -> Receive Nearby or start Broadcast directly",
        sketchType = HelpSketchType.STUDIO_SYNC_GROUP
    ),
    VisualHelpItem(
        id = "fullscreen_touchpad",
        category = HelpCategory.ROLES,
        title = "Laptop-Grade Touchpad & Click Bar",
        badge = "Remote",
        summary = "DPI-normalized 3-zone acceleration cursor with VSync smoothing, ballistic 2-finger scroll, dedicated Left/Right physical click bar (hold Left to drag), and a tappable banner to request Remote Accessibility.",
        howToUse = "Device Page -> Trackpad -> move pointer, tap or hold Left Click to drag",
        sketchType = HelpSketchType.ROLES_BRIDGE
    ),
    VisualHelpItem(
        id = "bluetooth_speaker_mode",
        category = HelpCategory.STUDIO,
        title = "Bluetooth Speaker Mode (Android 8+)",
        badge = "Audio",
        summary = "Streams Media3 decoded audio over Bluetooth RFCOMM so any companion phone acts as a wireless speaker. Available on all Android versions and automatically selected on Android 8 and 9.",
        howToUse = "Studio -> Send -> pick BT Speaker -> tap BT Speaker tile",
        sketchType = HelpSketchType.HEADPHONE_SWITCH
    ),
    VisualHelpItem(
        id = "wifi_style_broadcast_scanner",
        category = HelpCategory.STUDIO,
        title = "Wi-Fi-Style Broadcast Scanner",
        badge = "Receive",
        summary = "Unified Receive scanner merges Cast, Audio Cast, Sync Play, Studio Groups, and Quick Share into Connected, Saved Devices, and Available Nearby with real signal bars and passcode unlock.",
        howToUse = "Studio -> Receive -> toggle Scan switch -> tap any broadcast to join",
        sketchType = HelpSketchType.STUDIO_SYNC_GROUP
    ),
    VisualHelpItem(
        id = "remote_action_prompts",
        category = HelpCategory.POWER,
        title = "Collaborative Remote Action Prompts",
        badge = "Security",
        summary = "When a paired peer requests storage access, remote hotspot activation, or touchpad Accessibility, the receiving phone displays an Allow/Deny dialog if open or a themed notification if backgrounded.",
        howToUse = "Tap Allow or Deny in the prompt or notification; radios revert automatically when done",
        sketchType = HelpSketchType.KEEP_ALIVE_PULSE
    ),
    VisualHelpItem(
        id = "remote_screen_anyscreen",
        category = HelpCategory.STUDIO,
        title = "Remote Screen & Browser Cast",
        badge = "Studio Cast",
        summary = "Streams hardware H.264 screen video and 48 kHz audio to Android devices or any browser. Automatically pauses input whenever a banking app opens.",
        howToUse = "Studio -> Cast -> Remote Screen or Open Cast Receiver",
        sketchType = HelpSketchType.ROLES_BRIDGE
    ),
    VisualHelpItem(
        id = "direct_chat_media_hub",
        category = HelpCategory.COMMS,
        title = "Per-Device Chat & Media Hub",
        badge = "Device Page",
        summary = "Paste clipboard text, send voice notes, or share photos, videos, and docs per device. Incoming files auto-download and can be saved to Downloads or forwarded.",
        howToUse = "Open Device Page -> Chat & Media Hub card -> Paste or Attach",
        sketchType = HelpSketchType.CALL_SMS_RELAY
    ),
    VisualHelpItem(
        id = "zero_trust_safety_numbers",
        category = HelpCategory.ROLES,
        title = "mTLS Pinning & Safety Numbers",
        badge = "Security",
        summary = "Protects every link with hardware-backed ECDSA certificates and XChaCha20-Poly1305 encryption. Compare or scan 40-digit Safety Numbers to mark devices trusted.",
        howToUse = "Device Page -> Connection Overview -> Safety Number",
        sketchType = HelpSketchType.BACKPACK_SHIELD
    ),
    VisualHelpItem(
        id = "caller_id_and_sms_voice",
        category = HelpCategory.COMMS,
        title = "Caller ID & SMS Voice Reader",
        badge = "Voice",
        summary = "Announces incoming callers on connected earphones or Receiver speakers while keeping your pocketed Host quiet. Tap any SMS speaker icon to read messages aloud.",
        howToUse = "Settings -> Notifications & OTP -> enable Voice Announcements",
        sketchType = HelpSketchType.HEADPHONE_SWITCH
    ),
    VisualHelpItem(
        id = "pro_tools_and_diagnostics",
        category = HelpCategory.POWER,
        title = "Pro Tools, FTPS & Diagnostics",
        badge = "Pro Tools",
        summary = "Tune Connection Priority and Hotspot Band, inspect live Latency Charts, host an encrypted FTPS server, or open the Protocol Packet Inspector.",
        howToUse = "Settings -> Pro & Advanced Settings -> choose tool or Inspect",
        sketchType = HelpSketchType.KEEP_ALIVE_PULSE
    ),
    VisualHelpItem(
        id = "clear_saved_devices",
        category = HelpCategory.ROLES,
        title = "Clear Saved Devices & Live Scans",
        badge = "Settings",
        summary = "Nearby discovery lists only live active devices currently in range. Use Clear Saved Devices in Settings anytime to wipe all paired phones, tablets, and headsets until you pair anew.",
        howToUse = "Settings -> Clear Saved Devices -> confirm reset",
        sketchType = HelpSketchType.ROLES_BRIDGE
    ),
    VisualHelpItem(
        id = "live_cached_file_viewer",
        category = HelpCategory.ROLES,
        title = "Live Cached Remote File Viewer",
        badge = "Files",
        summary = "Tap any remote photo, PDF, text/code file, or video/audio clip to view or stream it immediately into temporary private cache (200 MB LRU cap) without downloading first. Tap Download anytime to copy straight into Downloads/Bridge.",
        howToUse = "Files -> tap any file to live-view -> Save to Downloads or Settings -> Clear Preview Cache",
        sketchType = HelpSketchType.ROLES_BRIDGE
    ),
    VisualHelpItem(
        id = "simplified_studio_hub",
        category = HelpCategory.STUDIO,
        title = "4-Mode Studio Hub & Mixer",
        badge = "Studio",
        summary = "Choose Audio Share (Opus/ADPCM compressed over BT), Sync Play (multi-device media playback), Screen & Desktop Cast (adaptive bitrate), or Camera & Mic Cast (native Camera2 + webcam). Open the Mixer sheet when adjusting gain or EQ.",
        howToUse = "Studio -> Send -> pick 1 of 4 modes -> tap Mixer pill for volume and EQ",
        sketchType = HelpSketchType.STUDIO_SYNC_GROUP
    ),
    VisualHelpItem(
        id = "phone_link_desktop_shell",
        category = HelpCategory.ROLES,
        title = "Phone Link 2-Panel Desktop & Mouse Back",
        badge = "Desktop",
        summary = "On tablets and Android Desktop, a fixed left rail keeps phone status and live notifications pinned while the right pane shows Messages, Calls, Files, Studio, or Remote. Use the top-left Back button, mouse Side-Back button, Esc, or Alt+Left to navigate back.",
        howToUse = "Open on tablet/desktop -> click left rail or Back button / mouse side button",
        sketchType = HelpSketchType.ROLES_BRIDGE
    ),
    VisualHelpItem(
        id = "duplex_call_audio_relay",
        category = HelpCategory.COMMS,
        title = "Duplex Remote Call Audio Relay",
        badge = "Calls",
        summary = "Hear and speak on a phone call directly from your linked tablet or desktop. Uses native Bluetooth HFP when paired or switches automatically to encrypted duplex voice relay with echo cancellation over Wi-Fi/BT.",
        howToUse = "During an active call -> tap This Device on the call banner or dialer sheet",
        sketchType = HelpSketchType.CALL_SMS_RELAY
    ),
    VisualHelpItem(
        id = "radio_lease_pill",
        category = HelpCategory.POWER,
        title = "Radio Lease Status Pill",
        badge = "Network",
        summary = "Displays your live link transport (Bluetooth LE, Wi-Fi LAN, or Wi-Fi Direct) and active high-speed data leases. When file browsing or casting stops, Wi-Fi leases release automatically to save battery.",
        howToUse = "Check the pill in the top header bar to see active link speed and lease count",
        sketchType = HelpSketchType.KEEP_ALIVE_PULSE
    ),
    VisualHelpItem(
        id = "refresh_nearby_devices",
        category = HelpCategory.ROLES,
        title = "Clean Refresh & Pull-to-Refresh",
        badge = "Nearby",
        summary = "Clears stale offline peers and restarts Bluetooth, BLE, Wi-Fi LAN, and Wi-Fi Direct scans from scratch so only live reachable devices appear.",
        howToUse = "Add a Device -> Nearby Devices -> tap Refresh icon or pull down on My Devices",
        sketchType = HelpSketchType.ROLES_BRIDGE
    ),
    VisualHelpItem(
        id = "host_receiver_all_roles",
        category = HelpCategory.ROLES,
        title = "Both / Host / Receiver & All Roles",
        badge = "Discovery",
        summary = "Choose whether this device acts as Both, Host, or Receiver. Toggle All roles to see nearby peers regardless of role so two devices always discover each other.",
        howToUse = "Nearby Devices or Settings -> Network & Hotspot -> Discovery Role",
        sketchType = HelpSketchType.ROLES_BRIDGE
    ),
    VisualHelpItem(
        id = "connect_progress_monitor",
        category = HelpCategory.ROLES,
        title = "Live Connect Monitor & Cancel",
        badge = "Pairing",
        summary = "Shows each live step when connecting or joining Quick Share (Resolving, Joining Link, Connecting, Verifying, Syncing) with instant Cancel and Retry.",
        howToUse = "Tap Connect or Join -> track progress banner -> Cancel or Retry anytime",
        sketchType = HelpSketchType.KEEP_ALIVE_PULSE
    ),
    VisualHelpItem(
        id = "per_peer_access_switches",
        category = HelpCategory.POWER,
        title = "Calls, Contacts, SMS & Files Access",
        badge = "Privacy",
        summary = "Control exactly what each paired or nearby device can access. Disabling a toggle blocks sync packets immediately and returns HTTP 403 for remote file requests.",
        howToUse = "Nearby Devices, any device card, or Settings -> Default Nearby Access",
        sketchType = HelpSketchType.BACKPACK_SHIELD
    )
)

/**
 * Whole-page (on mobile) or centered popup modal (on tablet) displaying
 * graphical Canvas sketches and minimalist button explanations.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VisualHelpGuideModal(
    isExpandedScreen: Boolean,
    onDismiss: () -> Unit
) {
    var selectedCategory by remember { mutableStateOf(HelpCategory.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    val helpEngine = remember { SmartHelpEngine() }
    val searchResults = remember(searchQuery) {
        if (searchQuery.isBlank()) emptyList() else helpEngine.searchFeatures(searchQuery, limit = 12)
    }
    val filteredItems = remember(selectedCategory) {
        if (selectedCategory == HelpCategory.ALL) VISUAL_HELP_ITEMS
        else VISUAL_HELP_ITEMS.filter { it.category == selectedCategory }
    }

    val semantic = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(semantic.overlayScrim.copy(alpha = if (isExpandedScreen) 0.55f else 0.0f)),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                modifier = if (isExpandedScreen) {
                    Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxWidth(0.92f)
                        .fillMaxHeight(0.86f)
                        .clip(RoundedCornerShape(32.dp))
                } else {
                    Modifier.fillMaxSize()
                }.testTag("visual_help_guide_modal"),
                shape = if (isExpandedScreen) RoundedCornerShape(32.dp) else RoundedCornerShape(0.dp),
                color = MaterialTheme.colorScheme.background,
                tonalElevation = 0.dp
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Safe-Area Pixel Header with 48dp Top-Left Back Button
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        tonalElevation = 0.dp
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            com.omni.bridge.ui.components.SafeSubpageHeader(
                                title = "Button & Feature Guide",
                                onBack = onDismiss,
                                leadingPainter = painterResource(R.drawable.ic_auto_awesome),
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                applySafeTopInsets = !isExpandedScreen,
                                backTestTag = "close_visual_help_button"
                            )

                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = { Text("Find a Feature (e.g. OTP, hotspot, cast, FTPS)") },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Search,
                                        contentDescription = null
                                    )
                                },
                                trailingIcon = {
                                    if (searchQuery.isNotEmpty()) {
                                        IconButton(onClick = { searchQuery = "" }) {
                                            Icon(
                                                imageVector = Icons.Default.Clear,
                                                contentDescription = "Clear search"
                                            )
                                        }
                                    }
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp)
                                    .testTag("help_feature_search_input")
                            )

                            if (searchQuery.isBlank()) {
                                // Pill Category Selector (horizontally scrollable, non-truncating)
                                LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    contentPadding = PaddingValues(horizontal = 16.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 12.dp)
                                ) {
                                    items(HelpCategory.entries) { category ->
                                        val selected = selectedCategory == category
                                        FilterChip(
                                            selected = selected,
                                            onClick = { selectedCategory = category },
                                            shape = RoundedCornerShape(999.dp),
                                            label = {
                                                Text(
                                                    text = category.label,
                                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    painterResource(category.iconRes),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        )
                                    }
                                }
                            } else {
                                Spacer(modifier = Modifier.height(8.dp))
                            }
                        }
                    }

                    // Visual Help Cards List or "Find a Feature" Search Results
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp),
                        contentPadding = PaddingValues(vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        if (searchQuery.isNotBlank()) {
                            if (searchResults.isEmpty()) {
                                item {
                                    Surface(
                                        shape = RoundedCornerShape(24.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = "No matching features found for \"$searchQuery\". Try searching \"hotspot\", \"OTP\", \"cast\", or \"files\".",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(18.dp)
                                        )
                                    }
                                }
                            } else {
                                items(searchResults, key = { it.id }) { entry ->
                                    FeatureSearchResultCard(entry = entry)
                                }
                            }
                        } else {
                            items(filteredItems, key = { it.id }) { item ->
                                VisualHelpSketchCard(item = item)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FeatureSearchResultCard(entry: FeatureSearchEntry) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("help_search_result_${entry.id}"),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = entry.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = entry.category,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Text(
                text = entry.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Text(
                    text = "Open: ${entry.destinationRoute}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun VisualHelpSketchCard(item: VisualHelpItem) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("help_card_${item.id}"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Animated Graphical Sketch Canvas Banner
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(118.dp),
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                AnimatedFeatureSketchCanvas(sketchType = item.sketchType)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    item.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        item.badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            Text(
                item.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp
            )

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        painterResource(R.drawable.ic_touch_app),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        item.howToUse,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun AnimatedFeatureSketchCanvas(sketchType: HelpSketchType) {
    val infiniteTransition = rememberInfiniteTransition(label = "sketch_anim")
    val progress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "progress"
    )
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.85f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )

    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val secondary = MaterialTheme.colorScheme.secondary
    val onSurface = MaterialTheme.colorScheme.onSurface

    Canvas(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        val cy = size.height / 2f
        val leftX = size.width * 0.2f
        val rightX = size.width * 0.8f
        val midX = size.width * 0.5f

        // Background subtle rotating Material triangle
        rotate(degrees = progress * 360f, pivot = Offset(midX, cy)) {
            val triRadius = 34.dp.toPx()
            val path = Path().apply {
                for (i in 0..2) {
                    val angle = Math.toRadians((i * 120.0) - 90.0)
                    val x = midX + (triRadius * cos(angle)).toFloat()
                    val y = cy + (triRadius * sin(angle)).toFloat()
                    if (i == 0) moveTo(x, y) else lineTo(x, y)
                }
                close()
            }
            drawPath(path, color = primary.copy(alpha = 0.1f), style = Stroke(width = 3.dp.toPx()))
        }

        when (sketchType) {
            HelpSketchType.ROLES_BRIDGE -> {
                // Host phone on left, Companion tablet on right, bidirectional signal packets
                drawRoundRect(
                    color = primary,
                    topLeft = Offset(leftX - 18.dp.toPx(), cy - 28.dp.toPx()),
                    size = Size(36.dp.toPx(), 56.dp.toPx()),
                    cornerRadius = CornerRadius(8.dp.toPx()),
                    style = Stroke(width = 3.dp.toPx())
                )
                drawRoundRect(
                    color = tertiary,
                    topLeft = Offset(rightX - 30.dp.toPx(), cy - 24.dp.toPx()),
                    size = Size(60.dp.toPx(), 48.dp.toPx()),
                    cornerRadius = CornerRadius(10.dp.toPx()),
                    style = Stroke(width = 3.dp.toPx())
                )
                val packetX = leftX + (rightX - leftX) * progress
                drawLine(
                    color = primary.copy(alpha = 0.35f),
                    start = Offset(leftX + 22.dp.toPx(), cy),
                    end = Offset(rightX - 34.dp.toPx(), cy),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawCircle(color = primary, radius = 6.dp.toPx() * pulse, center = Offset(packetX, cy))
            }

            HelpSketchType.CALL_SMS_RELAY -> {
                // Incoming call wave -> Host SIM -> Companion headset/SMS bubble
                drawCircle(
                    color = primary.copy(alpha = 0.22f),
                    radius = 22.dp.toPx() * pulse,
                    center = Offset(leftX, cy)
                )
                drawCircle(color = primary, radius = 10.dp.toPx(), center = Offset(leftX, cy))
                val waveX = leftX + (rightX - leftX) * progress
                drawRoundRect(
                    color = tertiary,
                    topLeft = Offset(waveX - 12.dp.toPx(), cy - 8.dp.toPx()),
                    size = Size(24.dp.toPx(), 16.dp.toPx()),
                    cornerRadius = CornerRadius(6.dp.toPx())
                )
                drawCircle(
                    color = secondary,
                    radius = 16.dp.toPx(),
                    center = Offset(rightX, cy),
                    style = Stroke(width = 3.dp.toPx())
                )
            }

            HelpSketchType.STUDIO_SYNC_GROUP -> {
                // Central Studio broadcaster + 3 synchronized speaker nodes pulsing together
                drawCircle(color = primary, radius = 14.dp.toPx() * pulse, center = Offset(leftX, cy))
                val targets = listOf(
                    Offset(rightX, cy - 24.dp.toPx()),
                    Offset(rightX, cy),
                    Offset(rightX, cy + 24.dp.toPx())
                )
                targets.forEach { target ->
                    drawLine(
                        color = tertiary.copy(alpha = 0.45f),
                        start = Offset(leftX + 14.dp.toPx(), cy),
                        end = target,
                        strokeWidth = 2.dp.toPx()
                    )
                    val dotX = leftX + (target.x - leftX) * progress
                    val dotY = cy + (target.y - cy) * progress
                    drawCircle(color = tertiary, radius = 4.dp.toPx(), center = Offset(dotX, dotY))
                    drawCircle(color = secondary, radius = 8.dp.toPx() * pulse, center = target)
                }
            }

            HelpSketchType.HEADPHONE_SWITCH -> {
                // Two phones routing into one central headphone arc
                drawRoundRect(
                    color = primary,
                    topLeft = Offset(leftX - 14.dp.toPx(), cy - 22.dp.toPx()),
                    size = Size(28.dp.toPx(), 44.dp.toPx()),
                    cornerRadius = CornerRadius(6.dp.toPx()),
                    style = Stroke(width = 2.5.dp.toPx())
                )
                drawRoundRect(
                    color = secondary,
                    topLeft = Offset(rightX - 14.dp.toPx(), cy - 22.dp.toPx()),
                    size = Size(28.dp.toPx(), 44.dp.toPx()),
                    cornerRadius = CornerRadius(6.dp.toPx()),
                    style = Stroke(width = 2.5.dp.toPx())
                )
                drawCircle(
                    color = tertiary,
                    radius = 18.dp.toPx() * pulse,
                    center = Offset(midX, cy),
                    style = Stroke(width = 3.5.dp.toPx())
                )
            }

            HelpSketchType.BACKPACK_SHIELD -> {
                // Dimmed OLED shield protecting battery/thermals
                drawRoundRect(
                    color = onSurface.copy(alpha = 0.2f),
                    topLeft = Offset(midX - 24.dp.toPx(), cy - 30.dp.toPx()),
                    size = Size(48.dp.toPx(), 60.dp.toPx()),
                    cornerRadius = CornerRadius(12.dp.toPx())
                )
                drawCircle(
                    color = primary,
                    radius = 18.dp.toPx() * pulse,
                    center = Offset(midX, cy),
                    style = Stroke(width = 3.dp.toPx())
                )
            }

            HelpSketchType.KEEP_ALIVE_PULSE -> {
                // Heartbeat ECG wave between two nodes
                drawCircle(color = primary, radius = 9.dp.toPx(), center = Offset(leftX, cy))
                drawCircle(color = tertiary, radius = 9.dp.toPx(), center = Offset(rightX, cy))
                val path = Path().apply {
                    moveTo(leftX + 12.dp.toPx(), cy)
                    lineTo(midX - 24.dp.toPx(), cy)
                    lineTo(midX - 10.dp.toPx(), cy - 18.dp.toPx() * pulse)
                    lineTo(midX + 6.dp.toPx(), cy + 18.dp.toPx() * pulse)
                    lineTo(midX + 20.dp.toPx(), cy)
                    lineTo(rightX - 12.dp.toPx(), cy)
                }
                drawPath(path, color = primary, style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round))
            }
        }
    }
}
