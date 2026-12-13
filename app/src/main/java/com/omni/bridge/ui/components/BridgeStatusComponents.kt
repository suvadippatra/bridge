package com.omni.bridge.ui.components

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omni.bridge.BridgeStringProvider
import com.omni.bridge.BridgeVocabKey
import com.omni.bridge.DefaultBridgeStringProvider
import com.omni.bridge.ui.theme.JetBrainsMonoFamily
import java.util.Locale

private const val STATUS_ANIM_DURATION_MS = 220

/**
 * Single-priority background status states ordered from highest to lowest priority:
 * `ERROR > BANKING_PAUSE > CONNECTING_AUTO_HEAL > POCKET_MODE_ACTIVE > NONE`.
 */
enum class BackgroundStatusState(val priority: Int) {
    NONE(0),
    POCKET_MODE_ACTIVE(1),
    CONNECTING_AUTO_HEAL(2),
    BANKING_PAUSE(3),
    ERROR(4)
}

/**
 * Resolves the single highest-priority [BackgroundStatusState] to surface in [BackgroundStatusPill].
 */
fun resolveHighestPriorityBackgroundStatus(
    hasError: Boolean = false,
    isBankingPaused: Boolean = false,
    isConnectingAutoHeal: Boolean = false,
    isPocketModeActive: Boolean = false
): BackgroundStatusState = when {
    hasError -> BackgroundStatusState.ERROR
    isBankingPaused -> BackgroundStatusState.BANKING_PAUSE
    isConnectingAutoHeal -> BackgroundStatusState.CONNECTING_AUTO_HEAL
    isPocketModeActive -> BackgroundStatusState.POCKET_MODE_ACTIVE
    else -> BackgroundStatusState.NONE
}

private data class BackgroundPillVisuals(
    val icon: ImageVector? = null,
    val iconRes: Int? = null,
    val title: String,
    val subtitle: String,
    val containerColor: Color,
    val contentColor: Color
) {
    @Composable
    fun iconPainter(): Painter = icon?.let { rememberVectorPainter(it) } ?: painterResource(iconRes!!)
}

/**
 * Unified background status pill enforcing single-priority visibility:
 * `ERROR > BANKING_PAUSE > CONNECTING_AUTO_HEAL > POCKET_MODE_ACTIVE > NONE`
 * with `tween(220, easing = FastOutSlowInEasing)` transitions.
 */
@Composable
fun BackgroundStatusPill(
    status: BackgroundStatusState,
    modifier: Modifier = Modifier,
    errorDetail: String? = null,
    strings: BridgeStringProvider = DefaultBridgeStringProvider,
    onClick: (() -> Unit)? = null
) {
    val animSpec = tween<androidx.compose.ui.unit.IntSize>(
        durationMillis = STATUS_ANIM_DURATION_MS,
        easing = FastOutSlowInEasing
    )
    val fadeSpec = tween<Float>(
        durationMillis = STATUS_ANIM_DURATION_MS,
        easing = FastOutSlowInEasing
    )

    AnimatedVisibility(
        visible = status != BackgroundStatusState.NONE,
        enter = fadeIn(animationSpec = fadeSpec) + expandVertically(animationSpec = animSpec),
        exit = fadeOut(animationSpec = fadeSpec) + shrinkVertically(animationSpec = animSpec),
        modifier = modifier.testTag("background_status_pill")
    ) {
        AnimatedContent(
            targetState = status,
            transitionSpec = {
                fadeIn(animationSpec = fadeSpec) togetherWith fadeOut(animationSpec = fadeSpec)
            },
            label = "background_status_content"
        ) { activeState ->
            if (activeState != BackgroundStatusState.NONE) {
                val visuals = backgroundVisualsFor(activeState, errorDetail, strings)
                val bgColor by animateColorAsState(
                    targetValue = visuals.containerColor,
                    animationSpec = tween(STATUS_ANIM_DURATION_MS, easing = FastOutSlowInEasing),
                    label = "bg_status_color"
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = bgColor,
                    contentColor = visuals.contentColor,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(50))
                        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            painter = visuals.iconPainter(),
                            contentDescription = visuals.title,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = visuals.title,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = visuals.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = visuals.contentColor.copy(alpha = 0.85f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun backgroundVisualsFor(
    status: BackgroundStatusState,
    errorDetail: String?,
    strings: BridgeStringProvider
): BackgroundPillVisuals {
    val scheme = MaterialTheme.colorScheme
    return when (status) {
        BackgroundStatusState.ERROR -> BackgroundPillVisuals(
            iconRes = R.drawable.ic_error_outline_rounded,
            title = strings.get(BridgeVocabKey.BG_ERROR_TITLE),
            subtitle = errorDetail?.takeIf { it.isNotBlank() }
                ?: strings.get(BridgeVocabKey.BG_ERROR_SUBTITLE),
            containerColor = scheme.errorContainer,
            contentColor = scheme.onErrorContainer
        )
        BackgroundStatusState.BANKING_PAUSE -> BackgroundPillVisuals(
            icon = Icons.Rounded.Lock,
            title = strings.get(BridgeVocabKey.BG_BANKING_PAUSE_TITLE),
            subtitle = strings.get(BridgeVocabKey.BG_BANKING_PAUSE_SUBTITLE),
            containerColor = scheme.tertiaryContainer,
            contentColor = scheme.onTertiaryContainer
        )
        BackgroundStatusState.CONNECTING_AUTO_HEAL -> BackgroundPillVisuals(
            iconRes = R.drawable.ic_sync_rounded,
            title = strings.get(BridgeVocabKey.BG_AUTO_HEAL_TITLE),
            subtitle = strings.get(BridgeVocabKey.BG_AUTO_HEAL_SUBTITLE),
            containerColor = scheme.primaryContainer,
            contentColor = scheme.onPrimaryContainer
        )
        BackgroundStatusState.POCKET_MODE_ACTIVE -> BackgroundPillVisuals(
            iconRes = R.drawable.ic_battery_saver_rounded,
            title = strings.get(BridgeVocabKey.BG_POCKET_MODE_TITLE),
            subtitle = strings.get(BridgeVocabKey.BG_POCKET_MODE_SUBTITLE),
            containerColor = scheme.secondaryContainer,
            contentColor = scheme.onSecondaryContainer
        )
        BackgroundStatusState.NONE -> BackgroundPillVisuals(
            iconRes = R.drawable.ic_sync_rounded,
            title = "",
            subtitle = "",
            containerColor = scheme.surfaceContainer,
            contentColor = scheme.onSurface
        )
    }
}

enum class LinkLoadTier {
    IDLE,
    LIGHT,
    BUSY,
    SATURATED
}

fun inferLinkLoadTier(throughputKbps: Float): LinkLoadTier = when {
    throughputKbps <= 1f -> LinkLoadTier.IDLE
    throughputKbps < 1_500f -> LinkLoadTier.LIGHT
    throughputKbps < 15_000f -> LinkLoadTier.BUSY
    else -> LinkLoadTier.SATURATED
}

fun formatCompactThroughput(throughputKbps: Float): String {
    val safeKbps = throughputKbps.coerceAtLeast(0f)
    return when {
        safeKbps < 1f -> "0 Kbps"
        safeKbps < 1_000f -> String.format(Locale.US, "%.0f Kbps", safeKbps)
        else -> String.format(Locale.US, "%.1f Mbps", safeKbps / 1_000f)
    }
}

/**
 * Compact monospace pill (`JetBrainsMonoFamily`) displaying current link load and rate.
 */
@Composable
fun LinkLoadBadge(
    throughputKbps: Float,
    modifier: Modifier = Modifier,
    tier: LinkLoadTier = inferLinkLoadTier(throughputKbps),
    strings: BridgeStringProvider = DefaultBridgeStringProvider
) {
    val scheme = MaterialTheme.colorScheme
    val (containerColor, contentColor, dotColor, tierLabel) = when (tier) {
        LinkLoadTier.IDLE -> Quad(
            scheme.surfaceContainerHigh,
            scheme.onSurfaceVariant,
            scheme.outline,
            strings.get(BridgeVocabKey.LINK_LOAD_IDLE)
        )
        LinkLoadTier.LIGHT -> Quad(
            scheme.secondaryContainer,
            scheme.onSecondaryContainer,
            scheme.secondary,
            strings.get(BridgeVocabKey.LINK_LOAD_LIGHT)
        )
        LinkLoadTier.BUSY -> Quad(
            scheme.primaryContainer,
            scheme.onPrimaryContainer,
            scheme.primary,
            strings.get(BridgeVocabKey.LINK_LOAD_BUSY)
        )
        LinkLoadTier.SATURATED -> Quad(
            scheme.tertiaryContainer,
            scheme.onTertiaryContainer,
            scheme.tertiary,
            strings.get(BridgeVocabKey.LINK_LOAD_SATURATED)
        )
    }

    val text = if (tier == LinkLoadTier.IDLE) {
        tierLabel
    } else {
        "$tierLabel · ${formatCompactThroughput(throughputKbps)}"
    }

    Surface(
        modifier = modifier.testTag("link_load_badge"),
        shape = RoundedCornerShape(50),
        color = containerColor,
        contentColor = contentColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = text,
                fontFamily = JetBrainsMonoFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 11.sp,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

enum class CasualConnectionKind {
    WIFI_STRONG,
    WIFI_GOOD,
    BLUETOOTH_ECO,
    USB_CABLE,
    HOTSPOT,
    WIFI_DIRECT,
    OFFLINE
}

/**
 * Apple-simple casual connection monitor pill (`"Wi-Fi · Strong"`, `"Bluetooth Eco"`, `"USB Cable"`)
 * paired with a calm switch banner when a faster or more stable transport is available.
 */
@Composable
fun CasualConnectionMonitorPill(
    connectionKind: CasualConnectionKind,
    modifier: Modifier = Modifier,
    throughputKbps: Float = 0f,
    switchBannerMessage: String? = null,
    switchActionLabel: String? = null,
    strings: BridgeStringProvider = DefaultBridgeStringProvider,
    onSwitchClick: (() -> Unit)? = null,
    onDismissSwitchBanner: (() -> Unit)? = null
) {
    val scheme = MaterialTheme.colorScheme
    val (label, icon) = when (connectionKind) {
        CasualConnectionKind.WIFI_STRONG ->
            strings.get(BridgeVocabKey.CONNECTION_WIFI_STRONG) to painterResource(R.drawable.ic_wifi_rounded)
        CasualConnectionKind.WIFI_GOOD ->
            strings.get(BridgeVocabKey.CONNECTION_WIFI_GOOD) to painterResource(R.drawable.ic_wifi_rounded)
        CasualConnectionKind.BLUETOOTH_ECO ->
            strings.get(BridgeVocabKey.CONNECTION_BLUETOOTH_ECO) to painterResource(R.drawable.ic_bluetooth_rounded)
        CasualConnectionKind.USB_CABLE ->
            strings.get(BridgeVocabKey.CONNECTION_USB_CABLE) to painterResource(R.drawable.ic_cable_rounded)
        CasualConnectionKind.HOTSPOT ->
            strings.get(BridgeVocabKey.CONNECTION_HOTSPOT) to painterResource(R.drawable.ic_wifi_tethering_rounded)
        CasualConnectionKind.WIFI_DIRECT ->
            strings.get(BridgeVocabKey.CONNECTION_DIRECT) to painterResource(R.drawable.ic_wifi_rounded)
        CasualConnectionKind.OFFLINE ->
            strings.get(BridgeVocabKey.OFFLINE) to painterResource(R.drawable.ic_wifi_off_rounded)
    }

    val isOffline = connectionKind == CasualConnectionKind.OFFLINE
    val pillBg = if (isOffline) scheme.surfaceContainerHigh else scheme.surfaceContainerHighest
    val pillFg = if (isOffline) scheme.onSurfaceVariant else scheme.onSurface

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("casual_connection_monitor_pill"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = pillBg,
            contentColor = pillFg,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    painter = icon,
                    contentDescription = label,
                    tint = if (isOffline) scheme.onSurfaceVariant else scheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (!isOffline) {
                    LinkLoadBadge(throughputKbps = throughputKbps, strings = strings)
                }
            }
        }

        val bannerFade = tween<Float>(STATUS_ANIM_DURATION_MS, easing = FastOutSlowInEasing)
        val bannerSize = tween<androidx.compose.ui.unit.IntSize>(
            STATUS_ANIM_DURATION_MS,
            easing = FastOutSlowInEasing
        )

        AnimatedVisibility(
            visible = !switchBannerMessage.isNullOrBlank(),
            enter = fadeIn(bannerFade) + expandVertically(bannerSize),
            exit = fadeOut(bannerFade) + shrinkVertically(bannerSize)
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = scheme.primaryContainer.copy(alpha = 0.65f),
                contentColor = scheme.onPrimaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("casual_switch_banner")
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_swap_horiz_rounded),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = switchBannerMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (onSwitchClick != null) {
                        TextButton(onClick = onSwitchClick) {
                            Text(
                                text = switchActionLabel ?: strings.get(BridgeVocabKey.SWITCH_ACTION),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                    if (onDismissSwitchBanner != null) {
                        IconButton(
                            onClick = onDismissSwitchBanner,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = strings.get(BridgeVocabKey.SMART_HELP_DISMISS),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 5-transport matrix chips rendered in [ProConnectionMonitorCard].
 */
enum class ProTransportChip(val code: String) {
    USB("USB"),
    P2P("P2P"),
    AP("AP"),
    LAN("LAN"),
    BT("BT")
}

enum class ProChipStatus {
    ACTIVE,
    AVAILABLE,
    STANDBY
}

data class TransportEscalationEvent(
    val timestampLabel: String,
    val fromTransport: String,
    val toTransport: String,
    val reason: String
)

data class ProConnectionMonitorState(
    val chipStates: Map<ProTransportChip, ProChipStatus> = ProTransportChip.entries.associateWith { ProChipStatus.STANDBY },
    val txKbps: Float = 0f,
    val rxKbps: Float = 0f,
    val jitterMs: Int = 0,
    val dropsCount: Int = 0,
    val escalationLog: List<TransportEscalationEvent> = emptyList()
)

/**
 * Pro telemetry card showing:
 * - 5-chip transport matrix (`USB | P2P | AP | LAN | BT`)
 * - Live Tx / Rx Kbps, jitter (ms), and packet drops
 * - Recent transport escalation log
 */
@Composable
fun ProConnectionMonitorCard(
    state: ProConnectionMonitorState,
    modifier: Modifier = Modifier,
    strings: BridgeStringProvider = DefaultBridgeStringProvider
) {
    val scheme = MaterialTheme.colorScheme

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("pro_connection_monitor_card"),
        shape = RoundedCornerShape(22.dp),
        color = scheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = strings.get(BridgeVocabKey.PRO_MONITOR_TITLE),
                    style = MaterialTheme.typography.titleMedium
                )
                LinkLoadBadge(
                    throughputKbps = state.txKbps + state.rxKbps,
                    strings = strings
                )
            }

            // 5-Chip Matrix: USB | P2P | AP | LAN | BT
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("pro_transport_matrix"),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ProTransportChip.entries.forEach { chip ->
                    val chipStatus = state.chipStates[chip] ?: ProChipStatus.STANDBY
                    ProMatrixChip(
                        code = chip.code,
                        status = chipStatus,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Telemetry Metrics Strip: TX | RX | JITTER | DROPS
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(scheme.surfaceContainer)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                ProMetricCell(
                    label = strings.get(BridgeVocabKey.PRO_TX),
                    value = formatKbpsMetric(state.txKbps)
                )
                ProMetricCell(
                    label = strings.get(BridgeVocabKey.PRO_RX),
                    value = formatKbpsMetric(state.rxKbps)
                )
                ProMetricCell(
                    label = strings.get(BridgeVocabKey.PRO_JITTER),
                    value = "${state.jitterMs.coerceAtLeast(0)} ms"
                )
                ProMetricCell(
                    label = strings.get(BridgeVocabKey.PRO_DROPS),
                    value = "${state.dropsCount.coerceAtLeast(0)}",
                    highlightError = state.dropsCount > 0
                )
            }

            // Escalation Log
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = strings.get(BridgeVocabKey.PRO_ESCALATION_LOG),
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.onSurfaceVariant
                )
                if (state.escalationLog.isEmpty()) {
                    Text(
                        text = strings.get(BridgeVocabKey.PRO_NO_EVENTS),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )
                } else {
                    state.escalationLog.take(5).forEach { event ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = event.timestampLabel,
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 11.sp,
                                color = scheme.onSurfaceVariant
                            )
                            Text(
                                text = "${event.fromTransport}→${event.toTransport}",
                                fontFamily = JetBrainsMonoFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                color = scheme.primary
                            )
                            Text(
                                text = event.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProMatrixChip(
    code: String,
    status: ProChipStatus,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val (bg, fg, border) = when (status) {
        ProChipStatus.ACTIVE -> Triple(scheme.primaryContainer, scheme.onPrimaryContainer, scheme.primary)
        ProChipStatus.AVAILABLE -> Triple(scheme.surfaceContainerHighest, scheme.onSurface, scheme.outlineVariant)
        ProChipStatus.STANDBY -> Triple(scheme.surfaceContainerLow, scheme.onSurfaceVariant.copy(alpha = 0.6f), Color.Transparent)
    }

    Surface(
        modifier = modifier.height(34.dp),
        shape = RoundedCornerShape(10.dp),
        color = bg,
        contentColor = fg,
        border = if (border != Color.Transparent) BorderStroke(1.dp, border) else null
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = code,
                fontFamily = JetBrainsMonoFamily,
                fontWeight = if (status == ProChipStatus.ACTIVE) FontWeight.Medium else FontWeight.Normal,
                fontSize = 12.sp,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun ProMetricCell(
    label: String,
    value: String,
    highlightError: Boolean = false
) {
    val scheme = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.Start) {
        Text(
            text = label,
            fontFamily = JetBrainsMonoFamily,
            fontSize = 10.sp,
            color = scheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            fontFamily = JetBrainsMonoFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 12.sp,
            color = if (highlightError) scheme.error else scheme.onSurface,
            maxLines = 1,
            softWrap = false
        )
    }
}

private fun formatKbpsMetric(kbps: Float): String {
    val safe = kbps.coerceAtLeast(0f)
    return String.format(Locale.US, "%.0f Kbps", safe)
}
