package com.omni.bridge

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.omni.bridge.ui.components.BackgroundStatusPill
import com.omni.bridge.ui.components.BackgroundStatusState
import com.omni.bridge.ui.components.CasualConnectionKind
import com.omni.bridge.ui.components.CasualConnectionMonitorPill
import com.omni.bridge.ui.components.LinkLoadBadge
import com.omni.bridge.ui.components.LinkLoadTier
import com.omni.bridge.ui.components.formatCompactThroughput
import com.omni.bridge.ui.components.inferLinkLoadTier
import com.omni.bridge.ui.components.resolveHighestPriorityBackgroundStatus
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.BridgeSemanticColors
import com.omni.bridge.ui.theme.DarkBridgeSemanticColors
import com.omni.bridge.ui.theme.LightBridgeSemanticColors
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import com.omni.bridge.ui.theme.OutfitFamily
import com.omni.bridge.ui.theme.PlusJakartaSansFamily
import com.omni.bridge.ui.theme.SpaceGroteskFamily
import com.omni.bridge.ui.theme.BridgeTheme
import com.omni.bridge.ui.theme.typographyForPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h915dp-xxhdpi")
class AdaptiveLayoutAndAccessibilityTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `background status pill resolves single highest priority and renders transitions`() {
        assertEquals(
            BackgroundStatusState.ERROR,
            resolveHighestPriorityBackgroundStatus(
                hasError = true,
                isBankingPaused = true,
                isConnectingAutoHeal = true,
                isPocketModeActive = true
            )
        )
        assertEquals(
            BackgroundStatusState.BANKING_PAUSE,
            resolveHighestPriorityBackgroundStatus(
                hasError = false,
                isBankingPaused = true,
                isConnectingAutoHeal = true,
                isPocketModeActive = true
            )
        )
        assertEquals(
            BackgroundStatusState.CONNECTING_AUTO_HEAL,
            resolveHighestPriorityBackgroundStatus(
                hasError = false,
                isBankingPaused = false,
                isConnectingAutoHeal = true,
                isPocketModeActive = true
            )
        )
        assertEquals(
            BackgroundStatusState.POCKET_MODE_ACTIVE,
            resolveHighestPriorityBackgroundStatus(
                hasError = false,
                isBankingPaused = false,
                isConnectingAutoHeal = false,
                isPocketModeActive = true
            )
        )
        assertEquals(
            BackgroundStatusState.NONE,
            resolveHighestPriorityBackgroundStatus()
        )

        var statusState by mutableStateOf(BackgroundStatusState.NONE)
        var clickCount = 0

        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.DAY, fontPreset = AppFontPreset.NORMAL, dynamicColor = false) {
                BackgroundStatusPill(
                    status = statusState,
                    errorDetail = "Socket timed out",
                    onClick = { clickCount++ }
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("background_status_pill").assertDoesNotExist()

        composeRule.runOnIdle { statusState = BackgroundStatusState.POCKET_MODE_ACTIVE }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("background_status_pill").assertIsDisplayed()
        composeRule.onNodeWithText(BridgeVocabKey.BG_POCKET_MODE_TITLE.defaultText).assertIsDisplayed()

        composeRule.runOnIdle { statusState = BackgroundStatusState.CONNECTING_AUTO_HEAL }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(BridgeVocabKey.BG_AUTO_HEAL_TITLE.defaultText).assertIsDisplayed()

        composeRule.runOnIdle { statusState = BackgroundStatusState.BANKING_PAUSE }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(BridgeVocabKey.BG_BANKING_PAUSE_TITLE.defaultText).assertIsDisplayed()

        composeRule.runOnIdle { statusState = BackgroundStatusState.ERROR }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(BridgeVocabKey.BG_ERROR_TITLE.defaultText).assertIsDisplayed()
        composeRule.onNodeWithText("Socket timed out").assertIsDisplayed()
        composeRule.onNodeWithText(BridgeVocabKey.BG_ERROR_TITLE.defaultText).performClick()
        assertEquals(1, clickCount)
    }

    @Test
    fun `link load badge and casual connection monitor pill render tiers and switch banner`() {
        assertEquals(LinkLoadTier.IDLE, inferLinkLoadTier(0f))
        assertEquals(LinkLoadTier.LIGHT, inferLinkLoadTier(512f))
        assertEquals(LinkLoadTier.BUSY, inferLinkLoadTier(2_500f))
        assertEquals(LinkLoadTier.SATURATED, inferLinkLoadTier(20_000f))

        assertEquals("0 Kbps", formatCompactThroughput(0f))
        assertEquals("512 Kbps", formatCompactThroughput(512f))
        assertEquals("2.5 Mbps", formatCompactThroughput(2_500f))

        var connectionKind by mutableStateOf(CasualConnectionKind.WIFI_STRONG)
        var throughput by mutableStateOf(2_500f)
        var bannerMsg by mutableStateOf<String?>(BridgeVocabKey.SWITCH_BANNER_WIFI_TO_USB.defaultText)
        var switchClicks = 0
        var dismissClicks = 0

        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.NIGHT, fontPreset = AppFontPreset.PREMIUM, dynamicColor = false) {
                CasualConnectionMonitorPill(
                    connectionKind = connectionKind,
                    throughputKbps = throughput,
                    switchBannerMessage = bannerMsg,
                    onSwitchClick = { switchClicks++ },
                    onDismissSwitchBanner = {
                        dismissClicks++
                        bannerMsg = null
                    }
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("casual_connection_monitor_pill").assertIsDisplayed()
        composeRule.onNodeWithText(BridgeVocabKey.CONNECTION_WIFI_STRONG.defaultText).assertIsDisplayed()
        composeRule.onNodeWithTag("link_load_badge").assertIsDisplayed()
        composeRule.onNodeWithText("BUSY · 2.5 Mbps").assertIsDisplayed()

        composeRule.onNodeWithTag("casual_switch_banner").assertIsDisplayed()
        composeRule.onNodeWithText(BridgeVocabKey.SWITCH_ACTION.defaultText).performClick()
        assertEquals(1, switchClicks)

        composeRule.onNodeWithContentDescription(BridgeVocabKey.SMART_HELP_DISMISS.defaultText).performClick()
        composeRule.waitForIdle()
        assertEquals(1, dismissClicks)
        composeRule.onNodeWithTag("casual_switch_banner").assertDoesNotExist()

        composeRule.runOnIdle {
            connectionKind = CasualConnectionKind.OFFLINE
            throughput = 0f
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(BridgeVocabKey.OFFLINE.defaultText).assertIsDisplayed()
        composeRule.onNodeWithTag("link_load_badge").assertDoesNotExist()
    }

    @Test
    fun `link load badge standalone renders idle tier without rate suffix`() {
        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.DAY, fontPreset = AppFontPreset.NORMAL, dynamicColor = false) {
                LinkLoadBadge(throughputKbps = 0f)
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("link_load_badge").assertIsDisplayed()
        composeRule.onNodeWithText(BridgeVocabKey.LINK_LOAD_IDLE.defaultText).assertIsDisplayed()
    }

    @Test
    fun `smart help engine enforces 24h cooldown and supports plain-english feature search`() {
        var nowMs = 10_000_000L
        val store = InMemoryHelpCooldownStore()
        val engine = SmartHelpEngine(
            cooldownStore = store,
            clockMs = { nowMs }
        )

        val multiFriction = FrictionContext(
            hasMissingRequiredPermissions = true,
            missingPermissionLabel = "Nearby Devices",
            activeTransport = TransportType.BLUETOOTH_RFCOMM,
            transferStalledDurationMs = SmartHelpEngine.BT_STALL_DURATION_THRESHOLD_MS,
            activeTransferBytesPerSec = 512L
        )

        val firstHint = engine.evaluateFrictionHint(multiFriction)
        assertNotNull(firstHint)
        assertEquals(FrictionHintType.MISSING_PERMISSION, firstHint!!.type)
        assertTrue(firstHint.message.contains("Nearby Devices"))

        // Dismissing starts 24h cooldown for MISSING_PERMISSION; next priority hint surfaces
        engine.dismissHint(FrictionHintType.MISSING_PERMISSION)
        assertTrue(engine.isOnCooldown(FrictionHintType.MISSING_PERMISSION))

        val secondHint = engine.evaluateFrictionHint(multiFriction)
        assertNotNull(secondHint)
        assertEquals(FrictionHintType.STALLED_BT_TRANSFER, secondHint!!.type)

        engine.markHintShown(FrictionHintType.STALLED_BT_TRANSFER)
        assertNull(engine.evaluateFrictionHint(multiFriction))

        // Just before 24h expires -> still on cooldown
        nowMs += SmartHelpEngine.DEFAULT_COOLDOWN_MS - 1L
        assertTrue(engine.isOnCooldown(FrictionHintType.MISSING_PERMISSION))
        assertNull(engine.evaluateFrictionHint(multiFriction))

        // At exact 24h boundary -> cooldown expires
        nowMs += 1L
        assertFalse(engine.isOnCooldown(FrictionHintType.MISSING_PERMISSION))
        val afterCooldown = engine.evaluateFrictionHint(multiFriction)
        assertNotNull(afterCooldown)
        assertEquals(FrictionHintType.MISSING_PERMISSION, afterCooldown!!.type)

        // Reset helpers
        engine.markHintShown(FrictionHintType.MISSING_PERMISSION)
        assertTrue(engine.isOnCooldown(FrictionHintType.MISSING_PERMISSION))
        engine.resetCooldown(FrictionHintType.MISSING_PERMISSION)
        assertFalse(engine.isOnCooldown(FrictionHintType.MISSING_PERMISSION))

        // "Find a Feature" plain-English search
        assertTrue(engine.searchFeatures("", limit = 4).size == 4)
        val qrResults = engine.searchFeatures("qr")
        assertTrue(qrResults.isNotEmpty())
        assertEquals("qr_pairing", qrResults.first().id)

        val musicResults = engine.searchFeatures("party music")
        assertTrue(musicResults.any { it.id == "multi_speaker_beatsync" })

        val privacyResults = engine.searchFeatures("bank privacy")
        assertTrue(privacyResults.any { it.id == "banking_privacy_pause" })

        assertTrue(engine.searchFeatures("nonexistent_feature_xyz").isEmpty())
    }

    @Test
    fun `bridge vocabulary maps transport labels and string formatting cleanly`() {
        assertEquals(BridgeVocabKey.DEVICES, BridgeVocabKey.fromKey("nav.devices"))
        assertNull(BridgeVocabKey.fromKey("nav.does_not_exist"))

        assertEquals(
            "Connected to Pixel 9 via Wi-Fi",
            DefaultBridgeStringProvider.format(
                BridgeVocabKey.NOTIF_SERVICE_CONNECTED_BODY,
                "Pixel 9",
                "Wi-Fi"
            )
        )

        assertEquals(
            BridgeVocabKey.CONNECTION_USB_CABLE.defaultText,
            BridgeVocabulary.casualTransportLabel(
                transport = TransportType.BLUETOOTH_RFCOMM,
                isUsbConnected = true
            )
        )
        assertEquals(
            BridgeVocabKey.CONNECTION_WIFI_STRONG.defaultText,
            BridgeVocabulary.casualTransportLabel(TransportType.LAN_MDNS, isWifiSignalStrong = true)
        )
        assertEquals(
            BridgeVocabKey.CONNECTION_WIFI_GOOD.defaultText,
            BridgeVocabulary.casualTransportLabel(TransportType.LAN_MDNS, isWifiSignalStrong = false)
        )
        assertEquals(
            BridgeVocabKey.CONNECTION_DIRECT.defaultText,
            BridgeVocabulary.casualTransportLabel(TransportType.WIFI_DIRECT)
        )
        assertEquals(
            BridgeVocabKey.CONNECTION_HOTSPOT.defaultText,
            BridgeVocabulary.casualTransportLabel(TransportType.HOTSPOT_AP)
        )
        assertEquals(
            BridgeVocabKey.CONNECTION_BLUETOOTH_ECO.defaultText,
            BridgeVocabulary.casualTransportLabel(TransportType.BLUETOOTH_RFCOMM)
        )
        assertEquals(
            BridgeVocabKey.CONNECTION_BLUETOOTH_ECO.defaultText,
            BridgeVocabulary.casualTransportLabel(TransportType.BLE_GATT)
        )
        assertEquals(
            BridgeVocabKey.OFFLINE.defaultText,
            BridgeVocabulary.casualTransportLabel(TransportType.NONE)
        )
    }

    @Test
    fun `bridge theme provides 3-font typography presets and semantic colors`() {
        val normalType = typographyForPreset(AppFontPreset.NORMAL)
        assertEquals(PlusJakartaSansFamily, normalType.displayLarge.fontFamily)
        assertEquals(PlusJakartaSansFamily, normalType.bodyLarge.fontFamily)
        assertEquals(FontWeight.Normal, normalType.bodyLarge.fontWeight)

        val boldType = typographyForPreset(AppFontPreset.BOLD)
        assertEquals(OutfitFamily, boldType.displayLarge.fontFamily)
        assertEquals(OutfitFamily, boldType.bodyLarge.fontFamily)
        assertEquals(FontWeight.Bold, boldType.labelLarge.fontWeight)

        val premiumType = typographyForPreset(AppFontPreset.PREMIUM)
        assertEquals(SpaceGroteskFamily, premiumType.displayLarge.fontFamily)
        assertEquals(OutfitFamily, premiumType.bodyLarge.fontFamily)
        assertEquals(FontWeight.SemiBold, premiumType.labelLarge.fontWeight)

        var themeMode by mutableStateOf(AppThemeMode.DAY)
        var fontPreset by mutableStateOf(AppFontPreset.PREMIUM)
        var observedSemanticColors: BridgeSemanticColors? = null
        var observedDisplayFamily: FontFamily? = null
        var observedBodyFamily: FontFamily? = null

        composeRule.setContent {
            BridgeTheme(
                themeMode = themeMode,
                fontPreset = fontPreset,
                dynamicColor = false
            ) {
                observedSemanticColors = LocalBridgeSemanticColors.current
                observedDisplayFamily = MaterialTheme.typography.displayLarge.fontFamily
                observedBodyFamily = MaterialTheme.typography.bodyLarge.fontFamily
            }
        }

        composeRule.waitForIdle()
        assertEquals(LightBridgeSemanticColors, observedSemanticColors)
        assertEquals(SpaceGroteskFamily, observedDisplayFamily)
        assertEquals(OutfitFamily, observedBodyFamily)

        composeRule.runOnIdle {
            themeMode = AppThemeMode.NIGHT
            fontPreset = AppFontPreset.BOLD
        }
        composeRule.waitForIdle()
        assertEquals(DarkBridgeSemanticColors, observedSemanticColors)
        assertEquals(OutfitFamily, observedDisplayFamily)
        assertEquals(OutfitFamily, observedBodyFamily)

        composeRule.runOnIdle {
            fontPreset = AppFontPreset.NORMAL
        }
        composeRule.waitForIdle()
        assertEquals(PlusJakartaSansFamily, observedDisplayFamily)
        assertEquals(PlusJakartaSansFamily, observedBodyFamily)
    }
}
