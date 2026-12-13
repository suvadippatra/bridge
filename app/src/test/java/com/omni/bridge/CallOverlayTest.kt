package com.omni.bridge

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.omni.bridge.ui.FloatingCallBannerAndSheet
import com.omni.bridge.ui.FullScreenCallOverlay
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.BridgeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h915dp-xxhdpi")
class CallOverlayTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `full screen call overlay displays 3-source caller metadata, spam badge, and route buttons`() {
        var answered = false
        var selectedRoute: AudioRouteTarget? = null

        val callState = CallBridgeState(
            activeCall = ControlPacket.CallEventPacket(
                state = CallSyncState.RINGING,
                phoneNumber = "+919876543210",
                contactName = "Rohan Sharma",
                cnapName = "ROHAN S TEL",
                truecallerName = "Rohan Credit",
                isSpam = true,
                callId = "call-99"
            ),
            contactSourceName = "Rohan Sharma",
            cnapSourceName = "ROHAN S TEL",
            truecallerSourceName = "Rohan Credit",
            truecallerSpamLabel = "SPAM · 42 REPORTS",
            isSpamWarning = true
        )

        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.NIGHT, fontPreset = AppFontPreset.PREMIUM) {
                FullScreenCallOverlay(
                    callState = callState,
                    onAnswer = { answered = true },
                    onRejectOrHangup = {},
                    onSelectAudioRoute = { selectedRoute = it },
                    onToggleMute = {},
                    onMinimize = {}
                )
            }
        }

        composeRule.onNodeWithTag("full_screen_call_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("call_control_grid_2x3").assertIsDisplayed()
        composeRule.onNodeWithTag("call_overlay_spam_badge").assertIsDisplayed()
        composeRule.onNodeWithText("ROHAN S TEL").assertIsDisplayed()
        composeRule.onNodeWithText("Rohan Credit").assertIsDisplayed()

        composeRule.onNodeWithTag("overlay_route_speaker").performClick()
        assertEquals(AudioRouteTarget.SPEAKER, selectedRoute)

        composeRule.onNodeWithTag("overlay_answer_button").performClick()
        assertTrue(answered)
    }

    @Test
    fun `active call overlay toggles inline DTMF keypad, hold button, duration timer, and hardware pills`() {
        var held = false
        val dtmfPressed = mutableListOf<Char>()

        val callState = CallBridgeState(
            activeCall = ControlPacket.CallEventPacket(
                state = CallSyncState.ACTIVE,
                phoneNumber = "+919876543210",
                contactName = "Rohan Sharma",
                callId = "call-100",
                isSpeakerphoneOn = true,
                isBluetoothScoOn = false,
                isMuted = true,
                callDurationSec = 125
            ),
            isSpeakerphoneOn = true,
            isMuted = true,
            callDurationSec = 125
        )

        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.NIGHT, fontPreset = AppFontPreset.PREMIUM) {
                FullScreenCallOverlay(
                    callState = callState,
                    onAnswer = {},
                    onRejectOrHangup = {},
                    onSelectAudioRoute = {},
                    onToggleMute = {},
                    onMinimize = {},
                    onToggleHold = { held = true },
                    onSendDtmf = { dtmfPressed.add(it) }
                )
            }
        }

        composeRule.onNodeWithText("Active · 02:05").assertIsDisplayed()
        composeRule.onAllNodesWithText("Speaker").assertCountEquals(2)
        composeRule.onNodeWithText("Muted").assertIsDisplayed()

        composeRule.onNodeWithTag("overlay_hold_button").performClick()
        assertTrue(held)

        composeRule.onNodeWithTag("overlay_dtmf_grid").assertDoesNotExist()
        composeRule.onNodeWithTag("overlay_keypad_button").performClick()
        composeRule.onNodeWithTag("overlay_dtmf_grid").assertIsDisplayed()
        composeRule.onNodeWithTag("dtmf_key_5").performClick()
        assertEquals(listOf('5'), dtmfPressed)
    }

    @Test
    fun `backpack lock exit pill ignores single tap and unlocks on double tap`() {
        var exited = false

        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.NIGHT, fontPreset = AppFontPreset.PREMIUM) {
                com.omni.bridge.ui.BackpackLockOverlay(
                    batteryPercent = 82,
                    temperatureCelsius = 33.5f,
                    peerName = "Pixel Host",
                    onExitBackpackMode = { exited = true }
                )
            }
        }

        val exitPill = composeRule.onNodeWithTag("exit_backpack_lock_button")
        exitPill.assertIsDisplayed()

        // Single tap must NOT exit Backpack Mode
        exitPill.performClick()
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()
        org.junit.Assert.assertFalse(exited)

        // Double-tap exits cleanly
        exitPill.performTouchInput {
            doubleClick()
        }
        composeRule.waitForIdle()
        assertTrue(exited)
    }

    @Test
    fun `floating call banner displays conference participant status, held peer, and swap or merge chips`() {
        var swapped = false
        var merged = false

        val callState = CallBridgeState(
            activeCall = ControlPacket.CallEventPacket(
                state = CallSyncState.ACTIVE,
                phoneNumber = "+919876500001",
                contactName = "Ananya Rao",
                callId = "call-conf-1",
                callDurationSec = 125,
                canSwap = true,
                canMerge = false,
                isConference = true,
                secondaryCallNumber = "+919876500002",
                secondaryCallName = "Vikram Singh"
            ),
            callDurationSec = 125,
            canSwap = true,
            canMerge = false,
            isConference = true,
            secondaryCallNumber = "+919876500002",
            secondaryCallName = "Vikram Singh"
        )

        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.NIGHT, fontPreset = AppFontPreset.PREMIUM) {
                FloatingCallBannerAndSheet(
                    callState = callState,
                    onAnswer = {},
                    onRejectOrHangup = {},
                    onToggleMute = {},
                    onToggleHold = {},
                    onSwapCalls = { swapped = true },
                    onMergeConference = { merged = true },
                    onSelectAudioRoute = {},
                    onSendDtmf = {}
                )
            }
        }

        composeRule.onNodeWithTag("floating_top_call_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Ananya Rao").assertIsDisplayed()
        composeRule.onNodeWithText("Conference · 02:05").assertIsDisplayed()
        composeRule.onNodeWithText("On Hold: Vikram Singh").assertIsDisplayed()

        composeRule.onNodeWithTag("floating_call_expand_keypad_button").performClick()
        composeRule.onNodeWithTag("in_call_swap_chip").assertIsDisplayed()
        composeRule.onNodeWithTag("in_call_merge_chip").assertIsDisplayed()
        composeRule.onNodeWithText("In Conference").assertIsDisplayed()

        composeRule.onNodeWithTag("in_call_swap_chip").performClick()
        assertTrue(swapped)
        composeRule.onNodeWithTag("in_call_merge_chip").performClick()
        assertTrue(merged)
    }
}
