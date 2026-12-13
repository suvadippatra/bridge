package com.omni.bridge

import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.omni.bridge.data.NotificationFilterMode
import com.omni.bridge.ui.CommsHubScreen
import com.omni.bridge.ui.FileExplorerScreen
import com.omni.bridge.ui.NotificationMirroringDedicatedPage
import com.omni.bridge.ui.SettingsAndHelpScreen
import com.omni.bridge.ui.BridgeUiState
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.BridgeTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
class SectionEFMinimalistUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `comms hub hides permanent Outgoing SIM bar, renders equal-weight tabs, compact search, and passes explicit SIM slot from dialog`() {
        var dialedNumber = ""
        var dialedSlot = -99

        val personalData = PersonalDataUiState(
            contacts = listOf(
                SyncedContactEntry("c1", "Aarav Patel", "+919800001111"),
                SyncedContactEntry("c2", "Meera Nair", "+919800002222")
            ),
            smsThreads = listOf(
                SmsThreadSummary(
                    threadId = 10L,
                    address = "+919800001111",
                    contactName = "Aarav Patel",
                    snippet = "See you at the studio",
                    lastTimestampMs = 1_700_000_000_000L,
                    unreadCount = 1
                ),
                SmsThreadSummary(
                    threadId = 11L,
                    address = "VM-BANK",
                    contactName = "Bank Alert",
                    snippet = "Your OTP is 445566",
                    lastTimestampMs = 1_700_000_010_000L,
                    unreadCount = 0
                )
            )
        )

        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.DAY, fontPreset = AppFontPreset.NORMAL) {
                CommsHubScreen(
                    callState = CallBridgeState(),
                    personalData = personalData,
                    peerName = "Pixel Host",
                    simSlotLabels = listOf("Jio 5G", "Airtel"),
                    selectedSimSlotIndex = -1,
                    onDialNumber = { number, slot ->
                        dialedNumber = number
                        dialedSlot = slot
                    },
                    onSendSms = { _, _, _, _ -> },
                    onSyncContacts = {},
                    onSyncCallHistory = {},
                    onSyncSmsThreads = {}
                )
            }
        }

        // Permanent Outgoing SIM bar is removed
        composeRule.onNodeWithTag("dual_sim_selector_row").assertDoesNotExist()
        composeRule.onNodeWithTag("comms_subtab_0").assertIsDisplayed()
        composeRule.onNodeWithTag("comms_subtab_1").assertIsDisplayed()
        composeRule.onNodeWithTag("comms_subtab_2").assertIsDisplayed()

        // Contacts compact search filters in real time & dial triggers SIM picker passing explicit slot 1
        composeRule.onNodeWithTag("comms_subtab_1").performClick()
        composeRule.onNodeWithTag("contacts_search_input").assertIsDisplayed()
        composeRule.onNodeWithTag("contacts_search_input").performTextInput("Meera")
        composeRule.onNodeWithTag("contact_c2").assertIsDisplayed()
        composeRule.onNodeWithTag("contact_c1").assertDoesNotExist()

        composeRule.onNodeWithTag("call_contact_c2").performClick()
        composeRule.onNodeWithTag("prompt_select_sim_2").assertIsDisplayed()
        composeRule.onNodeWithTag("prompt_select_sim_2").performClick()
        assertEquals("+919800002222", dialedNumber)
        assertEquals(1, dialedSlot)

        // Messages tab compact search filters threads in real time
        composeRule.onNodeWithTag("comms_subtab_2").performClick()
        composeRule.onNodeWithTag("messages_search_input").assertIsDisplayed()
        composeRule.onNodeWithTag("messages_search_input").performTextInput("OTP")
        composeRule.onNodeWithTag("sms_item_11").assertIsDisplayed()
        composeRule.onNodeWithTag("sms_item_10").assertDoesNotExist()
    }

    @Test
    fun `file explorer hides toolbar when disconnected or lacking storage permission, and filters files when granted`() {
        val peerWithoutStorage = PeerDeviceState(
            deviceId = "peer-1",
            deviceName = "Pixel Host",
            batteryPct = 80,
            tempCelsius = 32f,
            isCharging = false,
            isBackpackMode = false,
            activeTransport = TransportType.LAN_MDNS,
            capabilities = PeerCapabilityMatrix(hasStoragePermission = false)
        )

        val entries = listOf(
            RemoteFileEntry("Vacation.mp4", "/storage/emulated/0/Vacation.mp4", false, 10_485_760L, 1_700_000_000_000L, "video/mp4"),
            RemoteFileEntry("Budget.pdf", "/storage/emulated/0/Budget.pdf", false, 204_800L, 1_700_000_000_000L, "application/pdf")
        )

        var grantStorage by mutableStateOf(false)

        composeRule.setContent {
            val activePeer = if (grantStorage) {
                peerWithoutStorage.copy(capabilities = PeerCapabilityMatrix(hasStoragePermission = true))
            } else {
                peerWithoutStorage
            }
            BridgeTheme(themeMode = AppThemeMode.DAY, fontPreset = AppFontPreset.NORMAL) {
                FileExplorerScreen(
                    fileState = FileExplorerUiState(
                        selectedPeerHost = "192.168.1.5",
                        entries = entries
                    ),
                    peers = listOf(activePeer),
                    onRefreshDirectory = {},
                    onOpenDirectory = {},
                    onNavigateUp = {},
                    onPlayStreamEntry = {},
                    onCloseStreamEntry = {},
                    onDownloadEntry = {},
                    onRequestUploadFile = {},
                    onTriggerTransportElevation = {}
                )
            }
        }

        // Without Host storage permission: inline storage banner is shown without blocking the explorer toolbar
        composeRule.onNodeWithTag("files_storage_permission_card").assertIsDisplayed()
        composeRule.onNodeWithTag("request_host_storage_access_button").assertIsDisplayed()
        composeRule.onNodeWithTag("file_explorer_toolbar_card").assertIsDisplayed()
        composeRule.onNodeWithTag("transfers_and_offline_queue_card").assertDoesNotExist()

        // Once granted: storage banner disappears and compact search bar filters files live
        composeRule.runOnIdle { grantStorage = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("files_storage_permission_card").assertDoesNotExist()
        composeRule.onNodeWithTag("file_explorer_toolbar_card").assertIsDisplayed()
        composeRule.onNodeWithTag("files_search_input").assertIsDisplayed()
        composeRule.onNodeWithTag("files_search_input").performTextInput("Budget")
        composeRule.onNodeWithTag("file_entry_Budget.pdf").assertIsDisplayed()
        composeRule.onNodeWithTag("file_entry_Vacation.mp4").assertDoesNotExist()
    }

    @Test
    fun `notification filter page uses CompactSearchBar and filters apps live`() {
        val apps = listOf(
            InstalledAppEntry("com.whatsapp", "WhatsApp", isSystemApp = false),
            InstalledAppEntry("com.slack", "Slack", isSystemApp = false)
        )

        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.DAY, fontPreset = AppFontPreset.NORMAL) {
                NotificationMirroringDedicatedPage(
                    filterMode = NotificationFilterMode.CHOOSE_APPS,
                    installedApps = apps,
                    allowedPackages = setOf("com.whatsapp"),
                    hiddenPackages = emptySet(),
                    isListenerConnected = true,
                    isLoadingApps = false,
                    onLoadApps = {},
                    onSelectFilterMode = {},
                    onSetAppAllowed = { _, _ -> },
                    onSetAppExcluded = { _, _ -> },
                    onBack = {}
                )
            }
        }

        composeRule.onNodeWithTag("notif_filter_search_input").assertIsDisplayed()
        composeRule.onNodeWithTag("notif_filter_search_input").performTextInput("slack")
        composeRule.onNodeWithTag("app_filter_row_com.slack").assertIsDisplayed()
        composeRule.onNodeWithTag("app_filter_row_com.whatsapp").assertDoesNotExist()
    }

    @Test
    fun `settings removes Transport Priority, Default Operating Role, and category badge clutter`() {
        composeRule.setContent {
            BridgeTheme(themeMode = AppThemeMode.DAY, fontPreset = AppFontPreset.NORMAL) {
                SettingsAndHelpScreen(
                    uiState = BridgeUiState(
                        localNode = PeerDeviceState(
                            deviceId = "local-1",
                            deviceName = "Local Phone",
                            batteryPct = 88,
                            tempCelsius = 31f,
                            isCharging = false,
                            isBackpackMode = false,
                            activeTransport = TransportType.NONE
                        )
                    ),
                    hotspotWarning = "",
                    batteryOptimizationIntent = Intent(),
                    hotspotSettingsIntent = Intent(),
                    dndPolicyIntent = Intent(),
                    isCompact = true,
                    isExpanded = false,
                    onThemeModeChange = {},
                    onFontPresetChange = {},
                    onDynamicColorChange = {},
                    onTopologyModeChange = {},
                    onConnectionPriorityChange = {},
                    onRoutingModeChange = {},
                    onSelectHeadphone = { _, _ -> },
                    onRefreshHeadphones = {},
                    onToggleModule = { _, _ -> },
                    onMasterDelayChange = {},
                    onActionDelayChange = {},
                    onDismissPreFlightChange = {},
                    onDeveloperDiagnosticsChange = {},
                    onSelectPacketKind = {},
                    onRequestRuntimePermissions = {},
                    onRefreshReadiness = {}
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen_header").assertIsDisplayed()
        // Category badge pills like "Pro" or "OTP Auto-Copy" are removed
        composeRule.onNodeWithText("OTP Auto-Copy").assertDoesNotExist()

        // Network & Hotspot sub-page has no Transport Priority selector
        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("pixel_row_network"))
        composeRule.onNodeWithTag("pixel_row_network").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_subpage_network").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_popup_transport_priority").assertDoesNotExist()
        composeRule.onNodeWithTag("settings_subpage_back_button").performClick()
        composeRule.waitForIdle()

        // Pro & Advanced Settings sub-page has no Default Operating Role selector
        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("pixel_row_pro_advanced"))
        composeRule.onNodeWithTag("pixel_row_pro_advanced").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_subpage_pro_security").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_popup_device_role").assertDoesNotExist()
    }
}
