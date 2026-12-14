package com.omni.bridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.omni.bridge.remote.HostCursorController
import com.omni.bridge.remote.StreamTouchInjector
import com.omni.bridge.remote.TouchEdgeGesture
import com.omni.bridge.security.BankingAppPauseGuard
import com.omni.bridge.security.WindowInspectionInput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Dual-purpose AccessibilityService for sideloaded Bridge nodes:
 * 1. Source 3B of the 3-Source Caller Name Harvester:
 *    Watches `packageName == "com.truecaller"` (Truecaller / Truecaller Lite) floating Caller ID
 *    overlay windows (`TYPE_WINDOW_STATE_CHANGED` & `TYPE_WINDOW_CONTENT_CHANGED`), scrapes the
 *    Accessibility node tree for the caller name and spam warning while filtering out generic
 *    button labels (`"Answer"`, `"Reject"`, `"Mute"`, `"Speaker"`, `"Truecaller"`, `"Incoming call"`, etc.),
 *    and immediately emits a [TruecallerHarvestEvent] to [CallerIdAndTelecomBridge].
 * 2. Auto-Bypass Permission, Prompt & Quick Settings System Hotspot Helper:
 *    Optionally assists with known system confirmation dialogs and Quick Settings Hotspot tile
 *    activation when explicitly armed by the user for 3-Tier Connection Escalation.
 */
class AutoBypassAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo?.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                } else {
                    0
                }
            notificationTimeout = 80L
        }
        BankingAppPauseGuard.refreshInstalledPaymentPackages(applicationContext)
        BankingAppPauseGuard.addProjectionPauseListener(BANKING_GUARD_LISTENER_ID) { paused ->
            if (paused) {
                pendingQuickSettingsHotspotToggle = false
                pendingWhatsAppSendUntilMs = 0L
                synchronized(gestureLock) {
                    activeDragStroke = null
                }
                hostCursorController?.onPrivacyPaused()
            }
        }
        hostCursorController?.shutdown()
        val cursorController = HostCursorController(this) {
            val (w, h) = resolvePhysicalDisplaySize(this)
            w.toInt().coerceAtLeast(1) to h.toInt().coerceAtLeast(1)
        }
        hostCursorController = cursorController
        streamTouchInjector?.shutdown()
        streamTouchInjector = StreamTouchInjector(this, cursorController) {
            val (w, h) = resolvePhysicalDisplaySize(this)
            w.toInt().coerceAtLeast(1) to h.toInt().coerceAtLeast(1)
        }
        activeInstance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventPkg = event.packageName?.toString()?.trim().orEmpty()

        // 0. 4-Pillar Fail-Closed Banking & UPI Privacy Guard: inspect all interactive windows
        val shouldPause = runCatching {
            val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
            val activePkg = activeRoot?.packageName?.toString()?.trim().orEmpty().ifEmpty { eventPkg }
            val interactiveWindows = runCatching { windows }.getOrNull().orEmpty()

            val windowInputs = if (interactiveWindows.isNotEmpty()) {
                interactiveWindows.map { win ->
                    val winRoot = runCatching { win.root }.getOrNull()
                    val winPkg = winRoot?.packageName?.toString()?.trim().orEmpty()
                        .ifEmpty { if (win.isFocused || win.isActive) activePkg else "" }
                    val scraped = scrapeWindowSignals(winRoot)
                    WindowInspectionInput(
                        packageName = winPkg,
                        windowType = win.type,
                        isFocused = win.isFocused,
                        isActive = win.isActive,
                        hasRootNode = winRoot != null,
                        isSecureWindow = false,
                        eventClassName = if (win.isFocused || win.isActive) event.className?.toString() else null,
                        urlBarTexts = scraped.urlBarTexts,
                        sdkClassNames = scraped.sdkClassNames,
                        nodeTexts = scraped.paymentUriTexts
                    )
                }
            } else {
                val inspectNode = activeRoot ?: event.source
                val hasRoot = if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                    true
                } else {
                    activeRoot != null
                }
                val scraped = scrapeWindowSignals(inspectNode)
                listOf(
                    WindowInspectionInput(
                        packageName = activePkg,
                        windowType = AccessibilityWindowInfo.TYPE_APPLICATION,
                        isFocused = true,
                        isActive = true,
                        hasRootNode = hasRoot,
                        isSecureWindow = false,
                        eventClassName = event.className?.toString(),
                        urlBarTexts = scraped.urlBarTexts,
                        sdkClassNames = scraped.sdkClassNames,
                        nodeTexts = scraped.paymentUriTexts
                    )
                )
            }

            BankingAppPauseGuard.onInteractiveWindowsChanged(
                windows = windowInputs,
                activePackage = activePkg,
                context = applicationContext
            )
        }.getOrElse {
            BankingAppPauseGuard.failClosed("window_inspection_error", eventPkg)
        }

        if (shouldPause || BankingAppPauseGuard.isPaused.value) {
            return
        }

        val pkg = eventPkg

        // 1. Truecaller / Truecaller Lite floating overlay & notification node scraper
        if (_isTruecallerScraperEnabled.value && CallNotificationListener.isTruecallerPackage(pkg)) {
            val collectedTexts = mutableListOf<String>()
            event.text?.forEach { seq ->
                val str = seq?.toString()?.trim().orEmpty()
                if (str.isNotEmpty()) collectedTexts.add(str)
            }
            event.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                collectedTexts.add(it)
            }

            val rootNode = event.source ?: runCatching { rootInActiveWindow }.getOrNull()
            if (rootNode != null) {
                collectNodeTexts(rootNode, collectedTexts, maxDepth = 10)
            }

            val harvested = parseTruecallerTexts(collectedTexts)
            if (harvested != null) {
                _lastScrapedCaller.value = harvested.callerName
                CallNotificationListener.emitHarvestEvent(harvested)
            }
            return
        }

        // 2. Quick Settings System Tethered Hotspot tile automation when requested by 3-Tier Escalation
        if (pendingQuickSettingsHotspotToggle && isSystemDialogPackage(pkg)) {
            val root = runCatching { rootInActiveWindow }.getOrNull()
            if (root != null && tryClickHotspotQuickSettingsTile(root)) {
                pendingQuickSettingsHotspotToggle = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) }
                } else {
                    runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
                }
                return
            }
        }

        // 3. Optional MediaProjection / Bluetooth pairing confirmation auto-accept when armed
        if ((autoAcceptSystemDialogs || singleHeadphoneBypassEnabled) && isSystemDialogPackage(pkg)) {
            val root = runCatching { rootInActiveWindow }.getOrNull() ?: return
            tryClickPositiveSystemDialogButton(root)
            return
        }

        // 4. Optional Pro non-Play-Store opt-in WhatsApp Send button click (strictly blocked under BankingAppPauseGuard)
        if (_isProWhatsAppAutoSendEnabled.value &&
            !BankingAppPauseGuard.isPaused.value &&
            CallNotificationListener.isWhatsAppPackage(pkg) &&
            System.currentTimeMillis() <= pendingWhatsAppSendUntilMs
        ) {
            clickWhatsAppSendButtonIfArmed()
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        BankingAppPauseGuard.removeProjectionPauseListener(BANKING_GUARD_LISTENER_ID)
        streamTouchInjector?.shutdown()
        streamTouchInjector = null
        hostCursorController?.shutdown()
        hostCursorController = null
        if (activeInstance === this) {
            activeInstance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    private data class ScrapedWindowSignals(
        val urlBarTexts: List<String>,
        val sdkClassNames: List<String>,
        val paymentUriTexts: List<String>
    )

    private fun scrapeWindowSignals(root: AccessibilityNodeInfo?): ScrapedWindowSignals {
        if (root == null) return ScrapedWindowSignals(emptyList(), emptyList(), emptyList())
        val urlBarTexts = mutableListOf<String>()
        val sdkClassNames = mutableListOf<String>()
        val paymentUriTexts = mutableListOf<String>()
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        var visited = 0
        while (stack.isNotEmpty() && visited < 120) {
            val (node, depth) = stack.removeLast()
            visited++

            val viewId = node.viewIdResourceName?.toString()
            if (BankingAppPauseGuard.isBrowserUrlBarViewId(viewId)) {
                node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { urlBarTexts.add(it) }
                node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { urlBarTexts.add(it) }
            }

            val cls = node.className?.toString()
            if (BankingAppPauseGuard.containsSensitiveSdkClass(cls)) {
                cls?.let { sdkClassNames.add(it) }
            }

            val nodeText = node.text?.toString()?.trim()
            if (!nodeText.isNullOrEmpty() && nodeText.contains("://")) {
                paymentUriTexts.add(nodeText)
            }

            if (depth < 12) {
                val count = node.childCount
                for (i in 0 until count) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    stack.addLast(child to (depth + 1))
                }
            }
        }
        return ScrapedWindowSignals(urlBarTexts, sdkClassNames, paymentUriTexts)
    }

    private fun collectNodeTexts(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        depth: Int = 0,
        maxDepth: Int = 10
    ) {
        if (node == null || depth > maxDepth || out.size >= 40) return
        val className = node.className?.toString().orEmpty()
        val isButtonWidget = className.contains("Button", ignoreCase = true) ||
            className.contains("ImageButton", ignoreCase = true)

        if (!isButtonWidget) {
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                out.add(it)
            }
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                out.add(it)
            }
        }
        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectNodeTexts(child, out, depth + 1, maxDepth)
        }
    }

    private fun isSystemDialogPackage(pkg: String): Boolean {
        return pkg.contains("systemui", ignoreCase = true) ||
            pkg.contains("permissioncontroller", ignoreCase = true) ||
            pkg.contains("settings", ignoreCase = true)
    }

    private fun tryClickPositiveSystemDialogButton(root: AccessibilityNodeInfo) {
        for (label in POSITIVE_BUTTON_LABELS) {
            val matches = runCatching { root.findAccessibilityNodeInfosByText(label) }.getOrNull() ?: continue
            for (node in matches) {
                if (node.isClickable && node.isEnabled) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return
                }
            }
        }
    }

    private fun tryClickHotspotQuickSettingsTile(root: AccessibilityNodeInfo): Boolean {
        for (label in HOTSPOT_QS_TILE_LABELS) {
            val matches = runCatching { root.findAccessibilityNodeInfosByText(label) }.getOrNull() ?: continue
            for (node in matches) {
                val clickableTarget = findClickableSelfOrParent(node)
                if (clickableTarget != null && clickableTarget.isEnabled) {
                    val clicked = clickableTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (clicked) return true
                }
            }
        }
        return false
    }

    private fun findClickableSelfOrParent(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var current = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable) return current
            current = runCatching { current.parent }.getOrNull()
            depth++
        }
        return null
    }

    companion object {
        @Volatile
        private var activeInstance: AutoBypassAccessibilityService? = null

        @Volatile
        private var streamTouchInjector: StreamTouchInjector? = null

        @Volatile
        private var hostCursorController: HostCursorController? = null

        @Volatile
        private var pendingQuickSettingsHotspotToggle: Boolean = false

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _lastScrapedCaller = MutableStateFlow<String?>(null)
        val lastScrapedCaller: StateFlow<String?> = _lastScrapedCaller.asStateFlow()

        @Volatile
        var autoAcceptSystemDialogs: Boolean = false

        private val _isTruecallerScraperEnabled = MutableStateFlow(false)
        val isTruecallerScraperEnabled: StateFlow<Boolean> = _isTruecallerScraperEnabled.asStateFlow()

        private val _isProWhatsAppAutoSendEnabled = MutableStateFlow(false)
        val isProWhatsAppAutoSendEnabled: StateFlow<Boolean> = _isProWhatsAppAutoSendEnabled.asStateFlow()

        @Volatile
        private var pendingWhatsAppSendUntilMs: Long = 0L

        @Volatile
        private var singleHeadphoneBypassEnabled: Boolean = false

        fun setTruecallerScraperEnabled(enabled: Boolean) {
            _isTruecallerScraperEnabled.value = enabled
        }

        fun setProWhatsAppAutoSendEnabled(enabled: Boolean) {
            _isProWhatsAppAutoSendEnabled.value = enabled
            if (!enabled) {
                pendingWhatsAppSendUntilMs = 0L
            }
        }

        fun armWhatsAppSendOnce(ttlMs: Long = 10_000L) {
            if (!_isProWhatsAppAutoSendEnabled.value || BankingAppPauseGuard.isPaused.value) {
                pendingWhatsAppSendUntilMs = 0L
                return
            }
            pendingWhatsAppSendUntilMs = System.currentTimeMillis() + ttlMs.coerceIn(1_000L, 20_000L)
        }

        /**
         * Optional Pro non-Play-Store opt-in Accessibility click on `"com.whatsapp:id/send"`
         * (and `"com.whatsapp.w4b:id/send"`). Strictly blocked whenever [BankingAppPauseGuard.isPaused]
         * is true or if the active window root is unavailable.
         */
        fun clickWhatsAppSendButtonIfArmed(): Boolean {
            if (BankingAppPauseGuard.isPaused.value) {
                pendingWhatsAppSendUntilMs = 0L
                return false
            }
            if (!_isProWhatsAppAutoSendEnabled.value) return false
            if (System.currentTimeMillis() > pendingWhatsAppSendUntilMs) {
                pendingWhatsAppSendUntilMs = 0L
                return false
            }
            val service = activeInstance ?: return false
            val root = runCatching { service.rootInActiveWindow }.getOrNull()
            if (root == null) {
                BankingAppPauseGuard.failClosed("null_root_on_whatsapp_send")
                return false
            }
            val activePkg = root.packageName?.toString()?.trim().orEmpty()
            if (!CallNotificationListener.isWhatsAppPackage(activePkg) ||
                BankingAppPauseGuard.onForegroundWindowChanged(activePkg, service.applicationContext, hasRootNode = true)
            ) {
                return false
            }
            val candidateViewIds = listOf(WHATSAPP_SEND_VIEW_ID, WHATSAPP_BUSINESS_SEND_VIEW_ID)
            for (viewId in candidateViewIds) {
                val nodes = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull().orEmpty()
                for (node in nodes) {
                    val target = service.findClickableSelfOrParent(node)
                    if (target != null && target.isEnabled && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        pendingWhatsAppSendUntilMs = 0L
                        return true
                    }
                }
            }
            return false
        }

        fun setSingleHeadphoneBypassEnabled(enabled: Boolean) {
            singleHeadphoneBypassEnabled = enabled
        }

        /**
         * Opens Quick Settings via Accessibility global action and clicks the System Wi-Fi Hotspot
         * tile so real SIM cellular internet is shared with connected companion devices.
         */
        fun requestQuickSettingsHotspotToggle(): Boolean {
            if (BankingAppPauseGuard.isPaused.value) return false
            val service = activeInstance ?: return false
            pendingQuickSettingsHotspotToggle = true
            return runCatching {
                service.performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            }.getOrDefault(false)
        }

        private val gestureLock = Any()
        private var activeDragStroke: GestureDescription.StrokeDescription? = null
        private var lastDragX: Float = 0f
        private var lastDragY: Float = 0f
        private var lastDragTimestampMs: Long = 0L
        private const val STALE_DRAG_STROKE_MS = 5_000L
        private const val BANKING_GUARD_LISTENER_ID = "accessibility_service_guard"
        const val WHATSAPP_SEND_VIEW_ID = "com.whatsapp:id/send"
        const val WHATSAPP_BUSINESS_SEND_VIEW_ID = "com.whatsapp.w4b:id/send"

        fun isProtectedSystemInstallerOrPermissionWindow(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            val lower = pkg.lowercase()
            return lower.contains("permissioncontroller") ||
                lower.contains("packageinstaller")
        }

        private fun resolvePhysicalDisplaySize(service: AccessibilityService): Pair<Float, Float> {
            val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val bounds = wm.currentWindowMetrics.bounds
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        return bounds.width().toFloat() to bounds.height().toFloat()
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val dm = DisplayMetrics().also { wm.defaultDisplay?.getRealMetrics(it) }
                    if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                        return dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
                    }
                }
            }
            val fallback = service.resources.displayMetrics
            return fallback.widthPixels.coerceAtLeast(1).toFloat() to fallback.heightPixels.coerceAtLeast(1).toFloat()
        }

        /**
         * Clicks a visible clickable accessibility node matching any label in [candidateLabels]
         * (used by remote notification / call action fallback).
         */
        fun clickButtonByLabel(candidateLabels: List<String>): Boolean {
            if (BankingAppPauseGuard.isPaused.value) return false
            val service = activeInstance ?: return false
            val root = runCatching { service.rootInActiveWindow }.getOrNull()
            if (root == null) {
                BankingAppPauseGuard.failClosed("null_root_on_click")
                return false
            }
            for (label in candidateLabels) {
                val matches = runCatching { root.findAccessibilityNodeInfosByText(label) }.getOrNull() ?: continue
                for (node in matches) {
                    val target = service.findClickableSelfOrParent(node)
                    if (target != null && target.isEnabled) {
                        if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    }
                }
            }
            return false
        }

        /**
         * Clicks incoming/active call Answer or Reject/End UI buttons in the active dialer window.
         */
        fun clickCallActionButton(isAnswer: Boolean): Boolean {
            val labels = if (isAnswer) {
                listOf("Answer", "Accept", "Pick up", "Swipe up to answer", "Accept call")
            } else {
                listOf("Decline", "Reject", "End call", "Hang up", "Dismiss", "End")
            }
            return clickButtonByLabel(labels)
        }

        /**
         * Executes a remote screen control JSON command (`tap`, `touch`, `swipe`, `scroll`, `key`, `text`).
         * Coordinates may be normalized `[0.0..1.0]` (preferred) or absolute pixels (`> 1.0`).
         * Strictly blocked whenever [BankingAppPauseGuard.isPaused] is active.
         */
        fun executeRemoteInputCommand(jsonString: String): Boolean {
            if (BankingAppPauseGuard.isPaused.value) return false
            val service = activeInstance ?: return false
            val root = runCatching { service.rootInActiveWindow }.getOrNull()
            val windowPkg = root?.packageName?.toString()?.trim().orEmpty().ifEmpty {
                runCatching {
                    service.windows.orEmpty()
                        .firstOrNull { it.isFocused || it.isActive }
                        ?.root?.packageName?.toString()?.trim().orEmpty()
                }.getOrDefault("")
            }
            if (windowPkg.isNotEmpty()) {
                if (isProtectedSystemInstallerOrPermissionWindow(windowPkg) ||
                    BankingAppPauseGuard.onForegroundWindowChanged(windowPkg, service.applicationContext, hasRootNode = true)
                ) {
                    return false
                }
            }
            val json = runCatching { JSONObject(jsonString) }.getOrNull() ?: return false
            val type = json.optString("type").lowercase().trim()
            val (screenW, screenH) = resolvePhysicalDisplaySize(service)

            fun resolveX(raw: Double): Float {
                val f = raw.toFloat()
                return (if (f in 0f..1f) f * screenW else f).coerceIn(1f, screenW - 1f)
            }

            fun resolveY(raw: Double): Float {
                val f = raw.toFloat()
                return (if (f in 0f..1f) f * screenH else f).coerceIn(1f, screenH - 1f)
            }

            return when (type) {
                "tap" -> {
                    val x = resolveX(json.optDouble("x", 0.5))
                    val y = resolveY(json.optDouble("y", 0.5))
                    val durationMs = json.optLong("durationMs", 45L).coerceIn(20L, 1200L)
                    val path = Path().apply { moveTo(x, y) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
                    service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
                }

                "touch" -> {
                    val action = json.optString("action", "up").lowercase()
                    val rawX = json.optDouble("x", 0.5).toFloat()
                    val rawY = json.optDouble("y", 0.5).toFloat()
                    val injector = streamTouchInjector
                    if (injector != null) {
                        injector.onStreamTouchEvent(action, rawX, rawY)
                        true
                    } else {
                        false
                    }
                }

                "swipe" -> {
                    val rawX1 = json.optDouble("x1", 0.5).toFloat()
                    val rawY1 = json.optDouble("y1", 0.6).toFloat()
                    val rawX2 = json.optDouble("x2", 0.5).toFloat()
                    val rawY2 = json.optDouble("y2", 0.3).toFloat()
                    val durationMs = json.optLong("durationMs", 240L).coerceIn(40L, 1500L)
                    val normX1 = if (rawX1 in 0f..1f) rawX1 else (rawX1 / screenW).coerceIn(0f, 1f)
                    val normY1 = if (rawY1 in 0f..1f) rawY1 else (rawY1 / screenH).coerceIn(0f, 1f)
                    val normX2 = if (rawX2 in 0f..1f) rawX2 else (rawX2 / screenW).coerceIn(0f, 1f)
                    val normY2 = if (rawY2 in 0f..1f) rawY2 else (rawY2 / screenH).coerceIn(0f, 1f)
                    val bezelAction = TouchEdgeGesture.classifyNormalizedEdgeSwipe(
                        startX = normX1,
                        startY = normY1,
                        endX = normX2,
                        endY = normY2,
                        durationMs = durationMs
                    )
                    if (bezelAction != null) {
                        service.performGlobalAction(bezelAction.globalActionId)
                    } else {
                        val x1 = resolveX(rawX1.toDouble())
                        val y1 = resolveY(rawY1.toDouble())
                        val x2 = resolveX(rawX2.toDouble())
                        val y2 = resolveY(rawY2.toDouble())
                        val path = Path().apply {
                            moveTo(x1, y1)
                            lineTo(x2, y2)
                        }
                        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
                        service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
                    }
                }

                "scroll" -> {
                    val cx = resolveX(json.optDouble("x", 0.5))
                    val cy = resolveY(json.optDouble("y", 0.5))
                    val dx = json.optDouble("dx", 0.0).toFloat()
                    val dy = json.optDouble("dy", -120.0).toFloat()
                    val endX = (cx + dx.coerceIn(-screenW * 0.45f, screenW * 0.45f)).coerceIn(2f, screenW - 2f)
                    val endY = (cy + dy.coerceIn(-screenH * 0.45f, screenH * 0.45f)).coerceIn(2f, screenH - 2f)
                    val path = Path().apply {
                        moveTo(cx, cy)
                        lineTo(endX, endY)
                    }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 150L)
                    service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
                }

                "key" -> {
                    when (json.optString("key").lowercase().trim()) {
                        "back" -> service.performGlobalAction(GLOBAL_ACTION_BACK)
                        "home" -> service.performGlobalAction(GLOBAL_ACTION_HOME)
                        "recents" -> service.performGlobalAction(GLOBAL_ACTION_RECENTS)
                        "notifications" -> service.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                        "quick_settings" -> service.performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
                        "power" -> service.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                        "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            service.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                        } else false
                        "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            service.performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                        } else false
                        "volume_up" -> adjustRemoteVolume(service, AudioManager.ADJUST_RAISE)
                        "volume_down" -> adjustRemoteVolume(service, AudioManager.ADJUST_LOWER)
                        "backspace" -> injectDeleteText(service)
                        "enter" -> injectRemoteText(service, "\n")
                        else -> false
                    }
                }

                "text" -> {
                    val value = json.optString("value", json.optString("text", ""))
                    if (value.isEmpty()) false else injectRemoteText(service, value)
                }

                "cursor_wake" -> {
                    streamTouchInjector?.onCursorWake()
                        ?: hostCursorController?.wakeCursor()
                        ?: false
                }

                "cursor_hide" -> {
                    streamTouchInjector?.onCursorHide()
                        ?: hostCursorController?.hideCursorNow()
                        ?: false
                }

                "cursor_move" -> {
                    if (json.has("dxDp") || json.has("dyDp")) {
                        val dxDp = json.optDouble("dxDp", 0.0).toFloat()
                        val dyDp = json.optDouble("dyDp", 0.0).toFloat()
                        streamTouchInjector?.onCursorMoveDp(dxDp, dyDp)
                            ?: hostCursorController?.moveCursorByDp(dxDp, dyDp)
                            ?: false
                    } else {
                        val dx = json.optDouble("dx", 0.0).toFloat()
                        val dy = json.optDouble("dy", 0.0).toFloat()
                        streamTouchInjector?.onCursorMove(dx, dy)
                            ?: hostCursorController?.moveCursorBy(dx, dy)
                            ?: false
                    }
                }

                "cursor_click" -> {
                    val button = json.optString("button", "left").lowercase().trim()
                    streamTouchInjector?.onCursorClick(button)
                        ?: hostCursorController?.dispatchCursorClick(button)
                        ?: false
                }

                "cursor_drag" -> {
                    val action = json.optString("action", json.optString("phase", "move")).lowercase().trim()
                    if (json.has("dxDp") || json.has("dyDp")) {
                        val dxDp = json.optDouble("dxDp", 0.0).toFloat()
                        val dyDp = json.optDouble("dyDp", 0.0).toFloat()
                        streamTouchInjector?.onCursorDragDp(action, dxDp, dyDp)
                            ?: hostCursorController?.dispatchCursorDragDp(action, dxDp, dyDp)
                            ?: false
                    } else {
                        val dx = json.optDouble("dx", 0.0).toFloat()
                        val dy = json.optDouble("dy", 0.0).toFloat()
                        streamTouchInjector?.onCursorDrag(action, dx, dy)
                            ?: hostCursorController?.dispatchCursorDrag(action, dx, dy)
                            ?: false
                    }
                }

                "trackpad_scroll" -> {
                    val action = json.optString("action", json.optString("phase", "move")).lowercase().trim()
                    if (json.has("dxDp") || json.has("dyDp")) {
                        val dxDp = json.optDouble("dxDp", 0.0).toFloat()
                        val dyDp = json.optDouble("dyDp", 0.0).toFloat()
                        streamTouchInjector?.onTrackpadScrollDp(action, dxDp, dyDp)
                            ?: hostCursorController?.dispatchTrackpadScrollDp(action, dxDp, dyDp)
                            ?: false
                    } else {
                        val dx = json.optDouble("dx", 0.0).toFloat()
                        val dy = json.optDouble("dy", 0.0).toFloat()
                        streamTouchInjector?.onTrackpadScroll(action, dx, dy)
                            ?: hostCursorController?.dispatchTrackpadScroll(action, dx, dy)
                            ?: false
                    }
                }

                "trackpad_fling" -> {
                    val flingDxDp = json.optDouble("dxDp", 0.0).toFloat()
                    val flingDyDp = json.optDouble("dyDp", 0.0).toFloat()
                    streamTouchInjector?.onTrackpadFlingDp(flingDxDp, flingDyDp)
                        ?: hostCursorController?.dispatchTrackpadFlingDp(flingDxDp, flingDyDp)
                        ?: false
                }

                "pinch", "two_finger_pinch" -> {
                    val action = json.optString("action", json.optString("phase", "move")).lowercase().trim()
                    val scale = json.optDouble("scale", json.optDouble("scaleFactor", 1.0)).toFloat()
                    streamTouchInjector?.onTwoFingerPinch(action, scale)
                        ?: hostCursorController?.dispatchTwoFingerPinch(action, scale)
                        ?: false
                }

                "three_finger" -> {
                    val direction = json.optString("direction", "").lowercase().trim()
                    streamTouchInjector?.onThreeFingerAction(direction)
                        ?: hostCursorController?.dispatchThreeFingerAction(direction)
                        ?: false
                }

                else -> false
            }
        }

        private fun adjustRemoteVolume(service: AccessibilityService, direction: Int): Boolean {
            return runCatching {
                val am = service.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
                am.adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
                true
            }.getOrDefault(false)
        }

        private fun injectRemoteText(service: AccessibilityService, text: String): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val committed = runCatching {
                    val ic = service.inputMethod?.currentInputConnection
                    if (ic != null) {
                        ic.commitText(text, 1, null)
                        true
                    } else false
                }.getOrDefault(false)
                if (committed) return true
            }
            val root = runCatching { service.rootInActiveWindow }.getOrNull() ?: return false
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditableNode(root) ?: return false
            val existing = focused.text?.toString().orEmpty()
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text)
            }
            return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        private fun injectDeleteText(service: AccessibilityService): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val deleted = runCatching {
                    val ic = service.inputMethod?.currentInputConnection
                    if (ic != null) {
                        ic.deleteSurroundingText(1, 0)
                        true
                    } else false
                }.getOrDefault(false)
                if (deleted) return true
            }
            val root = runCatching { service.rootInActiveWindow }.getOrNull() ?: return false
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditableNode(root) ?: return false
            val existing = focused.text?.toString().orEmpty()
            if (existing.isEmpty()) return false
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing.dropLast(1))
            }
            return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        private fun findFirstEditableNode(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
            if (node == null || depth > 10) return null
            if (node.isEditable) return node
            for (i in 0 until node.childCount) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                val found = findFirstEditableNode(child, depth + 1)
                if (found != null) return found
            }
            return null
        }

        private val PHONE_REGEX = Regex("""\+?[0-9][0-9\s\-()]{6,16}[0-9]""")

        private val SPAM_KEYWORDS = listOf(
            "spam",
            "scam",
            "fraud",
            "telemarketer",
            "robocall",
            "harassment",
            "likely spam",
            "high risk",
            "spammer"
        )

        private val POSITIVE_BUTTON_LABELS = listOf(
            "Start now",
            "Allow",
            "Pair",
            "Connect"
        )

        private val HOTSPOT_QS_TILE_LABELS = listOf(
            "Hotspot",
            "Wi-Fi hotspot",
            "Mobile Hotspot",
            "Personal Hotspot"
        )

        /**
         * Parses a list of text strings scraped from Truecaller's floating overlay window
         * into a [TruecallerHarvestEvent], filtering out generic Android/Truecaller button labels
         * (`"Answer"`, `"Reject"`, `"Mute"`, `"Speaker"`, `"Truecaller"`, `"Incoming call"`, etc.).
         */
        fun parseTruecallerTexts(rawTexts: List<String>): TruecallerHarvestEvent? {
            val cleaned = rawTexts
                .flatMap { it.lines() }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()

            if (cleaned.isEmpty()) return null

            val joinedLower = cleaned.joinToString(" | ").lowercase()
            val isSpam = SPAM_KEYWORDS.any { joinedLower.contains(it) }

            val phone = cleaned.firstNotNullOfOrNull { line ->
                PHONE_REGEX.find(line)?.value?.filter { ch -> ch.isDigit() || ch == '+' }
            }

            val callerName = cleaned.firstNotNullOfOrNull { line ->
                val stripped = PHONE_REGEX.replace(line, "").trim(' ', '-', '•', '|', ':')
                val candidate = stripped.ifBlank { line.trim() }
                if (!CallNotificationListener.isGenericNoiseLabel(candidate) && candidate.length in 2..60) {
                    candidate
                } else {
                    null
                }
            } ?: return null

            return TruecallerHarvestEvent(
                phoneNumber = phone,
                callerName = callerName,
                isSpam = isSpam,
                source = "AutoBypassAccessibilityService"
            )
        }
    }
}
