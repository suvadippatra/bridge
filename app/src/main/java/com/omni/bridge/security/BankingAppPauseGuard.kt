package com.omni.bridge.security

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Snapshot of an interactive window inspected by [com.omni.bridge.AutoBypassAccessibilityService]
 * for 4-pillar fail-closed Banking & UPI protection.
 */
data class WindowInspectionInput(
    val packageName: String = "",
    val windowType: Int = AccessibilityWindowInfo.TYPE_APPLICATION,
    val isFocused: Boolean = false,
    val isActive: Boolean = false,
    val hasRootNode: Boolean = true,
    val isSecureWindow: Boolean = false,
    val eventClassName: String? = null,
    val urlBarTexts: List<String> = emptyList(),
    val sdkClassNames: List<String> = emptyList(),
    val nodeTexts: List<String> = emptyList()
)

/**
 * Bridge 4-Pillar Fail-Closed Banking & UPI Protection guard.
 *
 * Pillars enforced when a sensitive banking/payment/UPI/protected window is active:
 * 1. Block Accessibility scraping, clicks, and remote touch/key/text injection.
 * 2. Signal screen & audio capture blanking via [projectionPauseListeners] and [isPaused].
 * 3. Signal floating overlay hiding via [overlayVisibilityListeners] and [shouldHideOverlays].
 * 4. Fail closed immediately on `FLAG_SECURE`, null `rootInActiveWindow` on a protected window,
 *    window inspection errors, or persistent (> 250 ms) empty foreground package.
 */
object BankingAppPauseGuard {

    const val STATUS_PILL_TEXT = "Bridge capture paused while Banking/UPI app is open"
    internal const val NON_BANKING_CACHE_TTL_MS = 30_000L
    internal const val EMPTY_PACKAGE_DEBOUNCE_MS = 250L

    val BROWSER_URL_BAR_IDS: Set<String> = setOf(
        "url_bar",
        "location_bar",
        "mozac_browser_toolbar_url_view",
        "search_box_text",
        "addressbaredit"
    )

    private val KNOWN_BANKING_UPI_PACKAGES: Set<String> = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay (India/Global)
        "com.phonepe.app",                        // PhonePe
        "net.one97.paytm",                        // Paytm
        "in.org.npci.upiapp",                     // BHIM UPI
        "com.sbi.lotusintouch",                   // YONO SBI
        "com.sbi.SBIFreedomPlus",                 // YONO Lite SBI
        "com.snapwork.hdfc",                      // HDFC Bank MobileBanking
        "com.hdfc.payzapp",                       // PayZapp
        "com.csam.icici.bank.imobile",            // ICICI iMobile Pay
        "com.axis.mobile",                        // Axis Mobile
        "com.upi.axispay",                        // Axis Pay
        "com.msf.kbank.mobile",                   // Kotak Mobile Banking
        "com.dreamplug.androidapp",               // CRED
        "com.freecharge.android",                 // Freecharge
        "com.mobikwik_new",                       // MobiKwik
        "com.bajajfinserv.app",                   // Bajaj Finserv UPI
        "com.bankofbaroda.mconnect",              // bob World
        "com.pnb.one",                            // PNB ONE
        "com.canarabank.mobility",                // Canara ai1
        "com.unionbank.ecommerce.mobile.android", // Vyom Union Bank
        "com.idfcfirstbank.optimus",              // IDFC FIRST Bank
        "com.indusind.indusmobile",               // IndusMobile
        "com.rblbank.mobank",                     // RBL MoBank
        "com.yesbank",                            // YES Mobile
        "com.federalbank.fedmobile",              // FedMobile
        "com.dbs.in.digibank",                    // digibank by DBS
        "com.scb.retail.in",                      // SC Mobile India
        "com.hsbc.hsbcindia",                     // HSBC India
        "com.airtel.money",                       // Airtel Payments Bank
        "com.jio.paymentsbank",                   // Jio Payments Bank
        "com.paypal.android.p2pmobile",           // PayPal
        "com.venmo",                              // Venmo
        "com.squareup.cash",                      // Cash App
        "com.revolut.revolut"                     // Revolut
    )

    private val FINANCIAL_PACKAGE_TOKENS = listOf(
        "netbanking", "mobilebank", "mobank", "upiapp", "paytm", "phonepe",
        "paisa", "yono", "imobile", "bhim", "lotusintouch", "digibank",
        "paymentsbank", "banking"
    )

    private val PAYMENT_URI_SCHEMES = listOf(
        "upi://pay",
        "tez://",
        "phonepe://",
        "paytmmp://",
        "bhim://",
        "credpay://"
    )

    private val PAYMENT_INTENT_QUERY_URIS = listOf(
        "upi://pay",
        "tez://pay",
        "phonepe://pay",
        "paytmmp://pay",
        "bhim://pay",
        "credpay://pay"
    )

    private val SENSITIVE_URL_AND_PATH_TOKENS = listOf(
        "netbanking",
        "ibanking",
        "razorpay",
        "payu",
        "cashfree",
        "billdesk",
        "ccavenue",
        "stripe.com",
        "paypal.com",
        "onlinesbi",
        "hdfcbank",
        "icicibank",
        "axisbank",
        "kotak",
        "/upi",
        "/checkout",
        "/pay"
    )

    private val SENSITIVE_SDK_CLASS_TOKENS = listOf(
        "org.npci.",
        "npci.upi",
        "pinactivitycomponent",
        "com.razorpay.",
        "com.payu.",
        "com.cashfree.",
        "com.billdesk.",
        "com.ccavenue.",
        "com.stripe.",
        "com.paypal.",
        "com.phonepe.intent",
        "com.paytm.pgsdk",
        "upipin"
    )

    // Non-ambiguous fallback tokens for well-known IMEs when InputMethodManager is unavailable;
    // deliberately excludes "ime" so packages like "time" or "prime" are never matched.
    private val KNOWN_IME_PACKAGES = setOf(
        "com.google.android.inputmethod.latin",
        "com.samsung.android.honeyboard",
        "com.touchtype.swiftkey",
        "com.swiftkey.swiftkeyconfigurator",
        "com.android.inputmethod.latin"
    )

    private val NON_AMBIGUOUS_IME_TOKENS = listOf(
        "inputmethod",
        "keyboard",
        "gboard",
        "swiftkey"
    )

    private val dynamicPaymentPackages = CopyOnWriteArraySet<String>()
    private val nonBankingCache = ConcurrentHashMap<String, Long>()

    @Volatile
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    private var emptyPackageSinceMs: Long = 0L

    private val _isEnabled = MutableStateFlow(true)
    val isEnabled: StateFlow<Boolean> = _isEnabled.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _shouldHideOverlays = MutableStateFlow(false)
    val shouldHideOverlays: StateFlow<Boolean> = _shouldHideOverlays.asStateFlow()

    private val _activeBankingPackage = MutableStateFlow<String?>(null)
    val activeBankingPackage: StateFlow<String?> = _activeBankingPackage.asStateFlow()

    private val _activeBankingAppLabel = MutableStateFlow<String?>(null)
    val activeBankingAppLabel: StateFlow<String?> = _activeBankingAppLabel.asStateFlow()

    private const val DEFAULT_LISTENER_ID = "default_projection_handler"
    private val projectionPauseListeners = ConcurrentHashMap<String, (Boolean) -> Unit>()
    private val overlayVisibilityListeners = ConcurrentHashMap<String, (Boolean) -> Unit>()

    fun setEnabled(enabled: Boolean) {
        _isEnabled.value = enabled
        if (!enabled && _isPaused.value) {
            emptyPackageSinceMs = 0L
            setPausedInternal(paused = false, pkg = null, label = null)
        }
    }

    fun registerProjectionPauseHandler(handler: ((Boolean) -> Unit)?) {
        if (handler == null) {
            projectionPauseListeners.remove(DEFAULT_LISTENER_ID)
        } else {
            addProjectionPauseListener(DEFAULT_LISTENER_ID, handler)
        }
    }

    fun addProjectionPauseListener(listenerId: String, handler: (Boolean) -> Unit) {
        projectionPauseListeners[listenerId] = handler
        if (_isPaused.value) {
            runCatching { handler(true) }
        }
    }

    fun removeProjectionPauseListener(listenerId: String) {
        projectionPauseListeners.remove(listenerId)
    }

    fun addOverlayVisibilityListener(listenerId: String, handler: (Boolean) -> Unit) {
        overlayVisibilityListeners[listenerId] = handler
        if (_shouldHideOverlays.value) {
            runCatching { handler(true) }
        }
    }

    fun removeOverlayVisibilityListener(listenerId: String) {
        overlayVisibilityListeners.remove(listenerId)
    }

    /**
     * Queries Android's PackageManager for all installed apps capable of handling payment deep-link
     * intents (`upi://pay`, `tez://`, `phonepe://`, `paytmmp://`, `bhim://`, `credpay://`)
     * so any newly installed UPI/payment app is automatically protected.
     */
    fun refreshInstalledPaymentPackages(context: Context) {
        val pm = context.packageManager ?: return
        for (uriString in PAYMENT_INTENT_QUERY_URIS) {
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriString))
                val handlers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0)
                }
                handlers.forEach { info ->
                    val pkg = info.activityInfo?.packageName?.trim().orEmpty()
                    if (pkg.isNotEmpty()) {
                        dynamicPaymentPackages.add(pkg)
                        nonBankingCache.remove(pkg)
                    }
                }
            }
        }
    }

    fun registerDynamicPaymentPackage(packageName: String) {
        val clean = packageName.trim()
        if (clean.isNotEmpty()) {
            dynamicPaymentPackages.add(clean)
            nonBankingCache.remove(clean)
        }
    }

    fun isSensitiveBankingPackage(packageName: String, context: Context? = null): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        if (pkg in KNOWN_BANKING_UPI_PACKAGES || pkg in dynamicPaymentPackages) return true

        val now = clockMs()
        val cachedAt = nonBankingCache[pkg]
        if (cachedAt != null) {
            if (now - cachedAt in 0L..NON_BANKING_CACHE_TTL_MS) {
                return false
            }
            nonBankingCache.remove(pkg)
        }

        val lower = pkg.lowercase()
        if (FINANCIAL_PACKAGE_TOKENS.any { lower.contains(it) }) {
            dynamicPaymentPackages.add(pkg)
            return true
        }

        if (context != null) {
            val matchedByManifest = runCatching {
                val pm = context.packageManager
                val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkg, 0)
                }
                val label = pm.getApplicationLabel(appInfo)?.toString()?.lowercase().orEmpty()
                val labelMatchesFinance = label.contains("upi") ||
                    label.contains("netbanking") ||
                    label.contains("mobile banking") ||
                    label.contains("paytm") ||
                    label.contains("phonepe") ||
                    label.contains("google pay") ||
                    label.contains("bhim")

                val handlesPaymentUri = PAYMENT_INTENT_QUERY_URIS.any { uriString ->
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriString)).setPackage(pkg)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L)).isNotEmpty()
                        } else {
                            @Suppress("DEPRECATION")
                            pm.queryIntentActivities(intent, 0).isNotEmpty()
                        }
                    }.getOrDefault(false)
                }

                labelMatchesFinance || handlesPaymentUri
            }.getOrDefault(false)

            if (matchedByManifest) {
                dynamicPaymentPackages.add(pkg)
                nonBankingCache.remove(pkg)
                return true
            }
        }

        nonBankingCache[pkg] = now
        return false
    }

    fun containsSensitiveUrlOrPaymentToken(texts: Iterable<String>): Boolean {
        return texts.any { raw ->
            val lower = raw.lowercase()
            SENSITIVE_URL_AND_PATH_TOKENS.any { lower.contains(it) } ||
                PAYMENT_URI_SCHEMES.any { lower.contains(it) }
        }
    }

    fun containsSensitiveSdkClass(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        val lower = className.lowercase()
        return SENSITIVE_SDK_CLASS_TOKENS.any { lower.contains(it) }
    }

    fun isBrowserUrlBarViewId(viewIdResourceName: String?): Boolean {
        if (viewIdResourceName.isNullOrBlank()) return false
        val shortId = viewIdResourceName.substringAfterLast('/').substringAfterLast(":id/").lowercase()
        return shortId in BROWSER_URL_BAR_IDS
    }

    /**
     * Immediately engages fail-closed pause across all 4 pillars.
     */
    fun failClosed(reason: String, pkg: String? = null): Boolean {
        if (!_isEnabled.value) return false
        val targetPkg = pkg?.trim()?.takeIf { it.isNotEmpty() } ?: _activeBankingPackage.value
        val label = _activeBankingAppLabel.value ?: targetPkg?.substringAfterLast('.') ?: "Protected Window"
        setPausedInternal(paused = true, pkg = targetPkg, label = label)
        return true
    }

    /**
     * Evaluates all interactive windows reported by [com.omni.bridge.AutoBypassAccessibilityService].
     * Returns `true` when capture, scraping, overlays, and remote input must be paused.
     */
    fun onInteractiveWindowsChanged(
        windows: List<WindowInspectionInput>,
        activePackage: String = "",
        context: Context? = null
    ): Boolean {
        if (!_isEnabled.value) {
            emptyPackageSinceMs = 0L
            if (_isPaused.value) {
                setPausedInternal(paused = false, pkg = null, label = null)
            }
            return false
        }

        val now = clockMs()

        // Pillar 4: Immediate fail-closed if any window has FLAG_SECURE or a focused/active window has null root
        val secureOrNullRootWindow = windows.firstOrNull { win ->
            win.isSecureWindow || ((win.isFocused || win.isActive) && !win.hasRootNode)
        }
        if (secureOrNullRootWindow != null) {
            emptyPackageSinceMs = 0L
            val pkg = secureOrNullRootWindow.packageName.trim().ifEmpty { activePackage.trim() }
            val label = if (pkg.isNotEmpty()) resolveAppLabel(context, pkg) else "Protected Window"
            if (!_isPaused.value || (pkg.isNotEmpty() && _activeBankingPackage.value != pkg)) {
                setPausedInternal(paused = true, pkg = pkg.ifEmpty { _activeBankingPackage.value }, label = label)
            }
            return true
        }

        // Check every interactive window for banking package, sensitive browser URL bar, or payment SDK/URI
        for (win in windows) {
            val winPkg = win.packageName.trim()
            val isBankingPkg = winPkg.isNotEmpty() && isSensitiveBankingPackage(winPkg, context)
            val isSensitiveUrl = containsSensitiveUrlOrPaymentToken(win.urlBarTexts)
            val isSensitiveSdk = containsSensitiveSdkClass(win.eventClassName) ||
                win.sdkClassNames.any { containsSensitiveSdkClass(it) }
            val isSensitiveUriInNodes = win.nodeTexts.any { text ->
                val lower = text.lowercase()
                PAYMENT_URI_SCHEMES.any { lower.contains(it) }
            }
            if (isBankingPkg || isSensitiveUrl || isSensitiveSdk || isSensitiveUriInNodes) {
                emptyPackageSinceMs = 0L
                val pkg = winPkg.ifEmpty { activePackage.trim() }
                val label = when {
                    isSensitiveUrl -> "Protected Payment Page"
                    isSensitiveSdk -> "Protected Payment SDK"
                    pkg.isNotEmpty() -> resolveAppLabel(context, pkg)
                    else -> "Protected Window"
                }
                if (!_isPaused.value || _activeBankingPackage.value != pkg || _activeBankingAppLabel.value != label) {
                    setPausedInternal(paused = true, pkg = pkg.ifEmpty { null }, label = label)
                }
                return true
            }
        }

        val resolvedActivePkg = activePackage.trim().ifEmpty {
            windows.firstOrNull { it.isFocused || it.isActive }?.packageName?.trim().orEmpty()
        }

        if (resolvedActivePkg.isEmpty()) {
            if (emptyPackageSinceMs == 0L) {
                emptyPackageSinceMs = now
            }
            if (now - emptyPackageSinceMs >= EMPTY_PACKAGE_DEBOUNCE_MS) {
                return failClosed("empty_active_package_debounced")
            }
            return _isPaused.value
        }

        emptyPackageSinceMs = 0L

        // Keep guard paused while user types a PIN on an on-screen IME inside a banking app.
        val isImeWindow = windows.any {
            (it.isFocused || it.isActive || it.packageName == resolvedActivePkg) &&
                it.windowType == AccessibilityWindowInfo.TYPE_INPUT_METHOD
        }
        if (_isPaused.value && (isImeWindow || isTransientKeyboardOrSystemOverlay(resolvedActivePkg, context))) {
            return true
        }

        if (_isPaused.value) {
            setPausedInternal(paused = false, pkg = null, label = null)
        }
        return false
    }

    /**
     * Called by [com.omni.bridge.AutoBypassAccessibilityService] or unit tests on foreground
     * window changes. Returns `true` when window inspection & MediaProjection capture must be paused.
     */
    fun onForegroundWindowChanged(
        packageName: String,
        context: Context? = null,
        hasRootNode: Boolean? = null,
        isSecureWindow: Boolean = false,
        eventClassName: String? = null,
        urlBarTexts: List<String> = emptyList()
    ): Boolean {
        if (!_isEnabled.value) {
            emptyPackageSinceMs = 0L
            if (_isPaused.value) {
                setPausedInternal(paused = false, pkg = null, label = null)
            }
            return false
        }

        val pkg = packageName.trim()
        if (isSecureWindow || hasRootNode == false) {
            emptyPackageSinceMs = 0L
            val label = if (pkg.isNotEmpty()) resolveAppLabel(context, pkg) else "Protected Window"
            setPausedInternal(paused = true, pkg = pkg.ifEmpty { _activeBankingPackage.value }, label = label)
            return true
        }

        val now = clockMs()
        if (pkg.isEmpty()) {
            if (emptyPackageSinceMs == 0L) {
                emptyPackageSinceMs = now
            }
            if (now - emptyPackageSinceMs >= EMPTY_PACKAGE_DEBOUNCE_MS) {
                return failClosed("empty_active_package_debounced")
            }
            return _isPaused.value
        }

        emptyPackageSinceMs = 0L

        // Keep guard paused while user types a PIN on an on-screen keyboard inside a banking app.
        if (_isPaused.value && isTransientKeyboardOrSystemOverlay(pkg, context)) {
            return true
        }

        val sensitiveUrl = containsSensitiveUrlOrPaymentToken(urlBarTexts)
        val sensitiveSdk = containsSensitiveSdkClass(eventClassName)
        if (isSensitiveBankingPackage(pkg, context) || sensitiveUrl || sensitiveSdk) {
            val label = when {
                sensitiveUrl -> "Protected Payment Page"
                sensitiveSdk -> "Protected Payment SDK"
                else -> resolveAppLabel(context, pkg)
            }
            if (!_isPaused.value || _activeBankingPackage.value != pkg || _activeBankingAppLabel.value != label) {
                setPausedInternal(paused = true, pkg = pkg, label = label)
            }
            return true
        }

        if (_isPaused.value) {
            setPausedInternal(paused = false, pkg = null, label = null)
        }
        return false
    }

    fun reset() {
        _isEnabled.value = true
        clockMs = { System.currentTimeMillis() }
        emptyPackageSinceMs = 0L
        dynamicPaymentPackages.clear()
        nonBankingCache.clear()
        setPausedInternal(paused = false, pkg = null, label = null)
    }

    private fun setPausedInternal(paused: Boolean, pkg: String?, label: String?) {
        val changed = _isPaused.value != paused
        _isPaused.value = paused
        _shouldHideOverlays.value = paused
        _activeBankingPackage.value = pkg
        _activeBankingAppLabel.value = label
        if (changed) {
            projectionPauseListeners.values.forEach { listener ->
                runCatching { listener.invoke(paused) }
            }
            overlayVisibilityListeners.values.forEach { listener ->
                runCatching { listener.invoke(paused) }
            }
        }
    }

    private fun isTransientKeyboardOrSystemOverlay(pkg: String, context: Context? = null): Boolean {
        val lower = pkg.lowercase()
        if (lower == "android") return true
        if (context != null) {
            val imm = runCatching {
                context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            }.getOrNull()
            val enabledImes = runCatching { imm?.enabledInputMethodList }.getOrNull()
            if (!enabledImes.isNullOrEmpty() && enabledImes.any { it.packageName.equals(pkg, ignoreCase = true) }) {
                return true
            }
        }
        return pkg in KNOWN_IME_PACKAGES || NON_AMBIGUOUS_IME_TOKENS.any { lower.contains(it) }
    }

    private fun resolveAppLabel(context: Context?, pkg: String): String {
        if (context == null) return pkg.substringAfterLast('.')
        return runCatching {
            val pm = context.packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
            pm.getApplicationLabel(appInfo)?.toString()?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: pkg.substringAfterLast('.')
    }
}
