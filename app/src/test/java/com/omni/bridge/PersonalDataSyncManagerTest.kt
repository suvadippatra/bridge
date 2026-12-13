package com.omni.bridge

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PersonalDataSyncManagerTest {

    @Test
    fun `otp regex extractor parses 4 to 8 digit bank and login codes cleanly`() {
        val bankOtp = PersonalDataSyncManager.extractOtpCode(
            "482910 is your OTP for INR 2,499 transaction at Amazon."
        )
        assertEquals("482910", bankOtp)

        val loginOtp = PersonalDataSyncManager.extractOtpCode(
            "Use verification code 84291234 to login."
        )
        assertEquals("84291234", loginOtp)
    }

    @Test
    fun `incoming sms immediately broadcasts SmsSyncPacket and Copy OTP notification writes clipboard`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val sentPackets = mutableListOf<ControlPacket>()
        val manager = PersonalDataSyncManager(app) { pkt ->
            sentPackets.add(pkt)
            true
        }
        assertFalse(manager.state.value.isSmsSyncEnabled)
        manager.setSmsSyncEnabled(true)

        val otp = manager.onIncomingSmsCaptured(
            sender = "SBIINB",
            body = "Your One Time Password (OTP) is 915204 for NetBanking login.",
            timestampMs = 1_700_000_000_000L
        )
        assertNotNull(otp)
        assertEquals("915204", otp!!.code)

        val smsSync = sentPackets.filterIsInstance<ControlPacket.SmsSyncPacket>().firstOrNull()
        assertNotNull(smsSync)
        assertEquals("915204", smsSync!!.incomingOtp?.code)

        // Secondary device receives SmsSyncPacket -> posts high-priority notification with Copy OTP
        val secondary = PersonalDataSyncManager(app) { true }
        secondary.setSmsSyncEnabled(true)
        secondary.onRemoteSmsSyncReceived(smsSync)

        val notifManager = app.getSystemService(NotificationManager::class.java)
        val shadowNotifMgr = shadowOf(notifManager)
        val posted = shadowNotifMgr.allNotifications.firstOrNull {
            it.actions?.any { action -> action.title?.toString()?.contains("Copy OTP") == true } == true
        }
        assertNotNull(posted)
        assertEquals(android.app.Notification.VISIBILITY_PRIVATE, posted!!.visibility)
        assertNotNull("OTP notification must provide a redacted lock-screen publicVersion", posted.publicVersion)
        val publicText = posted.publicVersion.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
        val publicTitle = posted.publicVersion.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()
        assertFalse("Redacted lock-screen notification must not leak OTP code", publicText.contains("915204") || publicTitle.contains("915204"))

        // Trigger OtpActionReceiver -> places OTP code onto ClipboardManager
        val copyIntent = Intent(app, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_COPY_OTP
            putExtra(OtpActionReceiver.EXTRA_OTP_CODE, "915204")
        }
        OtpActionReceiver().onReceive(app, copyIntent)

        val clipboard = app.getSystemService(ClipboardManager::class.java)
        assertEquals("915204", clipboard?.primaryClip?.getItemAt(0)?.text?.toString())

        manager.destroy()
        secondary.destroy()
    }

    @Test
    fun `companion role sends DataSyncRequestPacket and host responds with contacts, call logs, and full thread messages`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_SMS
        )

        val contactsCursor = MatrixCursor(
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
            )
        ).apply {
            addRow(arrayOf("10", "Ananya Rao", "+919876500001", null))
            addRow(arrayOf("11", "Vikram Singh", "+919876500002", null))
        }

        val callLogCursor = MatrixCursor(
            arrayOf(
                CallLog.Calls._ID,
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION
            )
        ).apply {
            for (i in 1..120) {
                val type = when (i % 3) {
                    0 -> CallLog.Calls.INCOMING_TYPE
                    1 -> CallLog.Calls.OUTGOING_TYPE
                    else -> CallLog.Calls.MISSED_TYPE
                }
                addRow(arrayOf(i.toLong(), "+919800000$i", "Caller $i", type, 1_700_000_000_000L + i, 45L))
            }
        }

        val smsCursor = MatrixCursor(
            arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.TYPE,
                Telephony.Sms.READ
            )
        ).apply {
            addRow(arrayOf(2L, 77L, "+919876500001", "Picking you up now", 1_700_000_006_000L, Telephony.Sms.MESSAGE_TYPE_SENT, 1))
            addRow(arrayOf(1L, 77L, "+919876500001", "Reached metro station", 1_700_000_005_000L, Telephony.Sms.MESSAGE_TYPE_INBOX, 0))
        }

        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
            ContactsContract.AUTHORITY,
            CursorContentProvider(contactsCursor)
        )
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
            CallLog.AUTHORITY,
            CursorContentProvider(callLogCursor)
        )
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
            Telephony.Sms.CONTENT_URI.authority!!,
            CursorContentProvider(smsCursor)
        )

        val companionOutbox = mutableListOf<ControlPacket>()
        val companionManager = PersonalDataSyncManager(app) { pkt ->
            companionOutbox.add(pkt)
            true
        }

        // 1. On Companion (isHubRole == false), tapping Refresh on Contacts, Call History, SMS, or Thread sends DataSyncRequestPacket
        assertTrue(companionManager.syncOrRequestContacts(isHubRole = false))
        val contactsReq = companionOutbox.last() as ControlPacket.DataSyncRequest
        assertTrue(contactsReq.requestContacts)
        assertFalse(contactsReq.requestCallLogs)
        assertFalse(contactsReq.requestSms)

        assertTrue(companionManager.syncOrRequestCallHistory(isHubRole = false))
        val callsReq = companionOutbox.last() as ControlPacket.DataSyncRequest
        assertFalse(callsReq.requestContacts)
        assertTrue(callsReq.requestCallLogs)

        assertTrue(companionManager.syncOrRequestSmsThreads(isHubRole = false))
        val smsReq = companionOutbox.last() as ControlPacket.DataSyncRequest
        assertTrue(smsReq.requestSms)

        companionManager.loadOrRequestThreadMessages(threadId = 77L, address = "+919876500001", isHubRole = false)
        val threadReq = companionOutbox.last() as ControlPacket.DataSyncRequest
        assertEquals(DataSyncScope.GET_THREAD_MESSAGES, threadReq.scope)
        assertEquals(77L, threadReq.threadId)

        // 2. On SIM Host (isHubRole == true), syncing or handling DataSyncRequest queries ContentResolver and responds
        val hostOutbox = mutableListOf<ControlPacket>()
        val hostManager = PersonalDataSyncManager(app) { pkt ->
            hostOutbox.add(pkt)
            true
        }

        val contacts = hostManager.syncContactsToPeers()
        assertEquals(2, contacts.size)
        assertEquals(1, hostOutbox.filterIsInstance<ControlPacket.ContactsSyncPacket>().size)

        val history = hostManager.syncCallHistoryToPeers()
        assertEquals(PersonalDataSyncManager.DEFAULT_PAGE_SIZE, history.size)
        assertTrue(hostManager.state.value.hasMoreCallHistory)
        assertEquals(CallLogEntryType.OUTGOING, history.first().callType)

        hostManager.loadNextPage(DataSyncScope.CALL_HISTORY, isHubRole = true)
        val pageDeadline = System.currentTimeMillis() + 2_000L
        while (hostManager.state.value.callHistory.size < PersonalDataSyncManager.DEFAULT_PAGE_SIZE * 2 &&
            System.currentTimeMillis() < pageDeadline
        ) {
            Thread.sleep(20L)
        }
        assertEquals(PersonalDataSyncManager.DEFAULT_PAGE_SIZE * 2, hostManager.state.value.callHistory.size)

        val threadMessages = hostManager.loadOrRequestThreadMessages(threadId = 77L, isHubRole = true)
        assertEquals(2, threadMessages.size)
        assertEquals("Reached metro station", threadMessages.first().body)
        assertEquals("Picking you up now", threadMessages.last().body)

        val smsSyncPacket = hostOutbox.filterIsInstance<ControlPacket.SmsSyncPacket>().last()
        companionManager.setSmsSyncEnabled(true)
        companionManager.onRemoteSmsSyncReceived(smsSyncPacket)
        assertEquals(2, companionManager.state.value.activeThreadMessages.size)

        companionManager.destroy()
        hostManager.destroy()
    }

    @Test
    fun `new personal data control packets serialize cleanly`() {
        val packets = listOf<ControlPacket>(
            ControlPacket.ContactsSyncPacket(
                contacts = listOf(SyncedContactEntry("1", "Dev", "+911234567890")),
                syncedAtMs = 100L
            ),
            ControlPacket.CallHistorySyncPacket(
                entries = listOf(CallLogRecord(1L, "+911234567890", "Dev", CallLogEntryType.MISSED, 200L, 0L)),
                syncedAtMs = 200L
            ),
            ControlPacket.SendSmsCommand("+911234567890", "Hello", 5L, "req-1"),
            DataSyncRequestPacket(
                scope = DataSyncScope.GET_THREAD_MESSAGES,
                requestContacts = false,
                requestCallLogs = false,
                requestSms = true,
                threadId = 77L,
                requestedAtMs = 300L
            )
        )
        packets.forEach { pkt ->
            val json = PacketCodec.encodePacket(pkt)
            assertEquals(pkt, PacketCodec.decodePacket(json))
        }
    }

    @Test
    fun `sent sms cache merges immediately and delta pagination appends pages per peer`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val sentPackets = mutableListOf<ControlPacket>()
        val manager = PersonalDataSyncManager(app) { pkt ->
            sentPackets.add(pkt)
            true
        }

        // Record sent SMS before ContentResolver indexes it -> merges immediately into thread
        val now = 1_700_100_000_000L
        manager.recordSentSmsInCache(
            recipient = "+919876543210",
            body = "Sending via Bridge",
            threadId = 99L,
            requestId = "req-cache-1",
            timestampMs = now
        )
        val mergedMessages = manager.mergeSentSmsCacheIntoThreadMessages(
            threadId = 99L,
            providerMessages = listOf(
                SmsMessageEntry(1L, "+919876543210", "Previous message", now - 5_000L, isOutgoing = false)
            ),
            threadAddress = "+919876543210"
        )
        assertEquals(2, mergedMessages.size)
        assertEquals("Sending via Bridge", mergedMessages.last().body)

        // Dedup check: if system provider already wrote the same outgoing message within 60s, don't duplicate
        val dedupedMessages = manager.mergeSentSmsCacheIntoThreadMessages(
            threadId = 99L,
            providerMessages = mergedMessages,
            threadAddress = "+919876543210"
        )
        assertEquals(2, dedupedMessages.size)

        // Per-peer snapshot & paginated Contacts append
        manager.setActivePeerId("peer-alpha")
        manager.onRemoteContactsReceived(
            ControlPacket.ContactsSyncPacket(
                contacts = listOf(SyncedContactEntry("c1", "Alice", "+91111")),
                syncedAtMs = now,
                pageOffset = 0,
                hasMore = true
            )
        )
        assertTrue(manager.state.value.hasMoreContacts)
        assertTrue(manager.loadNextPage(DataSyncScope.CONTACTS, isHubRole = false))
        val deltaReq = sentPackets.filterIsInstance<ControlPacket.DeltaSyncRequestPacket>().last()
        assertEquals(1, deltaReq.pageOffset)
        assertEquals(PersonalDataSyncManager.DEFAULT_PAGE_SIZE, deltaReq.pageSize)

        manager.onRemoteContactsReceived(
            ControlPacket.ContactsSyncPacket(
                contacts = listOf(SyncedContactEntry("c2", "Bob", "+91222")),
                syncedAtMs = now + 10L,
                pageOffset = 1,
                hasMore = false
            )
        )
        assertEquals(2, manager.state.value.contacts.size)
        assertFalse(manager.state.value.hasMoreContacts)

        manager.destroy()
    }

    @Test
    fun `otp extractor accepts 202451 with otp keywords and rejects year 2026 and rupee 2025`() {
        val otp202451 = PersonalDataSyncManager.extractOtpCode(
            "Your OTP is 202451 to verify your Bridge login."
        )
        assertEquals("202451", otp202451)

        val yearOnly = PersonalDataSyncManager.extractOtpCode(
            "Your verification certificate is valid for year 2026."
        )
        assertNull(yearOnly)

        val currencyOnly = PersonalDataSyncManager.extractOtpCode(
            "Transaction alert: ₹2025 debited from your bank account."
        )
        assertNull(currencyOnly)
    }

    @Test
    fun `perPeerSnapshots isolates peerA and peerB without clobbering primary`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = PersonalDataSyncManager(app) { true }
        val now = 1_700_200_000_000L

        manager.setActivePeerId("primary")
        manager.onRemoteContactsReceived(
            ControlPacket.ContactsSyncPacket(
                contacts = listOf(SyncedContactEntry("p1", "Primary Contact", "+910000000001")),
                syncedAtMs = now,
                sourceDeviceId = "primary"
            )
        )

        manager.onRemoteContactsReceived(
            ControlPacket.ContactsSyncPacket(
                contacts = listOf(SyncedContactEntry("a1", "Peer A Contact", "+911111111111")),
                syncedAtMs = now + 10L,
                sourceDeviceId = "peerA"
            )
        )

        manager.onRemoteContactsReceived(
            ControlPacket.ContactsSyncPacket(
                contacts = listOf(SyncedContactEntry("b1", "Peer B Contact", "+912222222222")),
                syncedAtMs = now + 20L,
                sourceDeviceId = "peerB"
            )
        )

        manager.setActivePeerId("peerA")
        assertEquals("peerA", manager.state.value.activePeerId)
        assertEquals(listOf("Peer A Contact"), manager.state.value.contacts.map { it.displayName })

        manager.setActivePeerId("peerB")
        assertEquals("peerB", manager.state.value.activePeerId)
        assertEquals(listOf("Peer B Contact"), manager.state.value.contacts.map { it.displayName })

        manager.setActivePeerId("primary")
        assertEquals("primary", manager.state.value.activePeerId)
        assertEquals(listOf("Primary Contact"), manager.state.value.contacts.map { it.displayName })

        manager.destroy()
    }

    private class CursorContentProvider(private val cursor: Cursor) : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            if (cursor is MatrixCursor) {
                cursor.moveToPosition(-1)
            }
            return cursor
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
