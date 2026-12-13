package com.omni.bridge.ui.components

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.transport.NetworkTelemetryDashboardState
import com.omni.bridge.transport.NetworkTelemetryPoint
import java.util.Locale
import kotlin.math.roundToInt

enum class TelemetrySeriesFilter(val label: String) {
    DUAL("Dual View"),
    THROUGHPUT("Throughput"),
    LATENCY("Latency")
}

/**
 * Interactive real-time Network Throughput & Latency Visual Connection Dashboard
 * for the active WebSocket (`wss://` / `ws://`) and peer P2P transport session.
 * Features:
 * - CartesianGrid dashed reference lines
 * - Monotone cubic Bézier AreaChart for TX + RX throughput with gradient fill
 * - Monotone cubic Bézier LineChart + active dots for RTT Latency (ms)
 * - Interactive touch/drag crosshair tooltip inspecting exact point values
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TelemetryChartDashboardCard(
    telemetry: NetworkTelemetryDashboardState,
    modifier: Modifier = Modifier,
    compactMode: Boolean = false,
    title: String = "Throughput & Latency"
) {
    var selectedFilter by remember { mutableStateOf(TelemetrySeriesFilter.DUAL) }
    var inspectedIndex by remember { mutableIntStateOf(-1) }

    val points = telemetry.points
    val activePoint: NetworkTelemetryPoint? = remember(points, inspectedIndex) {
        if (points.isEmpty()) null
        else if (inspectedIndex in points.indices) points[inspectedIndex]
        else points.lastOrNull()
    }

    val throughputColor = MaterialTheme.colorScheme.primary
    val rxColor = MaterialTheme.colorScheme.secondary
    val latencyColor = MaterialTheme.colorScheme.tertiary
    val gridColor = MaterialTheme.colorScheme.outlineVariant

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("recharts_connection_dashboard_card"),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(if (compactMode) 12.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Top Header Row: Title + Active Session Protocol Pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(R.drawable.ic_timeline),
                                contentDescription = "Connection Telemetry",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (telemetry.isWebSocketSessionActive || telemetry.activeProtocolLabel != "Standby") {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    if (telemetry.isWebSocketSessionActive || telemetry.activeProtocolLabel != "Standby") {
                                        com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current.statusOnline
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    }
                                )
                        )
                        Text(
                            text = telemetry.activeProtocolLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (telemetry.isWebSocketSessionActive || telemetry.activeProtocolLabel != "Standby") {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            // 3 Live Metric Tiles (Speed, Latency, Jitter) — concise labels that never break or clip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TelemetryMetricPill(
                    title = "Speed",
                    value = formatThroughputLabel(activePoint?.totalMbps ?: telemetry.currentThroughputMbps),
                    accentColor = throughputColor,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("recharts_metric_throughput")
                )
                TelemetryMetricPill(
                    title = "Latency",
                    value = "${(activePoint?.latencyMs?.roundToInt() ?: telemetry.currentLatencyMs)} ms",
                    accentColor = latencyColor,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("recharts_metric_latency")
                )
                TelemetryMetricPill(
                    title = "Jitter",
                    value = "±${(activePoint?.jitterMs?.roundToInt() ?: telemetry.currentJitterMs)} ms",
                    accentColor = rxColor,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("recharts_metric_jitter")
                )
            }

            // Interactive Dual-Series Canvas Container
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (compactMode) 144.dp else 172.dp)
                    .testTag("recharts_canvas_surface")
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(points.size) {
                                detectTapGestures(
                                    onPress = { offset ->
                                        if (points.isNotEmpty() && size.width > 0) {
                                            val frac = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                            inspectedIndex = (frac * (points.size - 1)).roundToInt()
                                            tryAwaitRelease()
                                            inspectedIndex = -1
                                        }
                                    }
                                )
                            }
                            .pointerInput(points.size) {
                                detectHorizontalDragGestures(
                                    onDragEnd = { inspectedIndex = -1 },
                                    onDragCancel = { inspectedIndex = -1 },
                                    onHorizontalDrag = { change, _ ->
                                        if (points.isNotEmpty() && size.width > 0) {
                                            val frac = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                                            inspectedIndex = (frac * (points.size - 1)).roundToInt()
                                        }
                                    }
                                )
                            }
                            .padding(horizontal = 12.dp, vertical = 14.dp)
                    ) {
                        val w = size.width
                        val h = size.height
                        if (w <= 0f || h <= 0f || points.isEmpty()) return@Canvas

                        val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
                        // CartesianGrid (4 horizontal reference lines + vertical guides)
                        for (row in 0..3) {
                            val y = h * (row / 3f)
                            drawLine(
                                color = gridColor.copy(alpha = 0.45f),
                                start = Offset(0f, y),
                                end = Offset(w, y),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = dashEffect
                            )
                        }
                        for (col in 1..3) {
                            val x = w * (col / 4f)
                            drawLine(
                                color = gridColor.copy(alpha = 0.25f),
                                start = Offset(x, 0f),
                                end = Offset(x, h),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = dashEffect
                            )
                        }

                        val maxKbps = (points.maxOfOrNull { it.txKbps + it.rxKbps } ?: 500f).coerceAtLeast(200f) * 1.15f
                        val maxLatMs = (points.maxOfOrNull { it.latencyMs } ?: 50f).coerceAtLeast(30f) * 1.2f
                        val stepX = if (points.size > 1) w / (points.size - 1).toFloat() else w

                        // 1. Throughput Monotone Cubic Area Spline (TX + RX)
                        if (selectedFilter != TelemetrySeriesFilter.LATENCY) {
                            val throughputCoords = points.mapIndexed { i, pt ->
                                val combinedKbps = pt.txKbps + pt.rxKbps
                                val normY = (combinedKbps / maxKbps).coerceIn(0f, 1f)
                                Offset(i * stepX, h - (normY * (h - 6.dp.toPx())) - 3.dp.toPx())
                            }
                            val strokePath = buildMonotoneCubicPath(throughputCoords)
                            val fillPath = Path().apply {
                                addPath(strokePath)
                                lineTo(throughputCoords.last().x, h)
                                lineTo(throughputCoords.first().x, h)
                                close()
                            }
                            drawPath(
                                path = fillPath,
                                brush = Brush.verticalGradient(
                                    colors = listOf(
                                        throughputColor.copy(alpha = 0.36f),
                                        throughputColor.copy(alpha = 0.04f)
                                    ),
                                    startY = 0f,
                                    endY = h
                                )
                            )
                            drawPath(
                                path = strokePath,
                                color = throughputColor,
                                style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                            )

                            // RX Sub-Series Spline
                            val rxCoords = points.mapIndexed { i, pt ->
                                val normY = (pt.rxKbps / maxKbps).coerceIn(0f, 1f)
                                Offset(i * stepX, h - (normY * (h - 6.dp.toPx())) - 3.dp.toPx())
                            }
                            val rxPath = buildMonotoneCubicPath(rxCoords)
                            drawPath(
                                path = rxPath,
                                color = rxColor.copy(alpha = 0.78f),
                                style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
                            )
                        }

                        // 2. Latency Monotone Cubic Line + Active Dots
                        if (selectedFilter != TelemetrySeriesFilter.THROUGHPUT) {
                            val latencyCoords = points.mapIndexed { i, pt ->
                                val normY = (pt.latencyMs / maxLatMs).coerceIn(0f, 1f)
                                Offset(i * stepX, h - (normY * (h - 10.dp.toPx())) - 5.dp.toPx())
                            }
                            val latPath = buildMonotoneCubicPath(latencyCoords)
                            drawPath(
                                path = latPath,
                                color = latencyColor,
                                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                            )
                            latencyCoords.forEachIndexed { idx, offset ->
                                if (idx == latencyCoords.lastIndex || idx == inspectedIndex || idx % 4 == 0) {
                                    drawCircle(
                                        color = latencyColor,
                                        radius = if (idx == inspectedIndex) 4.5.dp.toPx() else 2.8.dp.toPx(),
                                        center = offset
                                    )
                                }
                            }
                        }

                        // 3. Crosshair Cursor on Touch/Hover
                        if (inspectedIndex in points.indices) {
                            val cursorX = inspectedIndex * stepX
                            drawLine(
                                color = throughputColor.copy(alpha = 0.75f),
                                start = Offset(cursorX, 0f),
                                end = Offset(cursorX, h),
                                strokeWidth = 1.5.dp.toPx(),
                                pathEffect = dashEffect
                            )
                            val pt = points[inspectedIndex]
                            val tpY = h - (((pt.txKbps + pt.rxKbps) / maxKbps).coerceIn(0f, 1f) * (h - 6.dp.toPx())) - 3.dp.toPx()
                            drawCircle(
                                color = throughputColor.copy(alpha = 0.28f),
                                radius = 7.dp.toPx(),
                                center = Offset(cursorX, tpY)
                            )
                            drawCircle(
                                color = throughputColor,
                                radius = 4.dp.toPx(),
                                center = Offset(cursorX, tpY)
                            )
                        }
                    }

                    // Floating Tooltip Pill when user touches/drags the chart
                    if (inspectedIndex in points.indices && activePoint != null) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f),
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp)
                                .testTag("recharts_active_tooltip")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = activePoint.timeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.inverseOnSurface
                                )
                                Text(
                                    text = "TX ${activePoint.txKbps.roundToInt()}kbps · RX ${activePoint.rxKbps.roundToInt()}kbps",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.inverseOnSurface
                                )
                                Text(
                                    text = "${activePoint.latencyMs.roundToInt()}ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.inversePrimary
                                )
                            }
                        }
                    }
                }
            }

            // Full-Width Equal-Weight Segmented Series Filter Bar (eliminates vertical chip wrapping)
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TelemetrySeriesFilter.entries.forEach { mode ->
                        val selected = selectedFilter == mode
                        Surface(
                            shape = RoundedCornerShape(11.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                Color.Transparent
                            },
                            onClick = { selectedFilter = mode },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("recharts_filter_${mode.name.lowercase()}")
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 6.dp, vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // Dedicated Bottom Legend & Peak Readout Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LegendDotItem(color = throughputColor, label = "TX/RX")
                    LegendDotItem(color = latencyColor, label = "Latency")
                }

                Text(
                    text = "Peak ${String.format(Locale.US, "%.1f", telemetry.peakThroughputMbps)} Mbps",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun TelemetryMetricPill(
    title: String,
    value: String,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(accentColor)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun LegendDotItem(
    color: Color,
    label: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false
        )
    }
}

private fun buildMonotoneCubicPath(points: List<Offset>): Path {
    val path = Path()
    if (points.isEmpty()) return path
    path.moveTo(points.first().x, points.first().y)
    if (points.size == 1) return path
    for (i in 0 until points.size - 1) {
        val p0 = points[i]
        val p1 = points[i + 1]
        val midX = (p0.x + p1.x) / 2f
        path.cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
    }
    return path
}

private fun formatThroughputLabel(mbps: Float): String {
    return if (mbps >= 1f) {
        String.format(Locale.US, "%.2f Mbps", mbps)
    } else {
        val kbps = (mbps * 1000f).roundToInt()
        "$kbps kbps"
    }
}
