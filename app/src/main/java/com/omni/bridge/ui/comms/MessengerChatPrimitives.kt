package com.omni.bridge.ui.comms

import androidx.compose.ui.graphics.vector.rememberVectorPainter
import com.omni.bridge.R
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Custom Material 3 tailed chat bubble shape:
 * - Outgoing bubbles have a top-right directional speech tail when [hasTail] is true.
 * - Incoming bubbles have a top-left directional speech tail when [hasTail] is true.
 * - Subsequent consecutive bubbles from the same sender omit the tail for a clean grouped stack.
 */
class MessengerBubbleShape(
    private val isOutgoing: Boolean,
    private val hasTail: Boolean = true,
    private val cornerRadius: Dp = 18.dp,
    private val tailWidth: Dp = 7.dp,
    private val tailHeight: Dp = 10.dp
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density
    ): Outline = with(density) {
        val r = cornerRadius.toPx().coerceAtMost(minOf(size.width, size.height) / 2f)
        val tw = if (hasTail) tailWidth.toPx().coerceAtMost(size.width * 0.15f) else 0f
        val th = if (hasTail) tailHeight.toPx().coerceAtMost(size.height * 0.45f) else 0f

        val bodyLeft = if (!isOutgoing && hasTail) tw else 0f
        val bodyRight = if (isOutgoing && hasTail) size.width - tw else size.width

        val path = Path()
        if (!hasTail) {
            path.addRoundRect(
                RoundRect(
                    rect = Rect(0f, 0f, size.width, size.height),
                    cornerRadius = CornerRadius(r, r)
                )
            )
            return Outline.Generic(path)
        }

        if (isOutgoing) {
            val topRightR = 4.dp.toPx()
            path.addRoundRect(
                RoundRect(
                    rect = Rect(bodyLeft, 0f, bodyRight, size.height),
                    topLeft = CornerRadius(r, r),
                    topRight = CornerRadius(topRightR, topRightR),
                    bottomRight = CornerRadius(r, r),
                    bottomLeft = CornerRadius(r, r)
                )
            )
            val tailPath = Path().apply {
                moveTo(bodyRight - topRightR, 0f)
                lineTo(size.width, 0f)
                quadraticTo(
                    bodyRight + tw * 0.25f,
                    th * 0.55f,
                    bodyRight,
                    th
                )
                close()
            }
            path.op(path, tailPath, androidx.compose.ui.graphics.PathOperation.Union)
        } else {
            val topLeftR = 4.dp.toPx()
            path.addRoundRect(
                RoundRect(
                    rect = Rect(bodyLeft, 0f, bodyRight, size.height),
                    topLeft = CornerRadius(topLeftR, topLeftR),
                    topRight = CornerRadius(r, r),
                    bottomRight = CornerRadius(r, r),
                    bottomLeft = CornerRadius(r, r)
                )
            )
            val tailPath = Path().apply {
                moveTo(bodyLeft + topLeftR, 0f)
                lineTo(0f, 0f)
                quadraticTo(
                    bodyLeft - tw * 0.25f,
                    th * 0.55f,
                    bodyLeft,
                    th
                )
                close()
            }
            path.op(path, tailPath, androidx.compose.ui.graphics.PathOperation.Union)
        }
        Outline.Generic(path)
    }
}

/**
 * Low-contrast, adaptive dynamic Material tonal wallpaper pattern drawn directly on a Compose [Canvas].
 * Uses subtle geometric motifs (message capsules, signal arcs, sparkles, and soft dots) so the chat
 * canvas feels alive in both Light and Dark themes without hurting text readability.
 */
@Composable
fun MessengerWallpaperCanvas(
    modifier: Modifier = Modifier
) {
    val baseColor = MaterialTheme.colorScheme.surfaceContainerLowest
    val patternTintPrimary = MaterialTheme.colorScheme.primary.copy(alpha = 0.048f)
    val patternTintSecondary = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.038f)

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .background(baseColor)
    ) {
        val cellPx = 88.dp.toPx()
        val strokePx = 1.35.dp.toPx()
        val cols = (size.width / cellPx).toInt() + 2
        val rows = (size.height / cellPx).toInt() + 2

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val staggerX = if (r % 2 == 1) cellPx * 0.45f else 0f
                val cx = c * cellPx + staggerX
                val cy = r * cellPx + cellPx * 0.35f
                when ((r * 3 + c) % 4) {
                    0 -> {
                        // Mini rounded chat capsule motif
                        drawRoundRect(
                            color = patternTintPrimary,
                            topLeft = Offset(cx, cy),
                            size = Size(18.dp.toPx(), 12.dp.toPx()),
                            cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx()),
                            style = Stroke(width = strokePx)
                        )
                    }
                    1 -> {
                        // Soft concentric link ring motif
                        drawCircle(
                            color = patternTintSecondary,
                            radius = 6.dp.toPx(),
                            center = Offset(cx + 10.dp.toPx(), cy + 8.dp.toPx()),
                            style = Stroke(width = strokePx)
                        )
                        drawCircle(
                            color = patternTintPrimary,
                            radius = 2.dp.toPx(),
                            center = Offset(cx + 10.dp.toPx(), cy + 8.dp.toPx())
                        )
                    }
                    2 -> {
                        // Subtle 4-point diamond/sparkle motif
                        val s = 5.5.dp.toPx()
                        val ox = cx + 12.dp.toPx()
                        val oy = cy + 6.dp.toPx()
                        drawLine(
                            color = patternTintPrimary,
                            start = Offset(ox - s, oy),
                            end = Offset(ox + s, oy),
                            strokeWidth = strokePx
                        )
                        drawLine(
                            color = patternTintPrimary,
                            start = Offset(ox, oy - s),
                            end = Offset(ox, oy + s),
                            strokeWidth = strokePx
                        )
                    }
                    else -> {
                        // Subtle waveform bars motif
                        val barGap = 4.dp.toPx()
                        for (b in 0..2) {
                            val bh = (if (b == 1) 10.dp else 6.dp).toPx()
                            drawLine(
                                color = patternTintSecondary,
                                start = Offset(cx + b * barGap, cy + (10.dp.toPx() - bh) / 2f),
                                end = Offset(cx + b * barGap, cy + (10.dp.toPx() + bh) / 2f),
                                strokeWidth = strokePx
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Animated messenger bubble wrapper featuring:
 * - Directional spring entrance animation (scale + horizontal slide + fade anchored at the tail side)
 * - Tactile press scale (`0.97f`) and long-press / tap contextual selection highlight
 * - Custom [MessengerBubbleShape] with dynamic Material 3 colors (`primaryContainer` for outgoing,
 *   `surfaceContainerHigh` for incoming)
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AnimatedMessengerBubbleContainer(
    isOutgoing: Boolean,
    hasTail: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    maxBubbleWidth: Dp = 336.dp,
    content: @Composable () -> Unit
) {
    val entranceProgress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        entranceProgress.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioLowBouncy,
                stiffness = Spring.StiffnessMediumLow
            )
        )
    }

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = when {
            isPressed -> 0.965f
            isSelected -> 0.985f
            else -> 1f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "bubblePressScale"
    )

    val baseContainerColor = if (isOutgoing) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val selectedContainerColor = if (isOutgoing) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val containerColor by animateColorAsState(
        targetValue = if (isSelected) selectedContainerColor else baseContainerColor,
        animationSpec = tween(durationMillis = 180),
        label = "bubbleContainerColor"
    )

    val rowBackground by animateColorAsState(
        targetValue = if (isSelected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 180),
        label = "bubbleRowHighlight"
    )

    val bubbleShape = remember(isOutgoing, hasTail) {
        MessengerBubbleShape(isOutgoing = isOutgoing, hasTail = hasTail)
    }
    val tailPaddingStart = if (!isOutgoing && hasTail) 7.dp else 0.dp
    val tailPaddingEnd = if (isOutgoing && hasTail) 7.dp else 0.dp

    val ep = entranceProgress.value.coerceIn(0f, 1f)
    val slideOffsetPx = (1f - ep) * (if (isOutgoing) 26f else -26f)
    val combinedScale = (0.88f + 0.12f * ep) * pressScale

    Box(
        contentAlignment = if (isOutgoing) Alignment.CenterEnd else Alignment.CenterStart,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(rowBackground)
            .padding(horizontal = 4.dp, vertical = 1.dp)
    ) {
        Surface(
            shape = bubbleShape,
            color = containerColor,
            tonalElevation = if (isOutgoing) 2.dp else 1.dp,
            shadowElevation = 0.8.dp,
            modifier = Modifier
                .widthIn(min = 84.dp, max = maxBubbleWidth)
                .graphicsLayer {
                    scaleX = combinedScale
                    scaleY = combinedScale
                    alpha = ep.coerceIn(0f, 1f)
                    translationX = slideOffsetPx
                    transformOrigin = TransformOrigin(
                        pivotFractionX = if (isOutgoing) 1f else 0f,
                        pivotFractionY = 0f
                    )
                }
                .clip(bubbleShape)
                .then(
                    if (isSelected) {
                        Modifier.border(
                            width = 1.5.dp,
                            color = MaterialTheme.colorScheme.primary,
                            shape = bubbleShape
                        )
                    } else {
                        Modifier
                    }
                )
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick
                )
                .testTag(testTag)
        ) {
            Box(
                modifier = Modifier.padding(
                    start = 12.dp + tailPaddingStart,
                    end = 12.dp + tailPaddingEnd,
                    top = 8.dp,
                    bottom = 7.dp
                )
            ) {
                content()
            }
        }
    }
}

/**
 * Floating centered tonal date pill (`Today`, `Yesterday`, or formatted date) separating calendar days.
 */
@Composable
fun MessengerDateDividerPill(
    label: String,
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.92f),
            tonalElevation = 2.dp,
            shadowElevation = 0.5.dp
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }
    }
}

enum class MessengerTickState {
    QUEUED_OR_SENDING,
    SENT,
    DELIVERED,
    READ_OR_SYNCED,
    FAILED
}

/**
 * Animated delivery status ticks rendered inline next to the message timestamp.
 */
@Composable
fun MessengerDeliveryStatusTicks(
    state: MessengerTickState,
    isOutgoing: Boolean,
    modifier: Modifier = Modifier
) {
    if (!isOutgoing) return

    AnimatedContent(
        targetState = state,
        transitionSpec = {
            (scaleIn(
                initialScale = 0.65f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium
                )
            ) + fadeIn(tween(150))) togetherWith (scaleOut(targetScale = 0.65f) + fadeOut(tween(110)))
        },
        label = "deliveryTickTransition",
        modifier = modifier
    ) { target ->
        val (icon, tint, desc) = when (target) {
            MessengerTickState.QUEUED_OR_SENDING -> Triple(
                painterResource(R.drawable.ic_schedule),
                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.68f),
                "Sending"
            )
            MessengerTickState.SENT -> Triple(
                rememberVectorPainter(Icons.Default.Check),
                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f),
                "Sent"
            )
            MessengerTickState.DELIVERED -> Triple(
                painterResource(R.drawable.ic_done_all),
                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.82f),
                "Delivered"
            )
            MessengerTickState.READ_OR_SYNCED -> Triple(
                painterResource(R.drawable.ic_done_all),
                MaterialTheme.colorScheme.primary,
                "Delivered and synced"
            )
            MessengerTickState.FAILED -> Triple(
                painterResource(R.drawable.ic_error_outline),
                MaterialTheme.colorScheme.error,
                "Delivery failed"
            )
        }
        Icon(
            painter = icon,
            contentDescription = desc,
            tint = tint,
            modifier = Modifier.size(15.dp)
        )
    }
}

/**
 * Slide-in contextual action bar displayed when a user taps or long-presses a message bubble.
 */
@Composable
fun MessengerContextualActionBar(
    visible: Boolean,
    selectedPreviewText: String,
    onDismissSelection: () -> Unit,
    onCopyText: (() -> Unit)? = null,
    onForward: (() -> Unit)? = null,
    onSaveToDownloads: (() -> Unit)? = null,
    isSavedToDownloads: Boolean = false,
    onOpenFile: (() -> Unit)? = null,
    onSpeakOrStop: (() -> Unit)? = null,
    isSpeaking: Boolean = false,
    onDelete: (() -> Unit)? = null,
    copyTestTag: String? = null,
    saveTestTag: String? = null,
    openTestTag: String? = null,
    forwardTestTag: String? = null,
    speakTestTag: String? = null,
    deleteTestTag: String? = null,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(initialOffsetY = { -it / 2 }) + expandVertically() + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { -it / 2 }) + shrinkVertically() + fadeOut(),
        modifier = modifier
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            tonalElevation = 4.dp,
            shadowElevation = 2.dp,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("messenger_contextual_action_bar")
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    IconButton(
                        onClick = onDismissSelection,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("messenger_action_bar_close")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Clear selection",
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                    Text(
                        text = selectedPreviewText.ifBlank { "Selected message" },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (onSpeakOrStop != null) {
                        IconButton(
                            onClick = onSpeakOrStop,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .then(if (speakTestTag != null) Modifier.testTag(speakTestTag) else Modifier)
                        ) {
                            Icon(
                                painter = if (isSpeaking) painterResource(R.drawable.ic_stop) else painterResource(R.drawable.ic_volume_up),
                                contentDescription = if (isSpeaking) "Stop reading aloud" else "Read message aloud",
                                tint = if (isSpeaking) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    if (onCopyText != null) {
                        IconButton(
                            onClick = onCopyText,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .then(if (copyTestTag != null) Modifier.testTag(copyTestTag) else Modifier)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_content_copy),
                                contentDescription = "Copy message",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    if (onSaveToDownloads != null) {
                        IconButton(
                            onClick = onSaveToDownloads,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .then(if (saveTestTag != null) Modifier.testTag(saveTestTag) else Modifier)
                        ) {
                            Icon(
                                painter = if (isSavedToDownloads) rememberVectorPainter(Icons.Default.Check) else painterResource(R.drawable.ic_download),
                                contentDescription = "Save to Downloads",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    if (onOpenFile != null) {
                        IconButton(
                            onClick = onOpenFile,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .then(if (openTestTag != null) Modifier.testTag(openTestTag) else Modifier)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_open_in_new),
                                contentDescription = "Open file",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    if (onForward != null) {
                        IconButton(
                            onClick = onForward,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .then(if (forwardTestTag != null) Modifier.testTag(forwardTestTag) else Modifier)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_forward),
                                contentDescription = "Forward message",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    if (onDelete != null) {
                        IconButton(
                            onClick = onDelete,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .then(if (deleteTestTag != null) Modifier.testTag(deleteTestTag) else Modifier)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete_outline),
                                contentDescription = "Delete message",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact rounded-pill messenger composer bar with inline action icons and an animated
 * circular 48dp primary action button that morphs between Voice Mic and Send.
 */
@Composable
fun MessengerComposerBar(
    value: String,
    onValueChange: (String) -> Unit,
    placeholderText: String,
    inputTestTag: String,
    sendButtonTestTag: String,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    supportsVoiceMicWhenEmpty: Boolean = false,
    micButtonTestTag: String = "chat_composer_mic_button",
    onStartVoiceMic: () -> Unit = {},
    leadingInlineActions: @Composable RowScope.() -> Unit = {},
    trailingInlineActions: @Composable RowScope.() -> Unit = {}
) {
    val hasDraft = value.trim().isNotEmpty()
    val primaryInteraction = remember { MutableInteractionSource() }
    val primaryPressed by primaryInteraction.collectIsPressedAsState()
    val primaryScale by animateFloatAsState(
        targetValue = if (primaryPressed) 0.88f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "composerFabScale"
    )

    Row(
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        // Rounded Pill Input Container
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 2.dp,
            shadowElevation = 1.dp,
            modifier = Modifier.weight(1f)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            ) {
                leadingInlineActions()

                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 10.dp, vertical = 10.dp)
                ) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholderText,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = value,
                        onValueChange = onValueChange,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        maxLines = 5,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(inputTestTag)
                    )
                }

                trailingInlineActions()
            }
        }

        // Animated Circular 48dp Primary Action Button (Send or Morphing Mic <-> Send)
        val showMicMode = supportsVoiceMicWhenEmpty && !hasDraft
        val activeTag = if (showMicMode) micButtonTestTag else sendButtonTestTag
        val isButtonEnabled = showMicMode || hasDraft
        val buttonColor by animateColorAsState(
            targetValue = if (isButtonEnabled) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
            animationSpec = tween(180),
            label = "composerFabColor"
        )
        val iconColor by animateColorAsState(
            targetValue = if (isButtonEnabled) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            },
            animationSpec = tween(180),
            label = "composerFabIconColor"
        )

        Surface(
            shape = CircleShape,
            color = buttonColor,
            shadowElevation = if (isButtonEnabled) 2.dp else 0.dp,
            modifier = Modifier
                .size(48.dp)
                .graphicsLayer {
                    scaleX = primaryScale
                    scaleY = primaryScale
                }
                .clip(CircleShape)
                .clickable(
                    interactionSource = primaryInteraction,
                    indication = null,
                    enabled = isButtonEnabled,
                    onClick = {
                        if (showMicMode) {
                            onStartVoiceMic()
                        } else if (hasDraft) {
                            onSend()
                        }
                    }
                )
                .testTag(activeTag)
        ) {
            Box(contentAlignment = Alignment.Center) {
                AnimatedContent(
                    targetState = showMicMode,
                    transitionSpec = {
                        (scaleIn(
                            initialScale = 0.55f,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMedium
                            )
                        ) + fadeIn(tween(140))) togetherWith (scaleOut(targetScale = 0.55f) + fadeOut(tween(100)))
                    },
                    label = "micSendMorph"
                ) { isMic ->
                    val icon: Painter = if (isMic) painterResource(R.drawable.ic_mic) else rememberVectorPainter(Icons.AutoMirrored.Filled.Send)
                    val desc = if (isMic) "Record Voice Message" else "Send Message"
                    Icon(
                        painter = icon,
                        contentDescription = desc,
                        tint = iconColor,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
    }
}

/**
 * Animated pulsing voice recording banner shown above the composer while recording a voice note.
 */
@Composable
fun MessengerVoiceRecordingBanner(
    visible: Boolean,
    recordingElapsedMs: Long,
    onCancel: () -> Unit,
    onStopAndSend: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(initialOffsetY = { it / 2 }) + expandVertically() + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it / 2 }) + shrinkVertically() + fadeOut(),
        modifier = modifier
    ) {
        val infiniteTransition = rememberInfiniteTransition(label = "voicePulse")
        val pulseAlpha by infiniteTransition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(650, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "voiceDotAlpha"
        )
        val pulseScale by infiniteTransition.animateFloat(
            initialValue = 0.85f,
            targetValue = 1.2f,
            animationSpec = infiniteRepeatable(
                animation = tween(650, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "voiceDotScale"
        )

        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.errorContainer,
            tonalElevation = 3.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .graphicsLayer {
                                scaleX = pulseScale
                                scaleY = pulseScale
                                alpha = pulseAlpha
                            }
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.error)
                    )
                    val sec = (recordingElapsedMs / 1000L).toInt()
                    Text(
                        text = String.format(Locale.US, "Recording · %02d:%02d", sec / 60, sec % 60),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.75f),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onCancel)
                            .testTag("chat_cancel_voice_note_button")
                    ) {
                        Text(
                            text = "Cancel",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onStopAndSend)
                            .testTag("chat_send_voice_note_button")
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_stop),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "Send Voice",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Floating "Jump to latest" button that animates in at the bottom-right of the chat canvas
 * when the user scrolls up in a conversation.
 */
@Composable
fun MessengerJumpToBottomFab(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = scaleIn(
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMedium
            )
        ) + fadeIn(),
        exit = scaleOut() + fadeOut(),
        modifier = modifier
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            tonalElevation = 4.dp,
            shadowElevation = 3.dp,
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick)
                .testTag("messenger_jump_to_bottom_fab")
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = "Jump to latest message",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

/**
 * Formats a timestamp into a human-friendly calendar day label (`Today`, `Yesterday`, or `EEE, d MMM yyyy`)
 * for floating date divider pills.
 */
fun formatMessengerDateHeader(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (timestampMs <= 0L) return "Today"
    val calMsg = Calendar.getInstance().apply { timeInMillis = timestampMs }
    val calNow = Calendar.getInstance().apply { timeInMillis = nowMs }

    val sameYear = calMsg.get(Calendar.YEAR) == calNow.get(Calendar.YEAR)
    val dayDiff = if (sameYear) {
        calNow.get(Calendar.DAY_OF_YEAR) - calMsg.get(Calendar.DAY_OF_YEAR)
    } else {
        -1
    }

    return when {
        sameYear && dayDiff == 0 -> "Today"
        sameYear && dayDiff == 1 -> "Yesterday"
        sameYear -> SimpleDateFormat("EEE, d MMM", Locale.getDefault()).format(Date(timestampMs))
        else -> SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(timestampMs))
    }
}

fun isSameCalendarDay(timestampA: Long, timestampB: Long): Boolean {
    if (timestampA <= 0L || timestampB <= 0L) return true
    val calA = Calendar.getInstance().apply { timeInMillis = timestampA }
    val calB = Calendar.getInstance().apply { timeInMillis = timestampB }
    return calA.get(Calendar.YEAR) == calB.get(Calendar.YEAR) &&
        calA.get(Calendar.DAY_OF_YEAR) == calB.get(Calendar.DAY_OF_YEAR)
}
