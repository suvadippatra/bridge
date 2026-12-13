package com.omni.bridge.desktop

import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.MotionEvent
import android.view.View
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ExternalDisplayInfo(
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val refreshRateHz: Float
)

data class AospDesktopBypassAdvice(
    val manufacturer: String,
    val romProfile: String,
    val summary: String,
    val adbCommands: List<String>,
    val supportsDeveloperOptionsShortcut: Boolean = true
)

data class DesktopPresentationUiState(
    val externalDisplays: List<ExternalDisplayInfo> = emptyList(),
    val isPresentationActive: Boolean = false,
    val activeDisplayName: String = "",
    val bypassAdvice: AospDesktopBypassAdvice = AospDesktopBypassAdvisor.detectForCurrentDevice(),
    val statusMessage: String = "No external DP Alt / HDMI display detected"
)

/**
 * Monitors wired DP Alt / HDMI external displays via [DisplayManager.DisplayListener],
 * maintains the shared [DesktopWorkspaceState] (floating windows, snap preview, dock, virtual cursor),
 * and renders a live interactive [android.app.Presentation] surface synchronized with the phone trackpad
 * and DirectScreen workspace.
 */
class DesktopPresentationManager(
    private val context: Context
) {
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

    private val _state = MutableStateFlow(DesktopPresentationUiState())
    val state: StateFlow<DesktopPresentationUiState> = _state.asStateFlow()

    private val _workspaceState = MutableStateFlow(DesktopWorkspaceState())
    val workspaceState: StateFlow<DesktopWorkspaceState> = _workspaceState.asStateFlow()

    private var activePresentation: BridgeExternalPresentation? = null
    private var registered = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshExternalDisplays()
        override fun onDisplayRemoved(displayId: Int) {
            if (activePresentation?.display?.displayId == displayId) {
                stopExternalPresentation()
            }
            refreshExternalDisplays()
        }
        override fun onDisplayChanged(displayId: Int) = refreshExternalDisplays()
    }

    fun startMonitoring() {
        if (!registered) {
            runCatching {
                displayManager?.registerDisplayListener(displayListener, null)
                registered = true
            }
        }
        refreshExternalDisplays()
    }

    fun stopMonitoring() {
        stopExternalPresentation()
        if (registered) {
            runCatching { displayManager?.unregisterDisplayListener(displayListener) }
            registered = false
        }
    }

    fun updateWorkspace(next: DesktopWorkspaceState) {
        _workspaceState.value = next
        activePresentation?.renderWorkspace(next)
    }

    fun moveCursor(dx: Float, dy: Float): DesktopPoint {
        val current = _workspaceState.value
        val nextX = (current.cursorPosition.x + dx).coerceIn(0f, current.canvasWidth)
        val nextY = (current.cursorPosition.y + dy).coerceIn(0f, current.canvasHeight)
        val nextCursor = DesktopPoint(nextX, nextY)
        updateWorkspace(current.copy(cursorPosition = nextCursor))
        return nextCursor
    }

    fun normalizedCursorPosition(): Pair<Float, Float> {
        val ws = _workspaceState.value
        val nx = (ws.cursorPosition.x / ws.canvasWidth.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val ny = (ws.cursorPosition.y / ws.canvasHeight.coerceAtLeast(1f)).coerceIn(0f, 1f)
        return nx to ny
    }

    fun refreshExternalDisplays() {
        val presentationDisplays = runCatching {
            displayManager?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)?.toList().orEmpty()
        }.getOrDefault(emptyList())

        val infos = presentationDisplays.map { d ->
            val mode = d.mode
            ExternalDisplayInfo(
                displayId = d.displayId,
                name = d.name.orEmpty().ifBlank { "External Display #${d.displayId}" },
                width = mode.physicalWidth,
                height = mode.physicalHeight,
                refreshRateHz = mode.refreshRate
            )
        }
        _state.update {
            it.copy(
                externalDisplays = infos,
                statusMessage = if (infos.isEmpty()) {
                    "Connect USB-C DP Alt / HDMI monitor or use AnyScreen / DirectScreen"
                } else {
                    "${infos.size} external display(s) ready: ${infos.first().name}"
                }
            )
        }
    }

    fun startExternalPresentation(activityContext: Context, displayId: Int? = null): Boolean {
        val displays = runCatching {
            displayManager?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)?.toList().orEmpty()
        }.getOrDefault(emptyList())

        val target = if (displayId != null) {
            displays.firstOrNull { it.displayId == displayId }
        } else {
            displays.firstOrNull()
        } ?: return false

        stopExternalPresentation()
        return runCatching {
            val pres = BridgeExternalPresentation(
                outerContext = activityContext,
                display = target,
                initialWorkspace = _workspaceState.value,
                onWorkspaceChanged = { next -> updateWorkspace(next) }
            )
            pres.show()
            activePresentation = pres
            _state.update {
                it.copy(
                    isPresentationActive = true,
                    activeDisplayName = target.name.orEmpty().ifBlank { "Display #${target.displayId}" },
                    statusMessage = "Projecting on ${target.name}"
                )
            }
            true
        }.getOrElse { err ->
            _state.update { it.copy(statusMessage = "Presentation error: ${err.message}") }
            false
        }
    }

    fun stopExternalPresentation() {
        runCatching { activePresentation?.dismiss() }
        activePresentation = null
        _state.update {
            it.copy(
                isPresentationActive = false,
                activeDisplayName = ""
            )
        }
    }

    fun openDeveloperOptions(ctx: Context): Boolean {
        return runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun launchAppOnExternalDisplay(packageName: String): Boolean {
        return runCatching {
            val targetDisplayId = _state.value.externalDisplays.firstOrNull()?.displayId ?: return false
            val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            } ?: return false
            val options = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(targetDisplayId)
            context.startActivity(launchIntent, options.toBundle())
            true
        }.getOrDefault(false)
    }

    private class BridgeExternalPresentation(
        outerContext: Context,
        display: Display,
        initialWorkspace: DesktopWorkspaceState,
        private val onWorkspaceChanged: (DesktopWorkspaceState) -> Unit
    ) : Presentation(outerContext, display) {

        private var desktopView: ExternalDesktopCanvasView? = null
        private var currentWorkspace: DesktopWorkspaceState = initialWorkspace

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val mode = display.mode
            val subtitle = "${display.name} · ${mode.physicalWidth}x${mode.physicalHeight} @ ${mode.refreshRate.toInt()}Hz"
            val view = ExternalDesktopCanvasView(context, subtitle, currentWorkspace, onWorkspaceChanged)
            desktopView = view
            setContentView(view)
        }

        fun renderWorkspace(next: DesktopWorkspaceState) {
            currentWorkspace = next
            desktopView?.updateState(next)
        }
    }

    private class ExternalDesktopCanvasView(
        context: Context,
        private val displaySubtitle: String,
        initialWorkspace: DesktopWorkspaceState,
        private val onWorkspaceChanged: (DesktopWorkspaceState) -> Unit
    ) : View(context) {

        private data class HitTarget(
            val rect: RectF,
            val windowId: String,
            val kind: TargetKind,
            val actionLabel: String = ""
        )

        private enum class TargetKind {
            MINIMIZE_BTN,
            MAXIMIZE_BTN,
            HEADER_BAR,
            PANEL_ACTION,
            WINDOW_BODY,
            DOCK_PILL
        }

        @Volatile
        private var workspace: DesktopWorkspaceState = initialWorkspace
        private var lastPanelStatus: String = "Interactive Desktop Ready"
        private var dragWindowId: String? = null
        private var lastTouchX: Float = 0f
        private var lastTouchY: Float = 0f
        private val hitTargets = mutableListOf<HitTarget>()

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0D1117.toInt() }
        private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF161B22.toInt() }
        private val windowBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1C232D.toInt() }
        private val titleBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF243040.toInt() }
        private val titleBarFocusedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2C3E55.toInt() }
        private val actionPillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF263344.toInt() }
        private val actionPillFocusedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1F6FEB.toInt() }
        private val headerBtnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF303B4A.toInt() }
        private val focusedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF58A6FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val unfocusedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF30363D.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        private val snapPreviewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x4458A6FF.toInt()
            style = Paint.Style.FILL
        }
        private val dockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEE161B22.toInt() }
        private val dockPillActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F81F7.toInt() }
        private val dockPillIdlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF21262D.toInt() }
        private val cursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF58A6FF.toInt() }
        private val cursorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val textPrimaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF0F6FC.toInt()
            textSize = 24f
        }
        private val textSecondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF8B949E.toInt()
            textSize = 18f
        }
        private val textActionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE6EDF3.toInt()
            textSize = 18f
        }
        private val tempRect = RectF()

        fun updateState(next: DesktopWorkspaceState) {
            workspace = next
            postInvalidate()
        }

        private fun panelSummaryAndActions(appTag: String): Pair<String, List<String>> =
            when (appTag.lowercase()) {
                "files" -> "Remote & Local File Explorer" to listOf("Browse", "Quick Drop")
                "comms" -> "Messages, Calls & Clipboard" to listOf("Sync Now", "Clipboard")
                "audio" -> "Audio & Screen Studio" to listOf("Cast Audio", "Trackpad")
                else -> "Live Panel · ${appTag.uppercase()}" to listOf("Focus", "Refresh")
            }

        private fun currentScale(): Triple<Float, Float, Float> {
            val w = width.toFloat().coerceAtLeast(1f)
            val h = height.toFloat().coerceAtLeast(1f)
            val ws = workspace
            val topBarH = 52f
            val contentTop = topBarH + 8f
            val contentH = (h - contentTop).coerceAtLeast(1f)
            val scaleX = w / ws.canvasWidth.coerceAtLeast(1f)
            val scaleY = contentH / ws.canvasHeight.coerceAtLeast(1f)
            return Triple(contentTop, scaleX, scaleY)
        }

        override fun onGenericMotionEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
                val (contentTop, scaleX, scaleY) = currentScale()
                val wx = (event.x / scaleX).coerceIn(0f, workspace.canvasWidth)
                val wy = ((event.y - contentTop) / scaleY).coerceIn(0f, workspace.canvasHeight)
                workspace = workspace.copy(cursorPosition = DesktopPoint(wx, wy))
                postInvalidate()
                return true
            }
            return super.onGenericMotionEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val (contentTop, scaleX, scaleY) = currentScale()
            val x = event.x
            val y = event.y

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = x
                    lastTouchY = y
                    val hit = hitTargets.asReversed().firstOrNull { it.rect.contains(x, y) } ?: return false
                    var next = workspace
                    when (hit.kind) {
                        TargetKind.DOCK_PILL -> {
                            val win = next.windows.firstOrNull { it.id == hit.windowId }
                            next = if (win != null && !win.isMinimized && next.activeWindowId == hit.windowId) {
                                DesktopWindowManager.toggleMinimize(next, hit.windowId)
                            } else {
                                DesktopWindowManager.focusWindow(next, hit.windowId)
                            }
                            lastPanelStatus = "Dock: ${win?.title ?: hit.windowId}"
                        }
                        TargetKind.MINIMIZE_BTN -> {
                            next = DesktopWindowManager.toggleMinimize(next, hit.windowId)
                            lastPanelStatus = "Minimized panel"
                        }
                        TargetKind.MAXIMIZE_BTN -> {
                            next = DesktopWindowManager.focusWindow(next, hit.windowId)
                            next = DesktopWindowManager.toggleMaximize(next, hit.windowId)
                            lastPanelStatus = "Toggled maximize"
                        }
                        TargetKind.HEADER_BAR -> {
                            next = DesktopWindowManager.focusWindow(next, hit.windowId)
                            dragWindowId = hit.windowId
                        }
                        TargetKind.PANEL_ACTION -> {
                            next = DesktopWindowManager.focusWindow(next, hit.windowId)
                            lastPanelStatus = "Action: ${hit.actionLabel}"
                        }
                        TargetKind.WINDOW_BODY -> {
                            next = DesktopWindowManager.focusWindow(next, hit.windowId)
                        }
                    }
                    workspace = next
                    onWorkspaceChanged(next)
                    postInvalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val activeDragId = dragWindowId ?: return false
                    val dx = (x - lastTouchX) / scaleX
                    val dy = (y - lastTouchY) / scaleY
                    lastTouchX = x
                    lastTouchY = y
                    val wx = (x / scaleX).coerceIn(0f, workspace.canvasWidth)
                    val wy = ((y - contentTop) / scaleY).coerceIn(0f, workspace.canvasHeight)
                    val snapZone = DesktopWindowManager.detectSnapZone(
                        DesktopPoint(wx, wy),
                        workspace.canvasWidth,
                        workspace.canvasHeight
                    )
                    val moved = DesktopWindowManager.moveWindow(workspace, activeDragId, dx, dy)
                        .copy(
                            cursorPosition = DesktopPoint(wx, wy),
                            activeSnapPreview = snapZone
                        )
                    workspace = moved
                    onWorkspaceChanged(moved)
                    postInvalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val activeDragId = dragWindowId
                    dragWindowId = null
                    if (activeDragId != null && workspace.activeSnapPreview != WindowSnapZone.NONE) {
                        val snappedBounds = DesktopWindowManager.snapBounds(
                            workspace.activeSnapPreview,
                            workspace.canvasWidth,
                            workspace.canvasHeight,
                            workspace.dockHeight
                        )
                        val next = if (snappedBounds != null) {
                            workspace.copy(
                                activeSnapPreview = WindowSnapZone.NONE,
                                windows = workspace.windows.map { win ->
                                    if (win.id == activeDragId) {
                                        win.copy(
                                            bounds = snappedBounds,
                                            isMaximized = workspace.activeSnapPreview == WindowSnapZone.MAXIMIZE
                                        )
                                    } else {
                                        win
                                    }
                                }
                            )
                        } else {
                            workspace.copy(activeSnapPreview = WindowSnapZone.NONE)
                        }
                        workspace = next
                        onWorkspaceChanged(next)
                        postInvalidate()
                    }
                    return activeDragId != null
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            hitTargets.clear()

            val w = width.toFloat().coerceAtLeast(1f)
            val h = height.toFloat().coerceAtLeast(1f)
            val ws = workspace

            canvas.drawRect(0f, 0f, w, h, bgPaint)

            val topBarH = 52f
            canvas.drawRect(0f, 0f, w, topBarH, headerPaint)
            canvas.drawText("Bridge External Display", 24f, 34f, textPrimaryPaint)
            val statusBadgeText = "$lastPanelStatus · $displaySubtitle"
            val subWidth = textSecondaryPaint.measureText(statusBadgeText)
            canvas.drawText(
                statusBadgeText,
                (w - subWidth - 24f).coerceAtLeast(360f),
                33f,
                textSecondaryPaint
            )

            val contentTop = topBarH + 8f
            val contentH = (h - contentTop).coerceAtLeast(1f)
            val scaleX = w / ws.canvasWidth.coerceAtLeast(1f)
            val scaleY = contentH / ws.canvasHeight.coerceAtLeast(1f)

            // Snap preview overlay if dragging toward screen edge
            if (ws.activeSnapPreview != WindowSnapZone.NONE) {
                DesktopWindowManager.snapBounds(
                    ws.activeSnapPreview,
                    ws.canvasWidth,
                    ws.canvasHeight,
                    ws.dockHeight
                )?.let { snap ->
                    tempRect.set(
                        snap.left * scaleX + 8f,
                        contentTop + snap.top * scaleY + 8f,
                        snap.right * scaleX - 8f,
                        contentTop + snap.bottom * scaleY - 8f
                    )
                    canvas.drawRoundRect(tempRect, 18f, 18f, snapPreviewPaint)
                    canvas.drawRoundRect(tempRect, 18f, 18f, focusedBorderPaint)
                }
            }

            // Floating windows in Z-order with live interactive headers & actions
            ws.windows.filterNot { it.isMinimized }.sortedBy { it.zIndex }.forEach { win ->
                val isFocused = win.id == ws.activeWindowId
                val left = win.bounds.left * scaleX
                val top = contentTop + win.bounds.top * scaleY
                val right = win.bounds.right * scaleX
                val bottom = contentTop + win.bounds.bottom * scaleY
                val titleH = 42f.coerceAtMost((bottom - top) * 0.35f)

                val bodyRect = RectF(left, top, right, bottom)
                canvas.drawRoundRect(bodyRect, 16f, 16f, windowBodyPaint)
                hitTargets.add(HitTarget(bodyRect, win.id, TargetKind.WINDOW_BODY))

                val headerRect = RectF(left, top, right, top + titleH)
                canvas.drawRoundRect(
                    headerRect,
                    16f,
                    16f,
                    if (isFocused) titleBarFocusedPaint else titleBarPaint
                )
                hitTargets.add(HitTarget(headerRect, win.id, TargetKind.HEADER_BAR))

                canvas.drawRoundRect(
                    bodyRect,
                    16f,
                    16f,
                    if (isFocused) focusedBorderPaint else unfocusedBorderPaint
                )

                // Live header title & control buttons (Minimize / Maximize)
                canvas.drawText(win.title, left + 16f, top + titleH * 0.66f, textPrimaryPaint)

                val btnSize = (titleH - 12f).coerceIn(18f, 28f)
                val btnTop = top + (titleH - btnSize) / 2f
                val maxBtnRight = right - 12f
                val maxBtnRect = RectF(maxBtnRight - btnSize, btnTop, maxBtnRight, btnTop + btnSize)
                val minBtnRight = maxBtnRect.left - 8f
                val minBtnRect = RectF(minBtnRight - btnSize, btnTop, minBtnRight, btnTop + btnSize)

                canvas.drawRoundRect(minBtnRect, 8f, 8f, headerBtnPaint)
                canvas.drawText("–", minBtnRect.left + btnSize * 0.30f, minBtnRect.bottom - 5f, textActionPaint)
                hitTargets.add(HitTarget(minBtnRect, win.id, TargetKind.MINIMIZE_BTN))

                canvas.drawRoundRect(maxBtnRect, 8f, 8f, headerBtnPaint)
                canvas.drawText(
                    if (win.isMaximized) "❐" else "□",
                    maxBtnRect.left + btnSize * 0.22f,
                    maxBtnRect.bottom - 5f,
                    textActionPaint
                )
                hitTargets.add(HitTarget(maxBtnRect, win.id, TargetKind.MAXIMIZE_BTN))

                // Live panel body summary & interactive action pills
                val (summary, actions) = panelSummaryAndActions(win.appTag)
                val bodyStartY = top + titleH + 30f
                if (bodyStartY < bottom - 16f) {
                    canvas.drawText(summary, left + 16f, bodyStartY, textSecondaryPaint)
                }

                val pillTop = bodyStartY + 18f
                val pillH = 34f
                if (pillTop + pillH < bottom - 10f) {
                    var pillX = left + 16f
                    actions.forEach { label ->
                        val pillW = (textActionPaint.measureText(label) + 28f).coerceAtLeast(88f)
                        if (pillX + pillW <= right - 14f) {
                            val pillRect = RectF(pillX, pillTop, pillX + pillW, pillTop + pillH)
                            canvas.drawRoundRect(
                                pillRect,
                                12f,
                                12f,
                                if (isFocused) actionPillFocusedPaint else actionPillPaint
                            )
                            canvas.drawText(label, pillX + 14f, pillTop + 23f, textActionPaint)
                            hitTargets.add(HitTarget(pillRect, win.id, TargetKind.PANEL_ACTION, label))
                            pillX += pillW + 10f
                        }
                    }
                }
            }

            // Floating Dock Bar
            val dockW = (ws.windows.size * 180f + 48f).coerceAtMost(w * 0.85f)
            val dockH = 56f
            val dockLeft = (w - dockW) / 2f
            val dockTop = h - dockH - 16f
            tempRect.set(dockLeft, dockTop, dockLeft + dockW, dockTop + dockH)
            canvas.drawRoundRect(tempRect, 28f, 28f, dockPaint)
            canvas.drawRoundRect(tempRect, 28f, 28f, unfocusedBorderPaint)

            val pillStep = (dockW - 32f) / ws.windows.size.coerceAtLeast(1)
            ws.windows.forEachIndexed { idx, win ->
                val isFocused = !win.isMinimized && win.id == ws.activeWindowId
                val px = dockLeft + 16f + idx * pillStep
                val dockPillRect = RectF(px + 6f, dockTop + 10f, px + pillStep - 6f, dockTop + dockH - 10f)
                canvas.drawRoundRect(
                    dockPillRect,
                    18f,
                    18f,
                    if (isFocused) dockPillActivePaint else dockPillIdlePaint
                )
                canvas.drawText(win.title.take(12), px + 18f, dockTop + 35f, textActionPaint)
                hitTargets.add(HitTarget(dockPillRect, win.id, TargetKind.DOCK_PILL))
            }

            // Virtual trackpad cursor
            val cx = (ws.cursorPosition.x * scaleX).coerceIn(8f, w - 8f)
            val cy = (contentTop + ws.cursorPosition.y * scaleY).coerceIn(contentTop, h - 8f)
            canvas.drawCircle(cx, cy, 11f, cursorFillPaint)
            canvas.drawCircle(cx, cy, 11f, cursorStrokePaint)
        }
    }
}

object AospDesktopBypassAdvisor {
    fun detectForCurrentDevice(): AospDesktopBypassAdvice {
        val mfg = Build.MANUFACTURER.orEmpty()
        val lower = mfg.lowercase()
        val baseAdb = listOf(
            "adb shell settings put global force_desktop_mode_on_external_displays 1",
            "adb shell settings put global enable_freeform_support 1",
            "adb shell settings put global force_resizable_activities 1"
        )
        return when {
            lower.contains("lenovo") || lower.contains("motorola") -> AospDesktopBypassAdvice(
                manufacturer = mfg,
                romProfile = "Lenovo ZUI / Motorola Ready For",
                summary = "Enable Force Desktop Mode & Freeform Windows via Developer Options or Shizuku/ADB to prevent OEM launcher hijacking.",
                adbCommands = baseAdb + "adb shell pm disable-user --user 0 com.zui.desktop"
            )
            lower.contains("samsung") -> AospDesktopBypassAdvice(
                manufacturer = mfg,
                romProfile = "Samsung One UI / DeX",
                summary = "Toggle off Auto-Start DeX on HDMI in Settings > Connected Devices, then enable AOSP Freeform & Desktop Mode.",
                adbCommands = baseAdb
            )
            else -> AospDesktopBypassAdvice(
                manufacturer = mfg.ifBlank { "Android" },
                romProfile = "Standard AOSP Desktop",
                summary = "Enable 'Force desktop mode' and 'Enable freeform windows' in Developer Options or run the ADB/Shizuku commands below.",
                adbCommands = baseAdb
            )
        }
    }
}
