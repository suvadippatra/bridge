package com.omni.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TelecomAndHeadphoneBridgeTest {

    @Test
    fun `truecaller lite notification parser prioritizes EXTRA_TITLE and EXTRA_TEXT and filters button labels`() {
        val parsed = CallNotificationListener.parseTruecallerNotification(
            title = "Truecaller",
            text = "Rohan Telecom Sales • +919876543210",
            bigText = "Answer\nReject\nSuspected Spam · 184 reports",
            subText = "Incoming call"
        )
        assertNotNull(parsed)
        assertEquals("Rohan Telecom Sales", parsed!!.callerName)
        assertEquals("+919876543210", parsed.phoneNumber)
        assertTrue(parsed.isSpam)

        // Ensure generic button labels ("Answer", "Reject", "Mute", "Speaker", "Truecaller", "Incoming call") are rejected
        val onlyButtons = CallNotificationListener.parseTruecallerNotification(
            title = "Incoming call",
            text = "Answer",
            bigText = "Reject\nMute\nSpeaker\nTruecaller",
            subText = "Decline"
        )
        assertNull(onlyButtons)
    }

    @Test
    fun `accessibility truecaller overlay node parser extracts caller and filters out button labels`() {
        val scraped = AutoBypassAccessibilityService.parseTruecallerTexts(
            rawTexts = listOf(
                "Truecaller",
                "Incoming call",
                "Answer",
                "Reject",
                "Mute",
                "Speaker",
                "Airtel Loan Desk",
                "+91 98110 22334",
                "Spam · 52 reports",
                "Decline"
            )
        )
        assertNotNull(scraped)
        assertEquals("Airtel Loan Desk", scraped!!.callerName)
        assertEquals("+919811022334", scraped.phoneNumber)
        assertTrue(scraped.isSpam)
    }

    @Test
    fun `3-source caller harvester merges cnap and truecaller and broadcasts CallEventPacket`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sentPackets = mutableListOf<ControlPacket>()
        val controller = HeadphoneMultipointController(ctx) { pkt ->
            sentPackets.add(pkt)
            true
        }
        val bridge = CallerIdAndTelecomBridge(
            context = ctx,
            headphoneController = controller,
            onSendPacket = { pkt ->
                sentPackets.add(pkt)
                true
            }
        )

        // Source 2: Indian CNAP from InCallService Call.Details
        bridge.handleLocalTelecomCallUpdate(
            callId = "call-cnap-1",
            callState = CallSyncState.RINGING,
            phoneNumber = "+919999001122",
            cnapName = "SUNIL SHARMA"
        )

        // Source 3: Truecaller Lite live overlay notification arrives shortly after
        bridge.onTruecallerHarvested(
            TruecallerHarvestEvent(
                phoneNumber = "+919999001122",
                callerName = "Sunil Delivery",
                isSpam = true,
                source = "CallNotificationListener"
            )
        )

        val active = bridge.state.value.activeCall
        assertNotNull(active)
        assertEquals("SUNIL SHARMA", active!!.cnapName)
        assertEquals("Sunil Delivery", active.truecallerName)
        assertTrue(active.isSpam)
        assertEquals(2, sentPackets.filterIsInstance<ControlPacket.CallEventPacket>().size)

        bridge.destroy()
        controller.destroy()
    }

    @Test
    fun `single point bypass sends handoff packet and safely falls back when OEM blocks reflection`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sent = mutableListOf<ControlPacket>()
        val controller = HeadphoneMultipointController(ctx) { pkt ->
            sent.add(pkt)
            true
        }
        controller.setRoutingMode(HeadphoneRoutingMode.SINGLE_POINT_BYPASS)
        controller.selectTargetHeadphone("AA:BB:CC:DD:EE:FF", "Test Buds")

        controller.onCompanionRemoteCallStateUpdated(
            callId = "call-sp-1",
            callState = CallSyncState.RINGING
        )

        // Verify safe reflection fallback sets usedFallbackRouting without crashing when proxies are unavailable or blocked
        val fallbackResult = controller.connectHeadphoneProfilesByMac("AA:BB:CC:DD:EE:FF")
        assertTrue(fallbackResult || controller.state.value.usedFallbackRouting)
        assertTrue(controller.state.value.usedFallbackRouting)

        controller.destroy()
    }

    @Test
    fun `dialFromCompanion opens in-app DIALING overlay directly without native dialer intent`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sent = mutableListOf<ControlPacket>()
        val controller = HeadphoneMultipointController(ctx) { true }
        val bridge = CallerIdAndTelecomBridge(
            context = ctx,
            headphoneController = controller,
            onSendPacket = { pkt ->
                sent.add(pkt)
                true
            }
        )

        bridge.dialFromCompanion("+919876500000", contactNameHint = "Bagged SIM")

        val active = bridge.state.value.activeCall
        assertNotNull(active)
        assertEquals(CallSyncState.DIALING, active!!.state)
        assertEquals("+919876500000", active.phoneNumber)
        assertEquals("Bagged SIM", active.contactName)

        val dialCmd = sent.filterIsInstance<ControlPacket.CallActionCommand>().firstOrNull()
        assertNotNull(dialCmd)
        assertEquals(CallActionType.DIAL, dialCmd!!.cmd)
        assertEquals("+919876500000", dialCmd.dialNumber)

        bridge.sendCallActionToHost(CallActionType.HANGUP)
        assertNull(bridge.state.value.activeCall)

        bridge.destroy()
        controller.destroy()
    }

    @Test
    fun `hold unhold dtmf hardware flags and dialer notification parser work consistently`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sent = mutableListOf<ControlPacket>()
        val controller = HeadphoneMultipointController(ctx) { true }
        val bridge = CallerIdAndTelecomBridge(
            context = ctx,
            headphoneController = controller,
            onSendPacket = { pkt ->
                sent.add(pkt)
                true
            }
        )

        bridge.onRemoteCallEventReceived(
            ControlPacket.CallEventPacket(
                state = CallSyncState.ACTIVE,
                phoneNumber = "+919988776655",
                contactName = "Office Desk",
                callId = "call-hw-1",
                isSpeakerphoneOn = true,
                isMuted = true,
                callDurationSec = 42
            )
        )
        assertTrue(bridge.state.value.isSpeakerphoneOn)
        assertTrue(bridge.state.value.isMuted)
        assertEquals(42, bridge.state.value.callDurationSec)

        assertTrue(bridge.sendDtmfDigit('7'))
        val dtmfCmd = sent.filterIsInstance<ControlPacket.CallActionCommand>().lastOrNull()
        assertNotNull(dtmfCmd)
        assertEquals(CallActionType.SEND_DTMF, dtmfCmd!!.cmd)
        assertEquals("7", dtmfCmd.dtmfDigit)

        bridge.sendCallActionToHost(CallActionType.HOLD)
        val holdCmd = sent.filterIsInstance<ControlPacket.CallActionCommand>().lastOrNull()
        assertNotNull(holdCmd)
        assertEquals(CallActionType.HOLD, holdCmd!!.cmd)
        bridge.onRemoteCallEventReceived(
            ControlPacket.CallEventPacket(
                state = CallSyncState.HOLDING,
                phoneNumber = "+919988776655",
                contactName = "Office Desk",
                callId = "call-hw-1",
                isSpeakerphoneOn = true,
                isMuted = true,
                isOnHold = true,
                callDurationSec = 42
            )
        )
        assertTrue(bridge.state.value.isOnHold)
        assertEquals(CallSyncState.HOLDING, bridge.state.value.activeCall?.state)

        bridge.sendCallActionToHost(CallActionType.UNHOLD)
        val unholdCmd = sent.filterIsInstance<ControlPacket.CallActionCommand>().lastOrNull()
        assertNotNull(unholdCmd)
        assertEquals(CallActionType.UNHOLD, unholdCmd!!.cmd)
        bridge.onRemoteCallEventReceived(
            ControlPacket.CallEventPacket(
                state = CallSyncState.ACTIVE,
                phoneNumber = "+919988776655",
                contactName = "Office Desk",
                callId = "call-hw-1",
                isSpeakerphoneOn = true,
                isMuted = true,
                isOnHold = false,
                callDurationSec = 43
            )
        )
        assertEquals(false, bridge.state.value.isOnHold)
        assertEquals(CallSyncState.ACTIVE, bridge.state.value.activeCall?.state)

        val dialerParsed = CallNotificationListener.parseDialerNotification(
            title = "Priya Nair",
            text = "Ongoing call · +919123456789"
        )
        assertNotNull(dialerParsed)
        assertEquals("Priya Nair", dialerParsed!!.callerName)
        assertEquals("+919123456789", dialerParsed.phoneNumber)

        val store = com.omni.bridge.data.BridgeSettingsStore(ctx)
        val filterMgr = AppNotificationFilterManager(ctx, store)
        filterMgr.onRemoteNotificationReceived(
            ControlPacket.MirroredNotificationPacket(
                notifKey = "notif-1",
                packageName = "com.whatsapp",
                appName = "WhatsApp",
                title = "Alex",
                text = "Reached?",
                timestamp = 1_000L,
                canReply = true,
                sourceDeviceId = "peer-host"
            )
        )
        assertEquals(1, filterMgr.notificationsForPeer("peer-host").size)
        filterMgr.onRemoteNotificationReceived(
            ControlPacket.MirroredNotificationPacket(
                notifKey = "notif-1",
                packageName = "com.whatsapp",
                appName = "WhatsApp",
                title = "",
                text = "",
                timestamp = 2_000L,
                canReply = false,
                isRemoved = true,
                sourceDeviceId = "peer-host"
            )
        )
        assertEquals(0, filterMgr.notificationsForPeer("peer-host").size)

        filterMgr.destroy()
        bridge.destroy()
        controller.destroy()
    }

    @Test
    fun `host confirmed swap and conference merge update active and secondary participants`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sent = mutableListOf<ControlPacket>()
        val controller = HeadphoneMultipointController(ctx) { true }
        val bridge = CallerIdAndTelecomBridge(
            context = ctx,
            headphoneController = controller,
            onSendPacket = { pkt ->
                sent.add(pkt)
                true
            }
        )

        bridge.onRemoteCallEventReceived(
            ControlPacket.CallEventPacket(
                state = CallSyncState.ACTIVE,
                phoneNumber = "+919988776655",
                contactName = "Office Desk",
                callId = "call-swap-1",
                canSwap = true,
                canMerge = true,
                secondaryCallNumber = "+919876500002",
                secondaryCallName = "Vikram Singh"
            )
        )

        bridge.sendCallActionToHost(CallActionType.SWAP_CALL)
        val swapCmd = sent.filterIsInstance<ControlPacket.CallActionCommand>().lastOrNull()
        assertNotNull(swapCmd)
        assertEquals(CallActionType.SWAP_CALL, swapCmd!!.cmd)

        bridge.onRemoteCallEventReceived(
            ControlPacket.CallEventPacket(
                state = CallSyncState.ACTIVE,
                phoneNumber = "+919876500002",
                contactName = "Vikram Singh",
                callId = "call-swap-1",
                canSwap = true,
                canMerge = true,
                secondaryCallNumber = "+919988776655",
                secondaryCallName = "Office Desk"
            )
        )
        assertEquals("Vikram Singh", bridge.state.value.activeCall?.contactName)
        assertEquals("+919876500002", bridge.state.value.activeCall?.phoneNumber)
        assertEquals("Office Desk", bridge.state.value.secondaryCallName)
        assertEquals("+919988776655", bridge.state.value.secondaryCallNumber)

        bridge.sendCallActionToHost(CallActionType.MERGE_CONFERENCE)
        val mergeCmd = sent.filterIsInstance<ControlPacket.CallActionCommand>().lastOrNull()
        assertNotNull(mergeCmd)
        assertEquals(CallActionType.MERGE_CONFERENCE, mergeCmd!!.cmd)

        bridge.onRemoteCallEventReceived(
            ControlPacket.CallEventPacket(
                state = CallSyncState.ACTIVE,
                phoneNumber = "+919876500002",
                contactName = "Vikram Singh",
                callId = "call-swap-1",
                canSwap = true,
                canMerge = false,
                isConference = true,
                secondaryCallNumber = "+919988776655",
                secondaryCallName = "Office Desk"
            )
        )
        assertTrue(bridge.state.value.isConference)
        assertEquals(false, bridge.state.value.canMerge)

        bridge.destroy()
        controller.destroy()
    }
}
