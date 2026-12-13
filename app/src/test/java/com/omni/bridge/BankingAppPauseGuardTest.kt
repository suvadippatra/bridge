package com.omni.bridge

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.security.BankingAppPauseGuard
import com.omni.bridge.security.WindowInspectionInput
import com.omni.bridge.ui.onboarding.PermissionRequirementChecker
import com.omni.bridge.ui.onboarding.PreConnectScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BankingAppPauseGuardTest {

    @Before
    fun setUp() {
        BankingAppPauseGuard.reset()
    }

    @Test
    fun `detects curated banking and UPI apps, pauses projection and overlays, and keeps paused during IME input`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val projectionPauseEvents = mutableListOf<Boolean>()
        val overlayHideEvents = mutableListOf<Boolean>()
        BankingAppPauseGuard.registerProjectionPauseHandler { paused ->
            projectionPauseEvents.add(paused)
        }
        BankingAppPauseGuard.addOverlayVisibilityListener("test_overlay") { hidden ->
            overlayHideEvents.add(hidden)
        }

        val bankingPackages = listOf(
            "com.google.android.apps.nbu.paisa.user",
            "com.phonepe.app",
            "net.one97.paytm",
            "in.org.npci.upiapp",
            "com.sbi.lotusintouch",
            "com.snapwork.hdfc"
        )
        bankingPackages.forEach { pkg ->
            assertTrue("Expected $pkg to be detected", BankingAppPauseGuard.isSensitiveBankingPackage(pkg, ctx))
        }
        assertFalse(BankingAppPauseGuard.isSensitiveBankingPackage("com.android.chrome", ctx))

        // Enter PhonePe -> paused & projection + overlay handlers receive true
        assertTrue(BankingAppPauseGuard.onForegroundWindowChanged("com.phonepe.app", ctx))
        assertTrue(BankingAppPauseGuard.isPaused.value)
        assertTrue(BankingAppPauseGuard.shouldHideOverlays.value)
        assertEquals("com.phonepe.app", BankingAppPauseGuard.activeBankingPackage.value)
        assertEquals(listOf(true), projectionPauseEvents)
        assertEquals(listOf(true), overlayHideEvents)

        // Opening Gboard IME (TYPE_INPUT_METHOD) while typing UPI PIN keeps guard paused
        assertTrue(
            BankingAppPauseGuard.onInteractiveWindowsChanged(
                windows = listOf(
                    WindowInspectionInput(
                        packageName = "com.google.android.inputmethod.latin",
                        windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD,
                        isFocused = true,
                        isActive = true,
                        hasRootNode = true
                    )
                ),
                activePackage = "com.google.android.inputmethod.latin",
                context = ctx
            )
        )
        assertTrue(BankingAppPauseGuard.isPaused.value)

        // Switching to a regular app resumes capture
        assertFalse(BankingAppPauseGuard.onForegroundWindowChanged("com.android.chrome", ctx))
        assertFalse(BankingAppPauseGuard.isPaused.value)
        assertFalse(BankingAppPauseGuard.shouldHideOverlays.value)
        assertEquals(listOf(true, false), projectionPauseEvents)

        // Disabling guard while banking app is open immediately unpauses
        assertTrue(BankingAppPauseGuard.onForegroundWindowChanged("net.one97.paytm", ctx))
        assertTrue(BankingAppPauseGuard.isPaused.value)
        BankingAppPauseGuard.setEnabled(false)
        assertFalse(BankingAppPauseGuard.isPaused.value)
        assertFalse(BankingAppPauseGuard.onForegroundWindowChanged("com.snapwork.hdfc", ctx))

        BankingAppPauseGuard.removeOverlayVisibilityListener("test_overlay")
        BankingAppPauseGuard.registerProjectionPauseHandler(null)
    }

    @Test
    fun `chrome and whatsapp are not blindly skipped when handling payment intents or finance category`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowPm = Shadows.shadowOf(app.packageManager)

        // Register WhatsApp with a finance/UPI label (no longer blindly exempted)
        val waAppInfo = ApplicationInfo().apply {
            packageName = "com.whatsapp"
            nonLocalizedLabel = "WhatsApp UPI"
        }
        val waPkgInfo = PackageInfo().apply {
            packageName = "com.whatsapp"
            applicationInfo = waAppInfo
        }
        shadowPm.installPackage(waPkgInfo)
        assertTrue(BankingAppPauseGuard.isSensitiveBankingPackage("com.whatsapp", app))

        // Register Chrome as a upi://pay handler -> refreshInstalledPaymentPackages picks it up
        val chromeAppInfo = ApplicationInfo().apply {
            packageName = "com.android.chrome"
        }
        val chromeActivity = ActivityInfo().apply {
            packageName = "com.android.chrome"
            name = "com.android.chrome.PaymentActivity"
            applicationInfo = chromeAppInfo
            exported = true
        }
        val chromePkgInfo = PackageInfo().apply {
            packageName = "com.android.chrome"
            applicationInfo = chromeAppInfo
            activities = arrayOf(chromeActivity)
        }
        shadowPm.installPackage(chromePkgInfo)
        shadowPm.addResolveInfoForIntent(
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("upi://pay")),
            android.content.pm.ResolveInfo().apply {
                activityInfo = chromeActivity
            }
        )
        BankingAppPauseGuard.refreshInstalledPaymentPackages(app)
        assertTrue(BankingAppPauseGuard.isSensitiveBankingPackage("com.android.chrome", app))
    }

    @Test
    fun `browser url bar payment hit and NPCI SDK class trigger pause`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()

        // Chrome URL bar with Razorpay checkout
        assertTrue(
            BankingAppPauseGuard.onInteractiveWindowsChanged(
                windows = listOf(
                    WindowInspectionInput(
                        packageName = "com.android.chrome",
                        isFocused = true,
                        isActive = true,
                        hasRootNode = true,
                        urlBarTexts = listOf("https://api.razorpay.com/v1/checkout/embedded")
                    )
                ),
                activePackage = "com.android.chrome",
                context = ctx
            )
        )
        assertTrue(BankingAppPauseGuard.isPaused.value)

        // Switching to benign page unpauses
        assertFalse(
            BankingAppPauseGuard.onInteractiveWindowsChanged(
                windows = listOf(
                    WindowInspectionInput(
                        packageName = "com.android.chrome",
                        isFocused = true,
                        isActive = true,
                        hasRootNode = true,
                        urlBarTexts = listOf("https://developer.android.com/guide")
                    )
                ),
                activePackage = "com.android.chrome",
                context = ctx
            )
        )
        assertFalse(BankingAppPauseGuard.isPaused.value)

        // NPCI UPI PIN SDK class triggers pause even inside a non-banking host package
        assertTrue(
            BankingAppPauseGuard.onInteractiveWindowsChanged(
                windows = listOf(
                    WindowInspectionInput(
                        packageName = "com.example.merchant",
                        isFocused = true,
                        isActive = true,
                        hasRootNode = true,
                        sdkClassNames = listOf("org.npci.upi.security.pinactivitycomponent.CLActivity")
                    )
                ),
                activePackage = "com.example.merchant",
                context = ctx
            )
        )
        assertTrue(BankingAppPauseGuard.isPaused.value)
    }

    @Test
    fun `null rootInActiveWindow and FLAG_SECURE fail closed immediately`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()

        // Null root on active window fails closed immediately
        assertTrue(
            BankingAppPauseGuard.onInteractiveWindowsChanged(
                windows = listOf(
                    WindowInspectionInput(
                        packageName = "com.example.unknown",
                        isFocused = true,
                        isActive = true,
                        hasRootNode = false
                    )
                ),
                activePackage = "com.example.unknown",
                context = ctx
            )
        )
        assertTrue(BankingAppPauseGuard.isPaused.value)

        BankingAppPauseGuard.reset()

        // FLAG_SECURE fails closed immediately
        assertTrue(
            BankingAppPauseGuard.onForegroundWindowChanged(
                packageName = "com.example.app",
                context = ctx,
                hasRootNode = true,
                isSecureWindow = true
            )
        )
        assertTrue(BankingAppPauseGuard.isPaused.value)
    }

    @Test
    fun `packages containing time or prime are not misclassified as IME`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()

        // Start paused in banking app
        assertTrue(BankingAppPauseGuard.onForegroundWindowChanged("com.phonepe.app", ctx))
        assertTrue(BankingAppPauseGuard.isPaused.value)

        // Switching to "com.example.time" must NOT be treated as an IME -> unpauses
        assertFalse(BankingAppPauseGuard.onForegroundWindowChanged("com.example.time", ctx))
        assertFalse(BankingAppPauseGuard.isPaused.value)

        // Re-pause in banking app, then switch to "com.amazon.prime" -> must NOT be treated as IME
        assertTrue(BankingAppPauseGuard.onForegroundWindowChanged("net.one97.paytm", ctx))
        assertTrue(BankingAppPauseGuard.isPaused.value)
        assertFalse(BankingAppPauseGuard.onForegroundWindowChanged("com.amazon.prime", ctx))
        assertFalse(BankingAppPauseGuard.isPaused.value)
    }

    @Test
    fun `empty activePackage debounces for 250ms then fails closed and nonBankingCache expires after 30s`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        var fakeNow = 1_000L
        BankingAppPauseGuard.clockMs = { fakeNow }

        // Transient empty package within 250ms does not fail closed yet
        assertFalse(BankingAppPauseGuard.onForegroundWindowChanged("", ctx))
        assertFalse(BankingAppPauseGuard.isPaused.value)

        fakeNow += 200L
        assertFalse(BankingAppPauseGuard.onForegroundWindowChanged("", ctx))
        assertFalse(BankingAppPauseGuard.isPaused.value)

        // At >= 250ms empty package fails closed
        fakeNow += 60L
        assertTrue(BankingAppPauseGuard.onForegroundWindowChanged("", ctx))
        assertTrue(BankingAppPauseGuard.isPaused.value)

        // Non-banking cache expires after 30s
        BankingAppPauseGuard.reset()
        BankingAppPauseGuard.clockMs = { fakeNow }
        assertFalse(BankingAppPauseGuard.isSensitiveBankingPackage("com.example.notes", ctx))
        fakeNow += 31_000L
        BankingAppPauseGuard.registerDynamicPaymentPackage("com.example.notes")
        assertTrue(BankingAppPauseGuard.isSensitiveBankingPackage("com.example.notes", ctx))
    }

    @Test
    fun `PermissionRequirementChecker returns only missing items per scope and clears when granted`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = Shadows.shadowOf(app)

        // Initially SMS permissions are missing
        val initialSmsMissing = PermissionRequirementChecker.evaluateMissingRequirements(app, PreConnectScope.SMS)
        assertEquals(1, initialSmsMissing.size)
        assertEquals("sms_perm", initialSmsMissing.first().id)

        // Grant SMS permissions -> diff list becomes empty
        shadowApp.grantPermissions(
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS
        )
        val afterGrantSmsMissing = PermissionRequirementChecker.evaluateMissingRequirements(app, PreConnectScope.SMS)
        assertTrue(afterGrantSmsMissing.isEmpty())

        // Calls diff only reports calls_perm and bt_perm if missing
        val callsMissing = PermissionRequirementChecker.evaluateMissingRequirements(app, PreConnectScope.CALLS)
        assertTrue(callsMissing.any { it.id == "calls_perm" })
    }
}
