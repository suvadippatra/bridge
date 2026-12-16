package com.omni.bridge

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.omni.bridge.cast.CastContentMode
import com.omni.bridge.security.BankingAppPauseGuard
import com.omni.bridge.ui.BackpackScopeMode
import com.omni.bridge.ui.BridgeViewModel
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h915dp-xxhdpi")
class OmniSyncAppUITest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Before
    fun resetGuard() {
        BankingAppPauseGuard.reset()
    }

    private fun walkThroughOnboardingWizard() {
        if (composeRule.onAllNodesWithTag("permission_onboarding_screen").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithTag("onboarding_step_bluetooth_wifi").assertIsDisplayed()
            var guard = 0
            while (composeRule.onAllNodesWithTag("onboarding_skip_button").fetchSemanticsNodes().isNotEmpty() && guard < 6) {
                composeRule.onNodeWithTag("onboarding_skip_button").performClick()
                composeRule.waitForIdle()
                guard++
            }
        }
    }

    @Test
    fun `first launch onboarding, progressive add device sheet, minimalist studio, and pixel settings work`() {
        walkThroughOnboardingWizard()

        composeRule.onNodeWithTag("persistent_status_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("preflight_warning_banner").assertDoesNotExist()

        // Banking/UPI foreground guard shows unified BackgroundStatusPill and clears on exit
        assertTrue(BankingAppPauseGuard.onForegroundWindowChanged("com.phonepe.app"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("background_status_pill").assertIsDisplayed()
        composeRule.onNodeWithText(BridgeVocabKey.BG_BANKING_PAUSE_TITLE.defaultText).assertIsDisplayed()
        assertFalse(BankingAppPauseGuard.onForegroundWindowChanged("com.android.chrome"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("background_status_pill").assertDoesNotExist()

        // 0 connected peers -> all 5 outer tabs are unlocked offline (Devices, Studio, Comms, Files, Settings)
        composeRule.onNodeWithTag("nav_connect").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_studio").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_comms").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_files").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_settings").assertIsDisplayed()

        // Top bar peer status chip stays hidden when 0 peers are saved or connected; Quick Share stays visible
        composeRule.onNodeWithTag("standby_peer_chip").assertDoesNotExist()
        composeRule.onNodeWithTag("top_bar_quick_share_button").assertIsDisplayed()

        // Studio is independent from permanent pairing: Send Hub, Receive Broadcast Scanner, and local controls remain active
        composeRule.onNodeWithTag("nav_studio").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("studio_send_receive_switcher").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_send_hub_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_mode_tab_receive").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("studio_broadcast_scanner_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_scanner_master_switch").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_mode_tab_send").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("studio_target_picker_row").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_send_tile_screen_cast").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_send_tile_camera_cast").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_send_tile_audio_sync").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_send_tile_live_mic").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_open_mixer_sheet_button").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_speakers_sheet_button").assertDoesNotExist()

        // Phone/Comms offline: peer switcher and remote sync hidden while local tabs remain
        composeRule.onNodeWithTag("nav_comms").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("comms_source_switcher").assertDoesNotExist()
        composeRule.onNodeWithTag("comms_sync_refresh_button").assertDoesNotExist()

        // Files offline: local Quick Drop portal and Connect button visible
        composeRule.onNodeWithTag("nav_files").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("files_open_quick_drop_button").assertIsDisplayed()
        composeRule.onNodeWithTag("go_to_devices_button").assertIsDisplayed()

        // Return to Devices tab
        composeRule.onNodeWithTag("nav_connect").performClick()
        composeRule.waitForIdle()

        // 2-tab Add a Device sheet (Scan / Show QR | Nearby Devices) renders inline without numbered labels
        composeRule.onNodeWithTag("add_a_device_cta_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("guided_tab_qr").assertIsDisplayed()
        composeRule.onNodeWithTag("guided_tab_nearby").assertIsDisplayed()
        composeRule.onNodeWithTag("guided_role_host").assertIsDisplayed()
        composeRule.onNodeWithTag("guided_role_receiver").assertIsDisplayed()
        composeRule.onNodeWithText("1. Select Role").assertDoesNotExist()
        composeRule.onNodeWithText("2. Select Connection").assertDoesNotExist()
        composeRule.onNodeWithTag("guided_tab_wifi").assertIsDisplayed()
        composeRule.onNodeWithTag("guided_tab_bluetooth").assertIsDisplayed()
        composeRule.onNodeWithTag("guided_wifi_qr_button").assertIsDisplayed()
        composeRule.onNodeWithTag("guided_bt_qr_button").assertDoesNotExist()

        composeRule.onNodeWithTag("guided_role_host").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("guided_tab_bluetooth").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("guided_bt_qr_button").assertIsDisplayed()
        composeRule.onNodeWithText("Show Host QR").assertIsDisplayed()

        composeRule.onNodeWithTag("guided_tab_nearby").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("guided_tab_wifi").assertIsDisplayed()
        composeRule.onNodeWithTag("guided_tab_bluetooth").assertIsDisplayed()
        composeRule.onNodeWithTag("guided_role_bt_audio").assertIsDisplayed()
        composeRule.onNodeWithTag("guided_sheet_close_button").performClick()
        composeRule.waitForIdle()

        // Activity Log button stays hidden before any device has connected in this session
        composeRule.onNodeWithTag("open_activity_log_button").assertDoesNotExist()

        val vm = androidx.lifecycle.ViewModelProvider(composeRule.activity)[BridgeViewModel::class.java]

        // Full-screen Cast Receiver overlay launches and closes cleanly
        composeRule.runOnUiThread<Unit> {
            vm.openCastReceiverFullScreen(true)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("cast_receiver_full_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("persistent_status_bar").assertDoesNotExist()
        composeRule.onNodeWithTag("cast_receiver_close_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("cast_receiver_full_screen").assertDoesNotExist()
        composeRule.onNodeWithTag("persistent_status_bar").assertIsDisplayed()

        // Unverified QR scan stays pending until live handshake completes (no one-sided saved peer card)
        composeRule.runOnUiThread<Unit> {
            vm.connectFromQrPayload(
                ControlPacket.QrPairingPayload(
                    deviceId = "peer-unverified",
                    deviceName = "Unverified Host",
                    btMac = "AA:BB:CC:DD:EE:99",
                    hasSimCard = true,
                    topologyMode = TopologyMode.HOST
                )
            )
            // Seed a previously verified saved peer to test offline workspace inspection
            vm.upsertSavedPeer(
                SavedPeerRecord(
                    deviceId = "peer-pixel",
                    customName = "Pixel Host",
                    btMac = "AA:BB:CC:DD:EE:01",
                    hasSimCard = true,
                    topologyMode = TopologyMode.HOST
                )
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("peer_card_peer-unverified").assertDoesNotExist()
        // Saved offline peer reveals top-bar peer chip and opens Peer Quick Sheet without fake telemetry
        composeRule.onNodeWithTag("standby_peer_chip").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("peer_and_backpack_quick_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("quick_sheet_live_telemetry").assertDoesNotExist()
        composeRule.onNodeWithTag("quick_sheet_close_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_studio").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_comms").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_files").assertIsDisplayed()

        // Pixel-style Settings Tab runs full-screen (top bar hidden)
        composeRule.onNodeWithTag("nav_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("persistent_status_bar").assertDoesNotExist()
        composeRule.onNodeWithTag("settings_category_appearance").assertIsDisplayed()

        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("settings_popup_theme_mode"))
        composeRule.onNodeWithTag("settings_popup_theme_mode").performClick()
        composeRule.onNodeWithTag("theme_mode_day").performClick()

        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("settings_popup_font_preset"))
        composeRule.onNodeWithTag("settings_popup_font_preset").performClick()
        composeRule.onNodeWithTag("font_preset_bold").performClick()

        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("help_section_toggle"))
        composeRule.onNodeWithTag("help_section_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("visual_help_guide_modal").assertIsDisplayed()
        composeRule.onNodeWithTag("close_visual_help_button").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("nav_connect").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("persistent_status_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("overview_screen_list")
            .performScrollToNode(hasTestTag("peer_card_peer-pixel"))
        composeRule.waitForIdle()
        // 2-row peer card shows status strip and overflow menu
        composeRule.onNodeWithTag("peer_status_strip_peer-pixel", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("peer_menu_peer-pixel").assertIsDisplayed()
        composeRule.onNodeWithTag("peer_card_peer-pixel").performClick()

        // Dedicated Phone Device Workspace hides main NavigationBar, shows Saved Offline without fake telemetry, and renders PrimaryTabRow with 5 unlocked offline sub-tabs
        composeRule.onNodeWithTag("device_workspace_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("bottom_navigation_bar").assertDoesNotExist()
        composeRule.onNodeWithText("Saved Offline").assertIsDisplayed()
        composeRule.onNodeWithText("Android 8").assertDoesNotExist()
        // Peer-only live controls stay hidden while offline (zero disabled grey pills)
        composeRule.onNodeWithTag("walkie_talkie_toggle_button").assertDoesNotExist()
        composeRule.onNodeWithTag("workspace_top_bar_hotspot_button").assertDoesNotExist()
        composeRule.runOnUiThread<Unit> {
            vm.toggleWalkieTalkieForPeer("peer-pixel", hasMicPermission = true)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("walkie_talkie_status_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("walkie_talkie_banner_action_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("walkie_talkie_status_banner").assertDoesNotExist()

        composeRule.onNodeWithTag("workspace_subtab_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_tab_notifs").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_tab_calls").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_tab_sms").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_tab_files").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_tab_chat_hub").assertIsDisplayed()

        // Open Per-Device Settings via top-right gear icon, verify clean offline status & no numbered labels
        composeRule.onNodeWithTag("workspace_device_settings_button").performClick()
        composeRule.onNodeWithTag("per_device_settings_screen").assertIsDisplayed()
        composeRule.onNodeWithText("1. Connection Speed").assertDoesNotExist()
        composeRule.onNodeWithTag("workspace_back_button").performClick()

        composeRule.onNodeWithTag("workspace_back_button").performClick()
        composeRule.onNodeWithTag("bottom_navigation_bar").assertIsDisplayed()

        // Clean up simulated peer state so subsequent tests start with fresh prefs
        composeRule.runOnUiThread<Unit> {
            vm.removeSavedPeer("peer-pixel")
        }
    }

    @Test
    fun `viewmodel switches symmetric backpack scope, theme mode, and font preset cleanly`() {
        val vm = BridgeViewModel(composeRule.activity.application)

        assertFalse(vm.uiState.value.hasConnectedInSession)
        assertFalse(vm.uiState.value.isCastReceiverFullScreenOpen)

        vm.openCastReceiverFullScreen(true)
        assertTrue(vm.uiState.value.isCastReceiverFullScreenOpen)
        vm.openCastReceiverFullScreen(false)
        assertFalse(vm.uiState.value.isCastReceiverFullScreenOpen)

        assertEquals(CastContentMode.SCREEN_CAST, vm.uiState.value.universalCast.selectedContentMode)
        vm.setCastContentMode(CastContentMode.AUDIO_CAST)
        assertEquals(CastContentMode.AUDIO_CAST, vm.uiState.value.universalCast.selectedContentMode)
        vm.setCastContentMode(CastContentMode.CAMERA_MIC_CAST)
        assertEquals(CastContentMode.CAMERA_MIC_CAST, vm.uiState.value.universalCast.selectedContentMode)

        vm.setBackpackScopeMode(BackpackScopeMode.LOCAL)
        assertEquals(BackpackScopeMode.LOCAL, vm.uiState.value.backpackScopeMode)
        assertTrue(vm.uiState.value.localNode.isBackpackMode)

        vm.setBackpackScopeMode(BackpackScopeMode.REMOTE)
        assertEquals(BackpackScopeMode.REMOTE, vm.uiState.value.backpackScopeMode)

        vm.setBackpackScopeMode(BackpackScopeMode.OFF)
        assertEquals(BackpackScopeMode.OFF, vm.uiState.value.backpackScopeMode)

        vm.setThemeMode(AppThemeMode.DAY)
        assertEquals(AppThemeMode.DAY, vm.uiState.value.themeMode)

        vm.setFontPreset(AppFontPreset.NORMAL)
        assertEquals(AppFontPreset.NORMAL, vm.uiState.value.fontPreset)

        vm.setHotspotAutoWakeEnabled(false)
        assertFalse(vm.uiState.value.hotspotAutoWakeEnabled)

        vm.setBackpackSpeakerFirewallEnabled(false)
        assertFalse(vm.uiState.value.backpackSpeakerFirewallEnabled)

        vm.setPauseForBankingAppsEnabled(false)
        assertFalse(vm.uiState.value.pauseForBankingAppsEnabled)

        vm.setBackgroundAutoReconnectDefault(false)
        assertFalse(vm.uiState.value.backgroundAutoReconnectDefault)
        vm.setBackgroundAutoReconnectDefault(true)
        assertTrue(vm.uiState.value.backgroundAutoReconnectDefault)

        vm.setWakeOnDemandCommandsEnabled(false)
        assertFalse(vm.uiState.value.wakeOnDemandCommandsEnabled)
        vm.setWakeOnDemandCommandsEnabled(true)
        assertTrue(vm.uiState.value.wakeOnDemandCommandsEnabled)
    }

    @Test
    fun `pixel settings subpages for network, audio, permissions readiness, and pro diagnostics work cleanly`() {
        walkThroughOnboardingWizard()

        composeRule.onNodeWithTag("preflight_warning_banner").assertDoesNotExist()
        composeRule.onNodeWithTag("top_bar_quick_share_button").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_settings").performClick()

        // 0. Open Network & Hotspot sub-page and verify Sleep Auto-Reconnect & Wake Queue switches
        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("pixel_row_network"))
        composeRule.onNodeWithTag("pixel_row_network").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("background_auto_reconnect_default_switch").assertIsDisplayed()
        composeRule.onNodeWithTag("wake_on_demand_commands_switch").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_subpage_back_button").performClick()
        composeRule.waitForIdle()

        // 1. Open Audio & Headphones sub-page
        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("pixel_row_audio"))
        composeRule.onNodeWithTag("pixel_row_audio").performClick()
        composeRule.waitForIdle()

        // Headphone picker hidden by default in Multipoint mode; visible when Single-Point selected via popup menu
        composeRule.onNodeWithTag("target_headphone_picker").assertDoesNotExist()
        composeRule.onNodeWithTag("settings_popup_headphone_mode").performClick()
        composeRule.onNodeWithTag("headphone_mode_single_point_bypass").performClick()
        composeRule.onNodeWithTag("target_headphone_picker").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_popup_headphone_mode").performClick()
        composeRule.onNodeWithTag("headphone_mode_multipoint").performClick()
        composeRule.onNodeWithTag("settings_subpage_back_button").performClick()
        composeRule.waitForIdle()

        // 2. Open Permissions & System Check sub-page
        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("readiness_section_toggle"))
        composeRule.onNodeWithTag("readiness_section_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("grant_runtime_permissions_button").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_subpage_lazy_column")
            .performScrollToNode(hasTestTag("capability_card_battery_opt"))
        composeRule.onNodeWithTag("capability_card_battery_opt").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_subpage_back_button").performClick()
        composeRule.waitForIdle()

        // 3. Open Pro & Advanced Settings sub-page
        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("pixel_row_pro_advanced"))
        composeRule.onNodeWithTag("pixel_row_pro_advanced").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("live_packet_traffic_card").assertDoesNotExist()
        composeRule.onNodeWithTag("module_switch_audio_engine").assertDoesNotExist()
        composeRule.onNodeWithTag("module_switch_file_server").assertDoesNotExist()
        composeRule.onNodeWithTag("module_switch_sms_sync").assertDoesNotExist()
        composeRule.onNodeWithTag("module_switch_heartbeat_auto_heal").assertDoesNotExist()
        composeRule.onNodeWithTag("keep_alive_heartbeat_switch").assertDoesNotExist()
        composeRule.onNodeWithTag("settings_subpage_lazy_column")
            .performScrollToNode(hasTestTag("open_developer_diagnostics_button"))
        composeRule.onNodeWithTag("open_developer_diagnostics_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_subpage_lazy_column")
            .performScrollToNode(hasTestTag("raw_tx_rx_counters_card"))
        composeRule.onNodeWithTag("raw_tx_rx_counters_card").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_subpage_lazy_column")
            .performScrollToNode(hasTestTag("live_packet_traffic_card"))
        composeRule.onNodeWithTag("live_packet_traffic_card").assertIsDisplayed()

        // Navigate back from Developer Diagnostics -> Pro & Advanced -> Main Settings
        composeRule.onNodeWithTag("settings_subpage_back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_subpage_back_button").performClick()
    }
}
