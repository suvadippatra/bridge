package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackpackLockOverlay(
    batteryPercent: Int? = null,
    temperatureCelsius: Float? = null,
    peerName: String?,
    isStudyFocusDndEnabled: Boolean = false,
    onToggleStudyFocusDnd: ((Boolean) -> Unit)? = null,
    onExitBackpackMode: () -> Unit
) {
    var currentTimeMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var holdProgress by remember { mutableFloatStateOf(0f) }
    var isHolding by remember { mutableStateOf(false) }
    var dragAccumulator by remember { mutableFloatStateOf(0f) }
    var pillWidthPx by remember { mutableFloatStateOf(1f) }
    var studyFocusDnd by remember(isStudyFocusDndEnabled) { mutableStateOf(isStudyFocusDndEnabled) }

    LaunchedEffect(Unit) {
        while (true) {
            currentTimeMillis = System.currentTimeMillis()
            delay(10_000L)
        }
    }

    LaunchedEffect(isHolding) {
        if (isHolding) {
            val startMs = System.currentTimeMillis()
            val durationMs = 2000f
            while (isHolding) {
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                holdProgress = (elapsed / durationMs).coerceIn(0f, 1f)
                if (holdProgress >= 1f) {
                    isHolding = false
                    holdProgress = 0f
                    onExitBackpackMode()
                    break
                }
                delay(30L)
            }
        } else {
            holdProgress = 0f
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "backpack_lock_radar")
    val ringScale by infiniteTransition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1.18f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ring_scale"
    )
    val ringAlpha by infiniteTransition.animateFloat(
        initialValue = 0.18f,
        targetValue = 0.55f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ring_alpha"
    )

    val formattedTime = remember(currentTimeMillis) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(currentTimeMillis))
    }

    val tempFormatted = temperatureCelsius?.let { String.format(Locale.US, "%.1f°C", it) }
    val semanticColors = LocalBridgeSemanticColors.current
    val accentPrimary = MaterialTheme.colorScheme.primary
    val accentOnline = semanticColors.statusOnline
    val textColor = MaterialTheme.colorScheme.onBackground

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .pointerInput(Unit) {
                detectTapGestures { /* Swallow stray bag touches */ }
            }
            .testTag("backpack_lock_overlay"),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .widthIn(max = 460.dp)
                .padding(horizontal = 28.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top minimal header: Clock + Bag Telemetry
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.displayMedium.copy(
                        fontSize = 52.sp,
                        fontWeight = FontWeight.Light,
                        fontFamily = FontFamily.Monospace
                    ),
                    color = textColor.copy(alpha = 0.85f)
                )
                if (batteryPercent != null || tempFormatted != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.testTag("backpack_telemetry_row")
                    ) {
                        if (batteryPercent != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_battery_charging_full),
                                    contentDescription = "Battery",
                                    tint = accentOnline.copy(alpha = 0.85f),
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "$batteryPercent%",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = textColor.copy(alpha = 0.78f),
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        if (batteryPercent != null && tempFormatted != null) {
                            Text(
                                text = "·",
                                color = textColor.copy(alpha = 0.4f)
                            )
                        }
                        if (tempFormatted != null && temperatureCelsius != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_thermostat),
                                    contentDescription = "Bag Temperature",
                                    tint = if (temperatureCelsius >= 40f) semanticColors.statusError else accentPrimary.copy(alpha = 0.85f),
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = tempFormatted,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = textColor.copy(alpha = 0.78f),
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }

            // Center Breathing Radar / Lock Ring Animation
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                Box(
                    modifier = Modifier.size(200.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val baseRadius = size.minDimension * 0.34f

                        drawCircle(
                            color = accentPrimary.copy(alpha = ringAlpha * 0.45f),
                            radius = baseRadius * ringScale * 1.18f,
                            center = center,
                            style = Stroke(width = 2.dp.toPx())
                        )
                        drawCircle(
                            color = accentOnline.copy(alpha = ringAlpha),
                            radius = baseRadius * ringScale,
                            center = center,
                            style = Stroke(width = 3.dp.toPx())
                        )
                        drawCircle(
                            color = textColor.copy(alpha = 0.14f),
                            radius = baseRadius * 0.78f,
                            center = center,
                            style = Stroke(width = 1.5.dp.toPx())
                        )
                        if (holdProgress > 0f) {
                            drawArc(
                                color = accentOnline,
                                startAngle = -90f,
                                sweepAngle = 360f * holdProgress,
                                useCenter = false,
                                style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
                            )
                        }
                    }

                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.size(76.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(R.drawable.ic_backpack),
                                contentDescription = "Backpack Mode Armed",
                                tint = accentOnline,
                                modifier = Modifier.size(34.dp)
                            )
                        }
                    }
                }

                Text(
                    text = "Bag & Pocket Screen Guard Active",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor.copy(alpha = 0.92f)
                )

                Text(
                    text = "Keeps this screen dark inside your bag or pocket, blocks accidental touches, and silences speaker ringtones while calls & SMS bridge to your companion device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = textColor.copy(alpha = 0.72f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.padding(horizontal = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_shield),
                            contentDescription = null,
                            tint = accentOnline,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Silent Speaker Firewall Armed · Headphone Only",
                            style = MaterialTheme.typography.labelMedium,
                            color = accentOnline,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.testTag("backpack_study_focus_dnd_toggle")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_notifications_off),
                            contentDescription = null,
                            tint = if (studyFocusDnd) accentPrimary else textColor.copy(alpha = 0.7f),
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Study Focus (DND)",
                            style = MaterialTheme.typography.labelMedium,
                            color = textColor.copy(alpha = 0.88f)
                        )
                        Switch(
                            checked = studyFocusDnd,
                            onCheckedChange = { enabled ->
                                studyFocusDnd = enabled
                                onToggleStudyFocusDnd?.invoke(enabled)
                            }
                        )
                    }
                }

                if (!peerName.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_headset),
                            contentDescription = null,
                            tint = textColor.copy(alpha = 0.55f),
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "Bridged to $peerName",
                            style = MaterialTheme.typography.bodySmall,
                            color = textColor.copy(alpha = 0.55f)
                        )
                    }
                }
            }

            // Bottom Double-Tap, Slide, or Hold Pill Button + Quick Exit Button
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    onClick = onExitBackpackMode,
                    shape = RoundedCornerShape(999.dp),
                    color = accentOnline.copy(alpha = 0.2f),
                    modifier = Modifier.testTag("quick_exit_backpack_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_lock_open),
                            contentDescription = null,
                            tint = accentOnline,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Exit Backpack Mode Now",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = accentOnline
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.9f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .onSizeChanged { size ->
                            pillWidthPx = size.width.toFloat().coerceAtLeast(1f)
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    isHolding = true
                                    try {
                                        tryAwaitRelease()
                                    } finally {
                                        isHolding = false
                                    }
                                },
                                onDoubleTap = {
                                    onExitBackpackMode()
                                }
                            )
                        }
                        .pointerInput(pillWidthPx) {
                            val thresholdPx = (pillWidthPx * 0.85f).coerceAtLeast(120f)
                            detectHorizontalDragGestures(
                                onDragEnd = {
                                    if (dragAccumulator >= thresholdPx) {
                                        onExitBackpackMode()
                                    }
                                    dragAccumulator = 0f
                                    holdProgress = 0f
                                },
                                onDragCancel = {
                                    dragAccumulator = 0f
                                    holdProgress = 0f
                                },
                                onHorizontalDrag = { _, dragAmount ->
                                    dragAccumulator += kotlin.math.abs(dragAmount)
                                    holdProgress = (dragAccumulator / thresholdPx).coerceIn(0f, 1f)
                                    if (dragAccumulator >= thresholdPx) {
                                        dragAccumulator = 0f
                                        holdProgress = 0f
                                        onExitBackpackMode()
                                    }
                                }
                            )
                        }
                        .testTag("exit_backpack_lock_button")
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_lock_open),
                                contentDescription = "Exit Bag Guard",
                                tint = accentOnline,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Double-Tap, Slide, or Hold 2s to Unlock",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor.copy(alpha = 0.92f)
                            )
                        }
                    }
                }

                if (holdProgress > 0f) {
                    LinearProgressIndicator(
                        progress = { holdProgress },
                        modifier = Modifier
                            .fillMaxWidth(0.75f)
                            .height(4.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = accentOnline,
                        trackColor = textColor.copy(alpha = 0.12f)
                    )
                } else {
                    Spacer(modifier = Modifier.height(4.dp))
                }
            }
        }
    }
}
