package com.omni.bridge

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackpackAndPowerManagerTest {

    @Test
    fun `symmetric backpack mode and remote ModeToggleCommand sync state and modules`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sentPackets = mutableListOf<ControlPacket>()
        val manager = BackpackAndPowerManager(
            context = ctx,
            localDeviceId = "node-host",
            onSendPacket = { sentPackets.add(it) }
        )

        manager.setBackpackMode(enabled = true, broadcastToPeers = true)
        assertTrue(manager.state.value.isBackpackMode)
        assertTrue(manager.state.value.isSpeakerMuted)
        assertEquals(1, sentPackets.size)

        manager.applyRemoteModeCommand(
            ControlPacket.ModeToggleCommand(
                targetDeviceId = "node-host",
                enableBackpackMode = false,
                moduleToggles = mapOf(
                    BridgeModuleKeys.TRUECALLER_SCRAPER to true,
                    BridgeModuleKeys.SINGLE_HEADPHONE_BYPASS to true
                )
            )
        )
        assertFalse(manager.state.value.isBackpackMode)
        assertFalse(manager.state.value.isSpeakerMuted)
        assertTrue(manager.state.value.modules.isTruecallerScraperEnabled)
        assertTrue(manager.state.value.modules.isSingleHeadphoneBypassEnabled)
        assertTrue(AutoBypassAccessibilityService.isTruecallerScraperEnabled.value)
    }

    @Test
    fun `thermal watchdog sends overheat alert at unified 42C threshold`() {
        assertEquals(42.0f, BackpackAndPowerManager.OVERHEAT_THRESHOLD_CELSIUS, 0.001f)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sentPackets = mutableListOf<ControlPacket>()
        val manager = BackpackAndPowerManager(
            context = ctx,
            localDeviceId = "node-host",
            onSendPacket = { sentPackets.add(it) }
        )
        manager.startWatchdogs()

        // Below 42.0°C -> no overheat alert
        ctx.sendBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                putExtra(BatteryManager.EXTRA_LEVEL, 75)
                putExtra(BatteryManager.EXTRA_SCALE, 100)
                putExtra(BatteryManager.EXTRA_TEMPERATURE, 419) // 41.9°C < 42.0°C
            }
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(sentPackets.filterIsInstance<ControlPacket.SystemAlertPacket>().isEmpty())
        assertFalse(manager.state.value.batteryThermal.isOverheating)

        // At 42.0°C -> triggers unified overheat alert
        ctx.sendBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                putExtra(BatteryManager.EXTRA_LEVEL, 72)
                putExtra(BatteryManager.EXTRA_SCALE, 100)
                putExtra(BatteryManager.EXTRA_TEMPERATURE, 420) // 42.0°C == OVERHEAT_THRESHOLD_CELSIUS
            }
        )
        shadowOf(Looper.getMainLooper()).idle()

        val alert = sentPackets.filterIsInstance<ControlPacket.SystemAlertPacket>().firstOrNull()
        assertEquals(AlertCategory.THERMAL_OVERHEAT, alert?.category)
        assertEquals(42.0f, alert?.tempCelsius ?: 0f, 0.05f)
        assertTrue(manager.state.value.batteryThermal.isOverheating)
        manager.stopWatchdogs()
    }

    @Test
    fun `readiness intents target battery optimization and hotspot settings`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val manager = BackpackAndPowerManager(
            context = ctx,
            localDeviceId = "node-host",
            onSendPacket = {}
        )

        assertEquals(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            manager.buildIgnoreBatteryOptimizationsIntent().action
        )
        assertEquals(
            Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
            manager.buildNotificationPolicySettingsIntent().action
        )
        assertTrue(manager.getHotspotAutoOffWarningText().contains("Turn off hotspot automatically"))
    }

    @Test
    fun `speaker firewall toggle disables and re-arms speaker mute inside backpack mode`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val manager = BackpackAndPowerManager(
            context = ctx,
            localDeviceId = "node-host",
            onSendPacket = {}
        )

        manager.setBackpackMode(enabled = true, broadcastToPeers = false)
        assertTrue(manager.state.value.isSpeakerMuted)

        manager.setSpeakerFirewallEnabled(false)
        assertFalse(manager.state.value.isSpeakerFirewallEnabled)
        assertFalse(manager.state.value.isSpeakerMuted)

        manager.setSpeakerFirewallEnabled(true)
        assertTrue(manager.state.value.isSpeakerFirewallEnabled)
        assertTrue(manager.state.value.isSpeakerMuted)
    }

    @Test
    fun `idle power controller scales heartbeat to 15s standby and 45s eco sleep in 6hr backpack mode`() {
        val controller = com.omni.bridge.transport.IdlePowerStateController()
        val t0 = System.currentTimeMillis()

        val active = controller.evaluatePowerState(
            batteryPct = 85,
            tempCelsius = 31.0f,
            isBackpackMode = true,
            hasActiveTransfersOrStreams = true,
            nowEpochMs = t0
        )
        assertEquals(com.omni.bridge.transport.PowerTierState.ACTIVE, active.tier)
        assertEquals(10_000L, active.heartbeatIntervalMs)
        assertFalse(active.isIdleEcoMode)

        val standby = controller.evaluatePowerState(
            batteryPct = 82,
            tempCelsius = 31.0f,
            isBackpackMode = true,
            hasActiveTransfersOrStreams = false,
            nowEpochMs = t0 + 5 * 60 * 1000L
        )
        assertEquals(com.omni.bridge.transport.PowerTierState.STANDBY, standby.tier)
        assertEquals(90_000L, standby.heartbeatIntervalMs)
        assertTrue(standby.isIdleEcoMode)
        assertFalse(standby.isWifiRadioThrottled)

        val normalStandby = controller.evaluatePowerState(
            batteryPct = 82,
            tempCelsius = 31.0f,
            isBackpackMode = false,
            hasActiveTransfersOrStreams = false,
            nowEpochMs = t0 + 5 * 60 * 1000L
        )
        assertEquals(com.omni.bridge.transport.PowerTierState.STANDBY, normalStandby.tier)
        assertEquals(45_000L, normalStandby.heartbeatIntervalMs)

        val dormant = controller.evaluatePowerState(
            batteryPct = 78,
            tempCelsius = 31.0f,
            isBackpackMode = true,
            hasActiveTransfersOrStreams = false,
            nowEpochMs = t0 + 15 * 60 * 1000L
        )
        assertEquals(com.omni.bridge.transport.PowerTierState.DEEP_DORMANT, dormant.tier)
        assertEquals(90_000L, dormant.heartbeatIntervalMs)
        assertTrue(dormant.isIdleEcoMode)
        assertTrue(dormant.statusNote.contains("Backpack Eco Sleep"))

        val overheat = controller.evaluatePowerState(
            batteryPct = 75,
            tempCelsius = 42.5f,
            isBackpackMode = true,
            hasActiveTransfersOrStreams = false,
            nowEpochMs = t0 + 16 * 60 * 1000L
        )
        assertTrue(overheat.isThermalThrottled)
        assertTrue(overheat.isWifiRadioThrottled)
    }

    @Test
    fun `permission requirement checker lists all settings capabilities and per-capability runtime permissions`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val caps = com.omni.bridge.ui.onboarding.PermissionRequirementChecker.buildCapabilityStatusList(ctx)
        val capIds = caps.map { it.id }.toSet()

        assertTrue(capIds.contains("battery_opt"))
        assertTrue(capIds.contains("bt_wifi_runtime"))
        assertTrue(capIds.contains("calls_sms_runtime"))
        assertTrue(capIds.contains("all_files"))
        assertTrue(capIds.contains("mic_camera_runtime"))
        assertTrue(capIds.contains("notif_listener"))
        assertTrue(capIds.contains("dnd_policy"))
        assertTrue(capIds.contains("accessibility"))
        assertTrue(capIds.contains("default_dialer"))

        val micCamPerms = com.omni.bridge.ui.onboarding.PermissionRequirementChecker
            .getMissingRuntimePermissionsForCapability(ctx, "mic_camera_runtime")
        assertTrue(micCamPerms.contains(android.Manifest.permission.RECORD_AUDIO))
        assertTrue(micCamPerms.contains(android.Manifest.permission.CAMERA))

        val callsSmsPerms = com.omni.bridge.ui.onboarding.PermissionRequirementChecker
            .getMissingRuntimePermissionsForCapability(ctx, "calls_sms_runtime")
        assertTrue(callsSmsPerms.contains(android.Manifest.permission.CALL_PHONE))
        assertTrue(callsSmsPerms.contains(android.Manifest.permission.READ_SMS))
    }

    @Test
    fun `power task gate monitor enforces ultra-low battery, doze, and low-ram gates`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val monitor = com.omni.bridge.power.PowerTaskGateMonitor(ctx)

        assertEquals(10, com.omni.bridge.power.PowerTaskGateMonitor.CRITICAL_BATTERY_GATE_PCT)

        // 15% not charging -> low battery gated, not ultra-low
        val lowState = monitor.evaluatePowerGate(
            batteryPct = 15,
            isCharging = false,
            isSystemPowerSaveMode = false,
            isDeviceIdleMode = false,
            isLowRamDevice = false
        )
        assertTrue(lowState.isLowBatteryGated)
        assertFalse(lowState.isUltraLowBattery)
        assertFalse(lowState.allowClipboardAutoPoll)
        assertTrue(lowState.allowHeavyMediaStreaming)

        // 10% not charging -> ultra-low battery gated
        val ultraLowState = monitor.evaluatePowerGate(
            batteryPct = 10,
            isCharging = false,
            isSystemPowerSaveMode = false,
            isDeviceIdleMode = false,
            isLowRamDevice = false
        )
        assertTrue(ultraLowState.isLowBatteryGated)
        assertTrue(ultraLowState.isUltraLowBattery)
        assertFalse(ultraLowState.allowHeavyMediaStreaming)
        assertTrue(monitor.shouldPauseNonCriticalSync())

        // 8% while charging -> not gated
        val chargingState = monitor.evaluatePowerGate(
            batteryPct = 8,
            isCharging = true,
            isSystemPowerSaveMode = false,
            isDeviceIdleMode = false,
            isLowRamDevice = false
        )
        assertFalse(chargingState.isLowBatteryGated)
        assertFalse(chargingState.isUltraLowBattery)
        assertTrue(chargingState.allowHeavyMediaStreaming)

        // Doze active at 80% -> gated
        val dozeState = monitor.evaluatePowerGate(
            batteryPct = 80,
            isCharging = false,
            isSystemPowerSaveMode = false,
            isDeviceIdleMode = true,
            isLowRamDevice = false
        )
        assertTrue(dozeState.isDeviceIdleMode)
        assertTrue(dozeState.isDozeMode)
        assertTrue(dozeState.isLowBatteryGated)
        assertTrue(monitor.shouldPauseNonCriticalSync())

        // Low RAM device at 80% -> disables thumbnail prefetch
        val lowRamState = monitor.evaluatePowerGate(
            batteryPct = 80,
            isCharging = false,
            isSystemPowerSaveMode = false,
            isDeviceIdleMode = false,
            isLowRamDevice = true
        )
        assertTrue(lowRamState.isLowRamDevice)
        assertFalse(lowRamState.allowThumbnailPrefetch)
        assertTrue(lowRamState.allowClipboardAutoPoll)
    }
}

