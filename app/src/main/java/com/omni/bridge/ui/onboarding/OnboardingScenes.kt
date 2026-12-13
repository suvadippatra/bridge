package com.omni.bridge.ui.onboarding

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Ambient full-card sweeping wave backdrop that spans edge-to-edge behind the card content.
 * Uses pure 2D vector paths (zero radialGradient/offscreen shaders, zero background circles)
 * so transitions stay smooth at 60fps even on Android 8 devices.
 */
@Composable
fun OnboardingCardAmbientBackdrop(
    isActive: Boolean = true,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val secondary = MaterialTheme.colorScheme.secondary

    val drift = if (isActive) {
        val transition = rememberInfiniteTransition(label = "card_ambient_drift")
        val animated by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 5600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "card_ambient_phase"
        )
        animated
    } else {
        0.25f
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val angle = drift * 2.0 * Math.PI
        val swayX = sin(angle).toFloat() * 14.dp.toPx()
        val swayY = cos(angle).toFloat() * 10.dp.toPx()

        // Subtle sweeping accent ribbon across the upper card
        val topWave = Path().apply {
            moveTo(-16.dp.toPx(), h * 0.22f + swayY * 0.5f)
            cubicTo(
                w * 0.30f + swayX,
                h * 0.12f - swayY * 0.6f,
                w * 0.70f - swayX,
                h * 0.32f + swayY * 0.6f,
                w + 16.dp.toPx(),
                h * 0.20f - swayY * 0.4f
            )
        }
        drawPath(
            path = topWave,
            color = primary.copy(alpha = 0.08f),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )

        // Subtle sweeping accent ribbon across the lower card
        val bottomWave = Path().apply {
            moveTo(-16.dp.toPx(), h * 0.80f - swayY * 0.4f)
            cubicTo(
                w * 0.35f - swayX,
                h * 0.88f + swayY * 0.5f,
                w * 0.65f + swayX,
                h * 0.70f - swayY * 0.5f,
                w + 16.dp.toPx(),
                h * 0.78f + swayY * 0.4f
            )
        }
        drawPath(
            path = bottomWave,
            color = tertiary.copy(alpha = 0.08f),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )

        // Subtle 4-point diamond glints near card corners (pure vector paths, Android 8 safe)
        val glints = listOf(
            Offset(w * 0.12f + swayX * 0.35f, h * 0.15f + swayY * 0.35f) to primary.copy(alpha = 0.22f),
            Offset(w * 0.88f - swayX * 0.40f, h * 0.17f - swayY * 0.30f) to tertiary.copy(alpha = 0.22f),
            Offset(w * 0.15f - swayX * 0.30f, h * 0.85f - swayY * 0.35f) to secondary.copy(alpha = 0.20f),
            Offset(w * 0.86f + swayX * 0.35f, h * 0.83f + swayY * 0.30f) to primary.copy(alpha = 0.20f)
        )
        glints.forEachIndexed { idx, (center, color) ->
            val r = (4.dp.toPx() + 1.5.dp.toPx() * sin(angle + idx * 1.5).toFloat())
            val diamond = Path().apply {
                moveTo(center.x, center.y - r)
                lineTo(center.x + r * 0.65f, center.y)
                lineTo(center.x, center.y + r)
                lineTo(center.x - r * 0.65f, center.y)
                close()
            }
            drawPath(path = diamond, color = color)
        }
    }
}

/**
 * 5 Distinct Full-Width Story Animations for the 5 Permission Onboarding Cards:
 * - Renders directly over the whole card surface with zero inner dark box or border.
 * - Uses pure 2D vector Canvas primitives (zero radialGradient/offscreen shaders) so animations
 *   run smoothly at 60fps even on Android 8 devices.
 */
@Composable
fun OnboardingScene(
    stepId: String,
    isActive: Boolean = true,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val secondary = MaterialTheme.colorScheme.secondary
    val outline = MaterialTheme.colorScheme.outline

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(188.dp),
        contentAlignment = Alignment.Center
    ) {
        when (stepId) {
            "bluetooth_wifi" -> DiscoverySonarScene(primary, tertiary, outline, isActive)
            "calls_contacts" -> RingingCallHandoffScene(primary, tertiary, secondary, isActive)
            "sms_otp" -> SmsOtpAutoCopyScene(primary, tertiary, outline, isActive)
            "storage_files" -> CurvedFileStreamScene(primary, tertiary, secondary, isActive)
            else -> BellAndBatteryShieldScene(primary, tertiary, secondary, outline, isActive)
        }
    }
}

@Composable
private fun DiscoverySonarScene(
    primary: Color,
    tertiary: Color,
    outline: Color,
    isActive: Boolean
) {
    val phase = if (isActive) {
        val transition = rememberInfiniteTransition(label = "sonar_scene")
        val animated by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2400, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "sonar_phase"
        )
        animated
    } else {
        0.5f
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val safeMarginX = 28.dp.toPx()
        val safeMarginY = 14.dp.toPx()
        val usableW = (size.width - safeMarginX * 2f).coerceAtLeast(60.dp.toPx())
        val leftX = safeMarginX + usableW * 0.10f
        val rightX = safeMarginX + usableW * 0.90f
        val midX = (leftX + rightX) / 2f
        val cy = size.height / 2f
        val maxHalfHeight = (size.height / 2f - safeMarginY).coerceAtLeast(18.dp.toPx())

        val phoneHalfH = minOf(19.dp.toPx(), maxHalfHeight * 0.72f)
        val phoneHalfW = 11.dp.toPx()
        val tabletHalfH = minOf(22.dp.toPx(), maxHalfHeight * 0.80f)
        val tabletHalfW = 16.dp.toPx()

        // Strictly bounded circular halo around Left Sender Phone (guaranteed <= maxHalfHeight * 0.88f)
        val haloPulse = 0.86f + 0.14f * sin(phase * 2 * Math.PI).toFloat()
        val maxHaloR = minOf(23.dp.toPx(), maxHalfHeight * 0.85f, leftX - 4.dp.toPx())
        drawCircle(
            color = primary.copy(alpha = 0.14f),
            radius = maxHaloR * haloPulse,
            center = Offset(leftX, cy)
        )
        drawCircle(
            color = primary.copy(alpha = 0.24f),
            radius = maxHaloR * 0.72f * haloPulse,
            center = Offset(leftX, cy),
            style = Stroke(width = 1.4.dp.toPx())
        )

        // Left Sender Phone silhouette
        drawRoundRect(
            color = primary.copy(alpha = 0.20f),
            topLeft = Offset(leftX - phoneHalfW, cy - phoneHalfH),
            size = Size(phoneHalfW * 2f, phoneHalfH * 2f),
            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
        )
        drawRoundRect(
            color = primary,
            topLeft = Offset(leftX - phoneHalfW, cy - phoneHalfH),
            size = Size(phoneHalfW * 2f, phoneHalfH * 2f),
            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
            style = Stroke(width = 2.2.dp.toPx())
        )
        drawCircle(
            color = primary,
            radius = 2.dp.toPx(),
            center = Offset(leftX, cy - phoneHalfH + 5.dp.toPx())
        )

        // 3 Uncropped Circular Wavelet Arcs radiating from Phone toward Tablet
        // Using a narrow 44-degree sweep (-22..+22 deg) and bounding r * sin(22 deg) <= maxHalfHeight * 0.82f
        val beamStartX = leftX + phoneHalfW + 6.dp.toPx()
        val beamEndX = rightX - tabletHalfW - 8.dp.toPx()
        val spanW = (beamEndX - beamStartX).coerceAtLeast(24.dp.toPx())
        val maxVerticalSafeR = (maxHalfHeight * 0.82f) / 0.42f
        val maxSafeArcRadius = minOf(spanW * 0.82f, maxVerticalSafeR)

        for (i in 0..2) {
            val p = (phase + i * 0.33f) % 1f
            val minR = 10.dp.toPx()
            val r = (minR + (maxSafeArcRadius - minR) * p).coerceAtLeast(minR)
            val arcCenterX = beamStartX - r * 0.22f
            drawArc(
                color = primary.copy(alpha = (1f - p) * 0.78f),
                startAngle = -22f,
                sweepAngle = 44f,
                useCenter = false,
                topLeft = Offset(arcCenterX - r, cy - r),
                size = Size(r * 2f, r * 2f),
                style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round)
            )
        }

        // Circular dotted carrier line + traveling handshake orb between Phone and Tablet
        drawLine(
            color = outline.copy(alpha = 0.25f),
            start = Offset(beamStartX, cy),
            end = Offset(beamEndX, cy),
            strokeWidth = 1.6.dp.toPx(),
            cap = StrokeCap.Round
        )

        // Center Circular Signal Node
        drawCircle(
            color = primary.copy(alpha = 0.15f),
            radius = 12.dp.toPx(),
            center = Offset(midX, cy)
        )

        val packetX = beamStartX + spanW * phase
        drawCircle(
            color = tertiary.copy(alpha = 0.30f),
            radius = 8.dp.toPx(),
            center = Offset(packetX, cy)
        )
        drawCircle(
            color = tertiary,
            radius = 4.2.dp.toPx(),
            center = Offset(packetX, cy)
        )

        // Right Receiver Tablet silhouette with circular resonance ring
        val glow = (0.50f + 0.50f * sin(phase * 2 * Math.PI).toFloat()).coerceIn(0.4f, 1f)
        drawCircle(
            color = tertiary.copy(alpha = 0.14f * glow),
            radius = minOf(24.dp.toPx(), maxHalfHeight * 0.86f),
            center = Offset(rightX, cy)
        )
        drawRoundRect(
            color = tertiary.copy(alpha = 0.20f * glow),
            topLeft = Offset(rightX - tabletHalfW, cy - tabletHalfH),
            size = Size(tabletHalfW * 2f, tabletHalfH * 2f),
            cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx())
        )
        drawRoundRect(
            color = tertiary.copy(alpha = glow),
            topLeft = Offset(rightX - tabletHalfW, cy - tabletHalfH),
            size = Size(tabletHalfW * 2f, tabletHalfH * 2f),
            cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx()),
            style = Stroke(width = 2.4.dp.toPx())
        )
        drawCircle(
            color = tertiary.copy(alpha = 0.7f),
            radius = 2.4.dp.toPx(),
            center = Offset(rightX, cy + tabletHalfH - 5.dp.toPx())
        )
    }
}

@Composable
private fun RingingCallHandoffScene(
    primary: Color,
    tertiary: Color,
    secondary: Color,
    isActive: Boolean
) {
    val shake: Float
    val wavePhase: Float
    if (isActive) {
        val transition = rememberInfiniteTransition(label = "call_scene")
        val s by transition.animateFloat(
            initialValue = -7f,
            targetValue = 7f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "phone_shake"
        )
        val w by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "voice_wave"
        )
        shake = s
        wavePhase = w
    } else {
        shake = 0f
        wavePhase = 0.5f
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val leftX = size.width * 0.16f
        val rightX = size.width * 0.84f
        val cy = size.height / 2f

        // Circular halo around ringing SIM phone
        drawCircle(
            color = primary.copy(alpha = 0.14f),
            radius = 24.dp.toPx(),
            center = Offset(leftX, cy)
        )

        rotate(degrees = shake, pivot = Offset(leftX, cy)) {
            drawRoundRect(
                color = primary.copy(alpha = 0.22f),
                topLeft = Offset(leftX - 12.dp.toPx(), cy - 20.dp.toPx()),
                size = Size(24.dp.toPx(), 40.dp.toPx()),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
            )
            drawRoundRect(
                color = primary,
                topLeft = Offset(leftX - 12.dp.toPx(), cy - 20.dp.toPx()),
                size = Size(24.dp.toPx(), 40.dp.toPx()),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                style = Stroke(width = 2.2.dp.toPx())
            )
        }

        // Animated Live Voice Waveform across center bridge
        val startWaveX = size.width * 0.31f
        val endWaveX = size.width * 0.69f
        val barCount = 9
        val spacing = (endWaveX - startWaveX) / barCount
        for (i in 0 until barCount) {
            val angle = (wavePhase * 2 * Math.PI) + (i * 0.65)
            val amp = (5.dp.toPx() + 13.dp.toPx() * abs(sin(angle)).toFloat())
            val bx = startWaveX + i * spacing
            drawLine(
                color = if (i % 2 == 0) primary else tertiary,
                start = Offset(bx, cy - amp),
                end = Offset(bx, cy + amp),
                strokeWidth = 3.5.dp.toPx(),
                cap = StrokeCap.Round
            )
        }

        // Answering Circular Handset Orb on Right
        val pulseR = 17.dp.toPx() + 3.5.dp.toPx() * sin(wavePhase * 2 * Math.PI).toFloat()
        drawCircle(
            color = tertiary.copy(alpha = 0.22f),
            radius = pulseR + 5.dp.toPx(),
            center = Offset(rightX, cy)
        )
        drawCircle(
            color = tertiary,
            radius = 15.dp.toPx(),
            center = Offset(rightX, cy)
        )
        drawCircle(
            color = secondary,
            radius = 5.dp.toPx(),
            center = Offset(rightX, cy)
        )
    }
}

@Composable
private fun SmsOtpAutoCopyScene(
    primary: Color,
    tertiary: Color,
    outline: Color,
    isActive: Boolean
) {
    val progress = if (isActive) {
        val transition = rememberInfiniteTransition(label = "otp_scene")
        val p by transition.animateFloat(
            initialValue = 0f,
            targetValue = 6.5f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "otp_digits"
        )
        p
    } else {
        6f
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val cy = size.height / 2f
        val boxWidth = 24.dp.toPx()
        val boxHeight = 32.dp.toPx()
        val gap = 7.dp.toPx()
        val totalW = 6 * boxWidth + 5 * gap
        val startX = (size.width - totalW) / 2f

        for (i in 0 until 6) {
            val x = startX + i * (boxWidth + gap)
            val filled = progress >= (i + 0.6f)
            drawRoundRect(
                color = if (filled) primary.copy(alpha = 0.22f) else outline.copy(alpha = 0.12f),
                topLeft = Offset(x, cy - boxHeight / 2f),
                size = Size(boxWidth, boxHeight),
                cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx())
            )
            drawRoundRect(
                color = if (filled) primary else outline.copy(alpha = 0.45f),
                topLeft = Offset(x, cy - boxHeight / 2f),
                size = Size(boxWidth, boxHeight),
                cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx()),
                style = Stroke(width = if (filled) 2.dp.toPx() else 1.2.dp.toPx())
            )
            if (filled) {
                drawCircle(
                    color = if (i >= 4) tertiary else primary,
                    radius = 4.5.dp.toPx(),
                    center = Offset(x + boxWidth / 2f, cy)
                )
            }
        }
    }
}

@Composable
private fun CurvedFileStreamScene(
    primary: Color,
    tertiary: Color,
    secondary: Color,
    isActive: Boolean
) {
    val flight = if (isActive) {
        val transition = rememberInfiniteTransition(label = "file_scene")
        val f by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "file_flight"
        )
        f
    } else {
        0.5f
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val startX = size.width * 0.16f
        val endX = size.width * 0.84f
        val cy = size.height * 0.60f
        val arcPeakY = (cy - 26.dp.toPx()).coerceAtLeast(16.dp.toPx())

        drawCircle(
            color = primary.copy(alpha = 0.14f),
            radius = 23.dp.toPx(),
            center = Offset(startX, cy - 2.dp.toPx())
        )
        drawRoundRect(
            color = primary.copy(alpha = 0.24f),
            topLeft = Offset(startX - 17.dp.toPx(), cy - 15.dp.toPx()),
            size = Size(34.dp.toPx(), 26.dp.toPx()),
            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
        )
        drawRoundRect(
            color = primary,
            topLeft = Offset(startX - 17.dp.toPx(), cy - 15.dp.toPx()),
            size = Size(34.dp.toPx(), 26.dp.toPx()),
            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
            style = Stroke(width = 2.dp.toPx())
        )

        val curve = Path().apply {
            moveTo(startX + 19.dp.toPx(), cy)
            quadraticTo(
                size.width * 0.5f,
                arcPeakY,
                endX - 21.dp.toPx(),
                cy
            )
        }
        drawPath(
            path = curve,
            color = primary.copy(alpha = 0.28f),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )

        for (idx in 0..2) {
            val t = (flight + idx * 0.33f) % 1f
            val oneMinusT = 1f - t
            val p0x = startX + 19.dp.toPx()
            val p1x = size.width * 0.5f
            val p2x = endX - 21.dp.toPx()
            val px = oneMinusT * oneMinusT * p0x + 2 * oneMinusT * t * p1x + t * t * p2x
            val py = oneMinusT * oneMinusT * cy + 2 * oneMinusT * t * arcPeakY + t * t * cy

            drawCircle(
                color = (if (idx % 2 == 0) primary else tertiary).copy(alpha = 0.25f),
                radius = 10.dp.toPx(),
                center = Offset(px, py)
            )
            drawCircle(
                color = if (idx % 2 == 0) primary else tertiary,
                radius = 5.5.dp.toPx(),
                center = Offset(px, py)
            )
        }

        drawCircle(
            color = tertiary.copy(alpha = 0.14f),
            radius = 24.dp.toPx(),
            center = Offset(endX, cy - 2.dp.toPx())
        )
        drawRoundRect(
            color = secondary.copy(alpha = 0.22f),
            topLeft = Offset(endX - 19.dp.toPx(), cy - 17.dp.toPx()),
            size = Size(38.dp.toPx(), 30.dp.toPx()),
            cornerRadius = CornerRadius(7.dp.toPx(), 7.dp.toPx())
        )
        drawRoundRect(
            color = tertiary,
            topLeft = Offset(endX - 19.dp.toPx(), cy - 17.dp.toPx()),
            size = Size(38.dp.toPx(), 30.dp.toPx()),
            cornerRadius = CornerRadius(7.dp.toPx(), 7.dp.toPx()),
            style = Stroke(width = 2.2.dp.toPx())
        )
    }
}

/**
 * Redesigned Step 5 (`notif_battery`) Animation (fixes Screenshot 3):
 * - Matches the device-to-device Material 3 aesthetic of Steps 1-4.
 * - Left: Sender phone with pulsing circular notification bell badge & concentric wave rings.
 * - Center: Floating Material 3 Notification Pill Card (with circular avatar dot + two crisp message lines)
 *   gliding smoothly along an orbital circular bridge.
 * - Right: Companion Tablet / Backpack Shield with animated circular power aura and vertical/segmented
 *   M3 battery core pulsing with unrestricted energy.
 */
@Composable
private fun BellAndBatteryShieldScene(
    primary: Color,
    tertiary: Color,
    secondary: Color,
    outline: Color,
    isActive: Boolean
) {
    val flowPhase: Float
    val pulse: Float
    if (isActive) {
        val transition = rememberInfiniteTransition(label = "bell_battery_scene")
        val f by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2500, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "notif_flow_phase"
        )
        val p by transition.animateFloat(
            initialValue = 0.88f,
            targetValue = 1.12f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "notif_pulse"
        )
        flowPhase = f
        pulse = p
    } else {
        flowPhase = 0.55f
        pulse = 1.0f
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val safePadX = 24.dp.toPx()
        val usableW = (size.width - safePadX * 2f).coerceAtLeast(80.dp.toPx())
        val leftX = safePadX + usableW * 0.10f
        val rightX = safePadX + usableW * 0.90f
        val cy = size.height / 2f

        // 1. Left Host Phone with Circular Notification Bell Halo
        drawCircle(
            color = primary.copy(alpha = 0.15f),
            radius = 22.dp.toPx() * pulse,
            center = Offset(leftX, cy)
        )
        val phoneW = 22.dp.toPx()
        val phoneH = 38.dp.toPx()
        drawRoundRect(
            color = primary.copy(alpha = 0.22f),
            topLeft = Offset(leftX - phoneW / 2f, cy - phoneH / 2f),
            size = Size(phoneW, phoneH),
            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
        )
        drawRoundRect(
            color = primary,
            topLeft = Offset(leftX - phoneW / 2f, cy - phoneH / 2f),
            size = Size(phoneW, phoneH),
            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
            style = Stroke(width = 2.2.dp.toPx())
        )
        // Floating circular notification badge on top-right corner of phone
        val badgeCenter = Offset(leftX + phoneW / 2f, cy - phoneH / 2f + 4.dp.toPx())
        drawCircle(
            color = tertiary,
            radius = 5.5.dp.toPx() * pulse,
            center = badgeCenter
        )

        // 2. Center Orbital Circular Bridge + Gliding Material 3 Notification Pill Card
        val bridgeStartX = leftX + phoneW / 2f + 8.dp.toPx()
        val bridgeEndX = rightX - 24.dp.toPx()
        val bridgeSpan = (bridgeEndX - bridgeStartX).coerceAtLeast(36.dp.toPx())

        // Soft circular orbit nodes along the bridge
        for (idx in 0..4) {
            val dotX = bridgeStartX + bridgeSpan * (idx / 4f)
            drawCircle(
                color = outline.copy(alpha = 0.28f),
                radius = 2.2.dp.toPx(),
                center = Offset(dotX, cy)
            )
        }

        // Gliding M3 Notification Pill Card
        val cardW = minOf(74.dp.toPx(), bridgeSpan * 0.64f)
        val cardH = 30.dp.toPx()
        val travelSpan = (bridgeSpan - cardW).coerceAtLeast(8.dp.toPx())
        val cardLeft = bridgeStartX + travelSpan * flowPhase
        val bobY = sin(flowPhase * 2 * Math.PI).toFloat() * 3.dp.toPx()
        val cardTop = cy - cardH / 2f + bobY

        // Soft glow behind gliding notification card
        drawCircle(
            color = primary.copy(alpha = 0.16f),
            radius = cardW * 0.45f,
            center = Offset(cardLeft + cardW / 2f, cy + bobY)
        )
        drawRoundRect(
            color = primary.copy(alpha = 0.24f),
            topLeft = Offset(cardLeft, cardTop),
            size = Size(cardW, cardH),
            cornerRadius = CornerRadius(12.dp.toPx(), 12.dp.toPx())
        )
        drawRoundRect(
            color = primary,
            topLeft = Offset(cardLeft, cardTop),
            size = Size(cardW, cardH),
            cornerRadius = CornerRadius(12.dp.toPx(), 12.dp.toPx()),
            style = Stroke(width = 1.8.dp.toPx())
        )
        // Avatar circle inside notification card
        val avatarX = cardLeft + 11.dp.toPx()
        val avatarY = cardTop + cardH / 2f
        drawCircle(
            color = tertiary,
            radius = 5.5.dp.toPx(),
            center = Offset(avatarX, avatarY)
        )
        // Two crisp notification text lines inside the pill card
        val lineStartX = avatarX + 10.dp.toPx()
        val lineMaxEndX = (cardLeft + cardW - 8.dp.toPx()).coerceAtLeast(lineStartX + 8.dp.toPx())
        drawLine(
            color = primary,
            start = Offset(lineStartX, avatarY - 3.5.dp.toPx()),
            end = Offset(lineStartX + (lineMaxEndX - lineStartX) * 0.72f, avatarY - 3.5.dp.toPx()),
            strokeWidth = 2.6.dp.toPx(),
            cap = StrokeCap.Round
        )
        drawLine(
            color = secondary.copy(alpha = 0.85f),
            start = Offset(lineStartX, avatarY + 4.dp.toPx()),
            end = Offset(lineMaxEndX, avatarY + 4.dp.toPx()),
            strokeWidth = 2.2.dp.toPx(),
            cap = StrokeCap.Round
        )

        // 3. Right Unrestricted Battery & Circular Energy Ring
        drawCircle(
            color = tertiary.copy(alpha = 0.16f),
            radius = 23.dp.toPx() * pulse,
            center = Offset(rightX, cy)
        )
        drawCircle(
            color = tertiary.copy(alpha = 0.35f),
            radius = 19.dp.toPx(),
            center = Offset(rightX, cy),
            style = Stroke(width = 1.8.dp.toPx())
        )

        // Vertical Rounded Battery Capsule inside the circular shield
        val batW = 18.dp.toPx()
        val batH = 26.dp.toPx()
        val batTop = cy - batH / 2f + 1.dp.toPx()
        // Battery top terminal nub
        drawRoundRect(
            color = tertiary,
            topLeft = Offset(rightX - 4.dp.toPx(), batTop - 3.5.dp.toPx()),
            size = Size(8.dp.toPx(), 3.dp.toPx()),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
        )
        // Battery outer body
        drawRoundRect(
            color = tertiary.copy(alpha = 0.20f),
            topLeft = Offset(rightX - batW / 2f, batTop),
            size = Size(batW, batH),
            cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx())
        )
        drawRoundRect(
            color = tertiary,
            topLeft = Offset(rightX - batW / 2f, batTop),
            size = Size(batW, batH),
            cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx()),
            style = Stroke(width = 2.dp.toPx())
        )
        // Animated rising charge level inside battery capsule
        val chargeFraction = 0.45f + 0.50f * (0.5f + 0.5f * sin(flowPhase * 2 * Math.PI).toFloat())
        val innerMaxH = batH - 6.dp.toPx()
        val fillH = (innerMaxH * chargeFraction).coerceIn(4.dp.toPx(), innerMaxH)
        drawRoundRect(
            color = tertiary,
            topLeft = Offset(rightX - batW / 2f + 3.dp.toPx(), batTop + batH - 3.dp.toPx() - fillH),
            size = Size(batW - 6.dp.toPx(), fillH),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
        )
    }
}
