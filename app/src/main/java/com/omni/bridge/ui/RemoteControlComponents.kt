package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.omni.bridge.ActiveEncryptionSuite
import com.omni.bridge.ContactMutationOp
import com.omni.bridge.ControlPacket
import com.omni.bridge.PeerCapabilityMatrix
import com.omni.bridge.RemoteEngineMode
import com.omni.bridge.SyncedContactEntry
import com.omni.bridge.desktop.TouchpadAction
import com.omni.bridge.desktop.TouchpadGestureRecognizer
import com.omni.bridge.files.MediaBucketFilter
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Compact single-line badge displaying the negotiated Android 9+ Omni engine vs Android 8 Oreo engine
 * and active dual-layer XChaCha20-Poly1305 + mTLS encryption suite.
 * Strictly enforces maxLines = 1 and softWrap = false so text never wraps vertically.
 */
@Composable
fun EncryptedEngineBadge(
    capabilities: PeerCapabilityMatrix,
    modifier: Modifier = Modifier
) {
    val engineLabel = capabilities.resolvedEngineMode.shortBadge
    val cipherLabel = capabilities.encryptionSuite.shortBadge
    Surface(
        modifier = modifier.testTag("encrypted_engine_badge"),
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.secondaryContainer
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = "Encrypted link",
                modifier = Modifier.size(13.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Text(
                text = "$engineLabel • $cipherLabel",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Horizontal scrollable MediaStore bucket filter row for categorized file discovery.
 * Strictly single-line non-wrapping pills.
 */
@Composable
fun MediaBucketFilterRow(
    selectedFilter: MediaBucketFilter,
    onSelectFilter: (MediaBucketFilter) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag("media_bucket_filter_row"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MediaBucketFilter.entries.forEach { bucket ->
            val selected = bucket == selectedFilter
            val icon = when (bucket) {
                MediaBucketFilter.ALL -> painterResource(R.drawable.ic_folder)
                MediaBucketFilter.IMAGES -> painterResource(R.drawable.ic_image)
                MediaBucketFilter.VIDEOS -> painterResource(R.drawable.ic_video_file)
                MediaBucketFilter.AUDIO -> painterResource(R.drawable.ic_audio_file)
                MediaBucketFilter.DOCUMENTS -> painterResource(R.drawable.ic_description)
            }
            FilterChip(
                selected = selected,
                onClick = { onSelectFilter(bucket) },
                modifier = Modifier.testTag("bucket_chip_${bucket.name.lowercase()}"),
                leadingIcon = {
                    Icon(
                        painter = icon,
                        contentDescription = bucket.label,
                        modifier = Modifier.size(16.dp)
                    )
                },
                label = {
                    Text(
                        text = bucket.label,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            )
        }
    }
}

/**
 * Minimalist Contact Create / Edit / Delete dialog supporting multi-field ContactsContract sync.
 * Zero redundant sub-headings; clean single-line action buttons.
 */
@Composable
fun MinimalContactEditorDialog(
    initialContact: SyncedContactEntry? = null,
    onDismiss: () -> Unit,
    onSubmitMutation: (ControlPacket.RemoteContactMutationCommand) -> Unit
) {
    val isEditing = initialContact != null
    var displayName by remember(initialContact) { mutableStateOf(initialContact?.displayName.orEmpty()) }
    var phoneNumber by remember(initialContact) { mutableStateOf(initialContact?.phoneNumber.orEmpty()) }
    var secondPhone by remember(initialContact) {
        mutableStateOf(initialContact?.additionalPhones?.firstOrNull().orEmpty())
    }
    var email by remember(initialContact) {
        mutableStateOf(initialContact?.emails?.firstOrNull().orEmpty())
    }
    var organization by remember(initialContact) {
        mutableStateOf(initialContact?.organization.orEmpty())
    }
    var notes by remember(initialContact) {
        mutableStateOf(initialContact?.notes.orEmpty())
    }
    var isStarred by remember(initialContact) {
        mutableStateOf(initialContact?.isStarred ?: false)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (isEditing) "Edit Contact" else "New Contact",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(
                    onClick = { isStarred = !isStarred },
                    modifier = Modifier.testTag("contact_star_toggle")
                ) {
                    Icon(
                        painter = if (isStarred) rememberVectorPainter(Icons.Default.Star) else painterResource(R.drawable.ic_star_border),
                        contentDescription = "Favorite",
                        tint = if (isStarred) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("Name", maxLines = 1, softWrap = false) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("contact_name_input")
                )
                OutlinedTextField(
                    value = phoneNumber,
                    onValueChange = { phoneNumber = it },
                    label = { Text("Mobile Phone", maxLines = 1, softWrap = false) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("contact_phone_input")
                )
                OutlinedTextField(
                    value = secondPhone,
                    onValueChange = { secondPhone = it },
                    label = { Text("Secondary Phone", maxLines = 1, softWrap = false) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Email", maxLines = 1, softWrap = false) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("contact_email_input")
                )
                OutlinedTextField(
                    value = organization,
                    onValueChange = { organization = it },
                    label = { Text("Company / Role", maxLines = 1, softWrap = false) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Notes", maxLines = 1, softWrap = false) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isEditing && initialContact != null) {
                    IconButton(
                        onClick = {
                            onSubmitMutation(
                                ControlPacket.RemoteContactMutationCommand(
                                    operation = ContactMutationOp.DELETE,
                                    contactId = initialContact.contactId,
                                    displayName = initialContact.displayName,
                                    phoneNumber = initialContact.phoneNumber
                                )
                            )
                            onDismiss()
                        },
                        modifier = Modifier.testTag("contact_delete_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Delete Contact",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("contact_cancel_button")
                ) {
                    Text("Cancel", maxLines = 1, softWrap = false)
                }
                TextButton(
                    onClick = {
                        if (displayName.isNotBlank() || phoneNumber.isNotBlank()) {
                            onSubmitMutation(
                                ControlPacket.RemoteContactMutationCommand(
                                    operation = if (isEditing) ContactMutationOp.UPDATE else ContactMutationOp.CREATE,
                                    contactId = initialContact?.contactId.orEmpty(),
                                    displayName = displayName.trim().ifBlank { phoneNumber.trim() },
                                    phoneNumber = phoneNumber.trim(),
                                    additionalPhones = if (secondPhone.isNotBlank()) listOf(secondPhone.trim()) else emptyList(),
                                    email = email.trim(),
                                    organization = organization.trim(),
                                    notes = notes.trim(),
                                    isStarred = isStarred
                                )
                            )
                            onDismiss()
                        }
                    },
                    modifier = Modifier.testTag("contact_save_button")
                ) {
                    Text("Save", fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                }
            }
        }
    )
}

/**
 * Coalesces high-frequency pointer deltas into smooth ~60fps (~16ms) bursts so TCP/Bluetooth
 * transport sockets stay responsive without packet backlog.
 */
class TouchpadDeltaCoalescer(
    private val intervalMs: Long = 16L
) {
    private var pendingDx: Float = 0f
    private var pendingDy: Float = 0f
    private var lastEmitMs: Long = 0L

    fun accumulate(dx: Float, dy: Float, nowMs: Long): Pair<Float, Float>? {
        pendingDx += dx
        pendingDy += dy
        if (pendingDx == 0f && pendingDy == 0f) return null
        if (lastEmitMs == 0L || nowMs - lastEmitMs >= intervalMs) {
            return flush(nowMs)
        }
        return null
    }

    fun flush(nowMs: Long = lastEmitMs): Pair<Float, Float>? {
        if (pendingDx == 0f && pendingDy == 0f) return null
        val out = pendingDx to pendingDy
        pendingDx = 0f
        pendingDy = 0f
        lastEmitMs = nowMs
        return out
    }

    fun reset() {
        pendingDx = 0f
        pendingDy = 0f
        lastEmitMs = 0L
    }
}

/**
 * Dedicated non-scrolling 1/2/3-finger Multi-Touch Trackpad surface for remote device control,
 * with an optional Direct-Touch toggle for absolute normalized pointer streaming.
 *
 * Consumes all pointer events inside the pad so parent scrollable containers never steal
 * vertical or horizontal drags.
 */
@Composable
fun MultiTouchTrackpadSurface(
    engineMode: RemoteEngineMode,
    onSendRemoteInputJson: (String) -> Unit,
    modifier: Modifier = Modifier,
    initialDirectTouchMode: Boolean = false,
    showDirectTouchToggle: Boolean = true,
    padHeight: Dp = 190.dp,
    fullScreenMode: Boolean = false
) {
    var padSize by remember { mutableStateOf(IntSize(1, 1)) }
    var isDirectTouchMode by remember(initialDirectTouchMode) { mutableStateOf(initialDirectTouchMode) }
    var isPhysicalLeftHeld by remember { mutableStateOf(false) }
    var gestureHint by remember { mutableStateOf<String?>(null) }
    var activePointerPos by remember { mutableStateOf<Offset?>(null) }
    var lastPrimaryTapUpMs by remember { mutableLongStateOf(0L) }
    val density = LocalDensity.current.density.coerceAtLeast(1f)
    val recognizer = remember { TouchpadGestureRecognizer() }
    val deltaCoalescer = remember { TouchpadDeltaCoalescer(intervalMs = 12L) }
    val inertiaEngine = remember(density, onSendRemoteInputJson) {
        com.omni.bridge.remote.TouchpadInertiaEngine { dxDp, dyDp, isScroll ->
            val dxPx = dxDp * density
            val dyPx = dyDp * density
            if (isScroll) {
                onSendRemoteInputJson("""{"type":"trackpad_scroll","action":"move","dx":$dxPx,"dy":$dyPx,"dxDp":$dxDp,"dyDp":$dyDp}""")
            } else {
                onSendRemoteInputJson("""{"type":"cursor_move","dx":$dxPx,"dy":$dyPx,"dxDp":$dxDp,"dyDp":$dyDp}""")
            }
        }
    }
    val dotGridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f)
    val rippleHaloColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
    val rippleCoreColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)

    DisposableEffect(isDirectTouchMode) {
        if (!isDirectTouchMode) {
            onSendRemoteInputJson("""{"type":"cursor_wake"}""")
        }
        onDispose {
            inertiaEngine.cancel()
            if (!isDirectTouchMode) {
                if (isPhysicalLeftHeld) {
                    onSendRemoteInputJson("""{"type":"cursor_drag","action":"end"}""")
                }
                onSendRemoteInputJson("""{"type":"cursor_hide"}""")
            }
        }
    }

    Column(
        modifier = if (fullScreenMode) {
            modifier.fillMaxSize()
        } else {
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                .padding(12.dp)
        },
        verticalArrangement = Arrangement.spacedBy(if (fullScreenMode) 0.dp else 10.dp)
    ) {
        if (!fullScreenMode) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_touch_app),
                    contentDescription = "Trackpad",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = if (isDirectTouchMode) "Direct Touch" else "Multi-Touch Trackpad",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (showDirectTouchToggle) {
                    FilterChip(
                        selected = isDirectTouchMode,
                        onClick = { isDirectTouchMode = !isDirectTouchMode },
                        label = {
                            Text(
                                text = "Direct",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        modifier = Modifier.testTag("trackpad_direct_touch_toggle")
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = "${engineMode.shortBadge} Stream",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
        }

        val surfaceModifier = if (fullScreenMode) {
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
        } else {
            Modifier
                .fillMaxWidth()
                .height(padHeight)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
        }

        Box(
            modifier = surfaceModifier
                .onSizeChanged { padSize = it }
                .testTag("multi_touch_trackpad_surface")
                .pointerInput(isDirectTouchMode) {
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        firstDown.consume()
                        activePointerPos = firstDown.position
                        deltaCoalescer.reset()

                        if (isDirectTouchMode) {
                            val w = padSize.width.coerceAtLeast(1).toFloat()
                            val h = padSize.height.coerceAtLeast(1).toFloat()
                            val startX = (firstDown.position.x / w).coerceIn(0f, 1f)
                            val startY = (firstDown.position.y / h).coerceIn(0f, 1f)
                            gestureHint = String.format(java.util.Locale.US, "%.0f%% × %.0f%%", startX * 100f, startY * 100f)
                            onSendRemoteInputJson("""{"type":"touch","action":"down","x":$startX,"y":$startY}""")

                            var lastX = startX
                            var lastY = startY
                            var isPressed = true
                            while (isPressed) {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                                val change = event.changes.firstOrNull { it.id == firstDown.id } ?: event.changes.firstOrNull() ?: break
                                val curX = (change.position.x / w).coerceIn(0f, 1f)
                                val curY = (change.position.y / h).coerceIn(0f, 1f)
                                if (change.pressed) {
                                    activePointerPos = change.position
                                    if (abs(curX - lastX) > 0.008f || abs(curY - lastY) > 0.008f) {
                                        lastX = curX
                                        lastY = curY
                                        gestureHint = String.format(java.util.Locale.US, "%.0f%% × %.0f%%", curX * 100f, curY * 100f)
                                        onSendRemoteInputJson("""{"type":"touch","action":"move","x":$curX,"y":$curY}""")
                                    }
                                } else {
                                    isPressed = false
                                    activePointerPos = null
                                    gestureHint = null
                                    onSendRemoteInputJson("""{"type":"touch","action":"up","x":$curX,"y":$curY}""")
                                }
                            }
                        } else {
                            recognizer.resetAccumulators()
                            val downTimeMs = System.currentTimeMillis()
                            var lastEventTimeMs = downTimeMs
                            var maxPointerCount = 1
                            var totalSingleTravelPx = 0f
                            var maxTwoFingerTravelPx = 0f

                            var prevSinglePos = firstDown.position
                            var isDoubleTapDragging = recognizer.isDoubleTapDragStart(downTimeMs, lastPrimaryTapUpMs)
                            if (isDoubleTapDragging) {
                                gestureHint = "Dragging"
                                onSendRemoteInputJson("""{"type":"cursor_drag","action":"start"}""")
                            }

                            var activeScroll = false
                            var activePinch = false
                            var prevTwoFingerCentroid: Offset? = null
                            var prevPinchSpan = 0f
                            var scrollVxDpPerSec = 0f
                            var scrollVyDpPerSec = 0f

                            var prevThreeFingerCentroid: Offset? = null
                            var threeFingerTotalDx = 0f
                            var threeFingerTotalDy = 0f
                            var threeFingerTriggered = false

                            var anyPressed = true
                            while (anyPressed) {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) {
                                    anyPressed = false
                                    break
                                }

                                val nowMs = System.currentTimeMillis()
                                val dtMs = (nowMs - lastEventTimeMs).coerceAtLeast(1L).toFloat()
                                lastEventTimeMs = nowMs

                                if (pressed.size > maxPointerCount) {
                                    maxPointerCount = pressed.size
                                }

                                when {
                                    pressed.size >= 3 -> {
                                        if (isDoubleTapDragging) {
                                            onSendRemoteInputJson("""{"type":"cursor_drag","action":"end"}""")
                                            isDoubleTapDragging = false
                                        }
                                        val cx = pressed.take(3).map { it.position.x }.average().toFloat()
                                        val cy = pressed.take(3).map { it.position.y }.average().toFloat()
                                        val centroid = Offset(cx, cy)
                                        val prev = prevThreeFingerCentroid
                                        if (prev != null && !threeFingerTriggered) {
                                            val dx = centroid.x - prev.x
                                            val dy = centroid.y - prev.y
                                            threeFingerTotalDx += dx
                                            threeFingerTotalDy += dy
                                            val absX = abs(threeFingerTotalDx)
                                            val absY = abs(threeFingerTotalDy)
                                            val dir = if (absY >= absX) {
                                                when {
                                                    threeFingerTotalDy < -TouchpadGestureRecognizer.THREE_FINGER_FLICK_THRESHOLD_PX -> "up"
                                                    threeFingerTotalDy > TouchpadGestureRecognizer.THREE_FINGER_FLICK_THRESHOLD_PX -> "down"
                                                    else -> null
                                                }
                                            } else {
                                                when {
                                                    threeFingerTotalDx < -TouchpadGestureRecognizer.THREE_FINGER_FLICK_THRESHOLD_PX -> "left"
                                                    threeFingerTotalDx > TouchpadGestureRecognizer.THREE_FINGER_FLICK_THRESHOLD_PX -> "right"
                                                    else -> null
                                                }
                                            }
                                            if (dir != null) {
                                                threeFingerTriggered = true
                                                gestureHint = "3F ${dir.uppercase()}"
                                                onSendRemoteInputJson("""{"type":"three_finger","direction":"$dir"}""")
                                            }
                                        }
                                        prevThreeFingerCentroid = centroid
                                    }

                                    pressed.size == 2 -> {
                                        if (isDoubleTapDragging) {
                                            onSendRemoteInputJson("""{"type":"cursor_drag","action":"end"}""")
                                            isDoubleTapDragging = false
                                        }
                                        val p0 = pressed[0].position
                                        val p1 = pressed[1].position
                                        val centroid = Offset((p0.x + p1.x) * 0.5f, (p0.y + p1.y) * 0.5f)
                                        val span = hypot((p0.x - p1.x).toDouble(), (p0.y - p1.y).toDouble()).toFloat()

                                        val prevC = prevTwoFingerCentroid
                                        if (prevC != null) {
                                            val cdx = centroid.x - prevC.x
                                            val cdy = centroid.y - prevC.y
                                            maxTwoFingerTravelPx += hypot(cdx.toDouble(), cdy.toDouble()).toFloat()

                                            val pinchAction = recognizer.classifyPinchZoom(prevPinchSpan, span)
                                            if (pinchAction != null) {
                                                if (!activePinch) {
                                                    activePinch = true
                                                    onSendRemoteInputJson("""{"type":"pinch","action":"start","scale":1.0}""")
                                                }
                                                gestureHint = "Pinch Zoom"
                                                onSendRemoteInputJson("""{"type":"pinch","action":"move","scale":${pinchAction.scaleFactor}}""")
                                                prevPinchSpan = span
                                            } else if (!activePinch) {
                                                val scrollAction = recognizer.classifyTwoFingerScroll(cdx, cdy)
                                                if (scrollAction != null) {
                                                    val sDxDp = scrollAction.dx / density
                                                    val sDyDp = scrollAction.dy / density
                                                    val instVx = (cdx / density) / (dtMs / 1000f)
                                                    val instVy = (cdy / density) / (dtMs / 1000f)
                                                    scrollVxDpPerSec = scrollVxDpPerSec * 0.45f + instVx * 0.55f
                                                    scrollVyDpPerSec = scrollVyDpPerSec * 0.45f + instVy * 0.55f
                                                    if (!activeScroll) {
                                                        activeScroll = true
                                                        onSendRemoteInputJson("""{"type":"trackpad_scroll","action":"start","dx":0,"dy":0,"dxDp":0,"dyDp":0}""")
                                                    }
                                                    gestureHint = "2F Scroll"
                                                    onSendRemoteInputJson("""{"type":"trackpad_scroll","action":"move","dx":${scrollAction.dx},"dy":${scrollAction.dy},"dxDp":$sDxDp,"dyDp":$sDyDp}""")
                                                }
                                            }
                                        }
                                        prevTwoFingerCentroid = centroid
                                        if (prevPinchSpan <= 0f) prevPinchSpan = span
                                    }

                                    pressed.size == 1 && maxPointerCount == 1 -> {
                                        val curPos = pressed[0].position
                                        activePointerPos = curPos
                                        val rawDx = curPos.x - prevSinglePos.x
                                        val rawDy = curPos.y - prevSinglePos.y
                                        totalSingleTravelPx += hypot(rawDx.toDouble(), rawDy.toDouble()).toFloat()
                                        prevSinglePos = curPos

                                        val deltaDp = recognizer.computeAcceleratedDeltaDp(rawDx / density, rawDy / density, dtMs)
                                        if (deltaDp.x != 0f || deltaDp.y != 0f) {
                                            val batched = deltaCoalescer.accumulate(deltaDp.x, deltaDp.y, nowMs)
                                            if (batched != null) {
                                                val bDxDp = batched.first
                                                val bDyDp = batched.second
                                                val bDxPx = bDxDp * density
                                                val bDyPx = bDyDp * density
                                                if (isDoubleTapDragging || isPhysicalLeftHeld) {
                                                    gestureHint = "Dragging"
                                                    onSendRemoteInputJson("""{"type":"cursor_drag","action":"move","dx":$bDxPx,"dy":$bDyPx,"dxDp":$bDxDp,"dyDp":$bDyDp}""")
                                                } else {
                                                    gestureHint = "Cursor"
                                                    onSendRemoteInputJson("""{"type":"cursor_move","dx":$bDxPx,"dy":$bDyPx,"dxDp":$bDxDp,"dyDp":$bDyDp}""")
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            val upTimeMs = System.currentTimeMillis()
                            val elapsedMs = (upTimeMs - downTimeMs).coerceAtLeast(1L)
                            deltaCoalescer.flush(upTimeMs)?.let { (fdxDp, fdyDp) ->
                                val fdxPx = fdxDp * density
                                val fdyPx = fdyDp * density
                                if (isDoubleTapDragging || isPhysicalLeftHeld) {
                                    onSendRemoteInputJson("""{"type":"cursor_drag","action":"move","dx":$fdxPx,"dy":$fdyPx,"dxDp":$fdxDp,"dyDp":$fdyDp}""")
                                } else if (maxPointerCount == 1 && !activePinch && !activeScroll) {
                                    onSendRemoteInputJson("""{"type":"cursor_move","dx":$fdxPx,"dy":$fdyPx,"dxDp":$fdxDp,"dyDp":$fdyDp}""")
                                }
                            }
                            activePointerPos = null

                            if (isDoubleTapDragging) {
                                onSendRemoteInputJson("""{"type":"cursor_drag","action":"end"}""")
                            }
                            if (activePinch) {
                                onSendRemoteInputJson("""{"type":"pinch","action":"end","scale":1.0}""")
                            }
                            if (activeScroll) {
                                onSendRemoteInputJson("""{"type":"trackpad_scroll","action":"end","dx":0,"dy":0,"dxDp":0,"dyDp":0}""")
                                recognizer.computeScrollFlingDelta(scrollVxDpPerSec, scrollVyDpPerSec)?.let { fling ->
                                    onSendRemoteInputJson("""{"type":"trackpad_fling","dxDp":${fling.x},"dyDp":${fling.y}}""")
                                    inertiaEngine.fling(
                                        initialVxPerFrame = (scrollVxDpPerSec / 60f),
                                        initialVyPerFrame = (scrollVyDpPerSec / 60f),
                                        isScroll = true
                                    )
                                }
                            }

                            if (!activePinch && !activeScroll && !isDoubleTapDragging && !isPhysicalLeftHeld) {
                                when {
                                    maxPointerCount == 2 -> {
                                        if (recognizer.classifyTwoFingerTap(elapsedMs, maxTwoFingerTravelPx) != null) {
                                            onSendRemoteInputJson("""{"type":"cursor_click","button":"right"}""")
                                        }
                                    }
                                    maxPointerCount == 1 -> {
                                        when (recognizer.classifySingleFingerTap(elapsedMs, totalSingleTravelPx)) {
                                            TouchpadAction.PrimaryClick -> {
                                                lastPrimaryTapUpMs = upTimeMs
                                                onSendRemoteInputJson("""{"type":"cursor_click","button":"left"}""")
                                            }
                                            TouchpadAction.LongPressClick -> {
                                                onSendRemoteInputJson("""{"type":"cursor_click","button":"long"}""")
                                            }
                                            else -> Unit
                                        }
                                    }
                                }
                            }
                            gestureHint = null
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            if (fullScreenMode) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val stepPx = 28.dp.toPx()
                    val dotRadius = 1.3.dp.toPx()
                    var y = stepPx * 0.5f
                    while (y < size.height) {
                        var x = stepPx * 0.5f
                        while (x < size.width) {
                            drawCircle(
                                color = dotGridColor,
                                radius = dotRadius,
                                center = Offset(x, y)
                            )
                            x += stepPx
                        }
                        y += stepPx
                    }
                    activePointerPos?.let { pos ->
                        drawCircle(
                            color = rippleHaloColor,
                            radius = 30.dp.toPx(),
                            center = pos
                        )
                        drawCircle(
                            color = rippleCoreColor,
                            radius = 7.dp.toPx(),
                            center = pos
                        )
                    }
                }
                gestureHint?.let { activeHint ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 18.dp)
                    ) {
                        Text(
                            text = activeHint,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                        )
                    }
                }
            } else {
                Text(
                    text = gestureHint ?: if (isDirectTouchMode) {
                        "Direct Touch Stream (1:1)"
                    } else {
                        "1F Cursor · 2F Scroll/Pinch · 3F Nav"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Physical laptop-style Left / Right click split bar (Left press-and-hold supports drag)
        if (!isDirectTouchMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = if (fullScreenMode) 12.dp else 0.dp, vertical = if (fullScreenMode) 4.dp else 0.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .testTag("trackpad_left_click_button")
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                                val downAt = System.currentTimeMillis()
                                isPhysicalLeftHeld = true
                                var dragStarted = false
                                var pressed = true
                                while (pressed) {
                                    val ev = awaitPointerEvent()
                                    ev.changes.forEach { it.consume() }
                                    val stillDown = ev.changes.any { it.pressed }
                                    if (!dragStarted && (System.currentTimeMillis() - downAt) >= 180L && stillDown) {
                                        dragStarted = true
                                        gestureHint = "Drag Hold"
                                        onSendRemoteInputJson("""{"type":"cursor_drag","action":"start"}""")
                                    }
                                    if (!stillDown) {
                                        pressed = false
                                    }
                                }
                                isPhysicalLeftHeld = false
                                if (dragStarted) {
                                    onSendRemoteInputJson("""{"type":"cursor_drag","action":"end"}""")
                                    gestureHint = null
                                } else {
                                    onSendRemoteInputJson("""{"type":"cursor_click","button":"left"}""")
                                }
                            }
                        },
                    shape = RoundedCornerShape(12.dp),
                    color = if (isPhysicalLeftHeld) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 1.dp
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = if (isPhysicalLeftHeld) "Drag Hold" else "Left Click",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = if (isPhysicalLeftHeld) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                Surface(
                    onClick = { onSendRemoteInputJson("""{"type":"cursor_click","button":"right"}""") },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("trackpad_right_click_button"),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 1.dp
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = "Right Click",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }

        if (!fullScreenMode) {

        // Single-line horizontal navigation bar for global keys
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val navActions = listOf(
                Triple("Back", "back", rememberVectorPainter(Icons.AutoMirrored.Filled.ArrowBack)),
                Triple("Home", "home", rememberVectorPainter(Icons.Default.Home)),
                Triple("Recents", "recents", painterResource(R.drawable.ic_view_carousel)),
                Triple("Alerts", "notifications", rememberVectorPainter(Icons.Default.Notifications))
            )
            navActions.forEach { (label, keyCmd, icon) ->
                OutlinedButton(
                    onClick = { onSendRemoteInputJson("""{"type":"key","key":"$keyCmd"}""") },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("remote_key_$keyCmd")
                ) {
                    Icon(
                        painter = icon,
                        contentDescription = label,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        }
    }
}

/**
 * Backwards-compatible alias delegating to [MultiTouchTrackpadSurface].
 */
@Composable
fun ContinuousRemoteTouchPad(
    engineMode: RemoteEngineMode,
    onSendRemoteInputJson: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    MultiTouchTrackpadSurface(
        engineMode = engineMode,
        onSendRemoteInputJson = onSendRemoteInputJson,
        modifier = modifier
    )
}
