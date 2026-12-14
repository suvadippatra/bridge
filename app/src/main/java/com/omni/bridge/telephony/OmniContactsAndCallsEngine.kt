package com.omni.bridge.telephony

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.omni.bridge.CallLogEntryType
import com.omni.bridge.CallLogRecord
import com.omni.bridge.ContactMutationOp
import com.omni.bridge.ControlPacket
import com.omni.bridge.SyncedContactEntry
import com.omni.bridge.security.ResourceKind
import com.omni.bridge.security.ResourceTokenSealer
import java.io.ByteArrayOutputStream

data class ActiveSimSlotDescriptor(
    val subscriptionId: Int,
    val slotIndex: Int,
    val carrierName: String,
    val number: String
)

/**
 * Unified Contacts & CallLog engine supporting multi-SIM and
 * Android 8.0/8.1 (SDK 26..27) + Android 9+ (SDK 28..35) adaptive engine modes.
 */
class OmniContactsAndCallsEngine(
    private val context: Context
) {
    companion object {
        private const val TAG = "OmniContactsCalls"
        private const val MAX_INLINE_THUMBNAILS = 30
    }

    fun hasReadContactsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasWriteContactsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasReadCallLogPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasWriteCallLogPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Discovers active SIM slots via SubscriptionManager across Android 8.0..15 (SDK 26..35).
     */
    @SuppressLint("MissingPermission")
    fun loadActiveSimSlots(): List<ActiveSimSlotDescriptor> {
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhoneState) {
            return listOf(ActiveSimSlotDescriptor(subscriptionId = -1, slotIndex = 0, carrierName = "Default SIM", number = ""))
        }
        return runCatching {
            val subManager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            val activeList = subManager?.activeSubscriptionInfoList.orEmpty()
            if (activeList.isEmpty()) {
                listOf(ActiveSimSlotDescriptor(subscriptionId = -1, slotIndex = 0, carrierName = "Default SIM", number = ""))
            } else {
                activeList.map { info ->
                    ActiveSimSlotDescriptor(
                        subscriptionId = info.subscriptionId,
                        slotIndex = info.simSlotIndex,
                        carrierName = (info.displayName?.toString() ?: info.carrierName?.toString() ?: "SIM ${info.simSlotIndex + 1}"),
                        number = info.number ?: ""
                    )
                }
            }
        }.getOrElse {
            listOf(ActiveSimSlotDescriptor(subscriptionId = -1, slotIndex = 0, carrierName = "Default SIM", number = ""))
        }
    }

    /**
     * Paged CallLog reader supporting both:
     * - Android 9+ (SDK >= 28): ContentResolver QUERY_ARG_LIMIT / QUERY_ARG_OFFSET and URI limit/offset params
     * - Android 8.0/8.1 (SDK 26..27): SQL SORT_ORDER "date DESC LIMIT $limit OFFSET $offset" fallback
     */
    @SuppressLint("MissingPermission")
    fun loadPagedCallLogs(
        limit: Int = 120,
        offset: Int = 0
    ): List<CallLogRecord> {
        if (!hasReadCallLogPermission()) return emptyList()

        val logs = mutableListOf<CallLogRecord>()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.PHONE_ACCOUNT_ID
        )

        runCatching {
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val queryArgs = Bundle().apply {
                        putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(CallLog.Calls.DATE))
                        putInt(
                            ContentResolver.QUERY_ARG_SORT_DIRECTION,
                            ContentResolver.QUERY_SORT_DIRECTION_DESCENDING
                        )
                        putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
                        putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
                    }
                    context.contentResolver.query(CallLog.Calls.CONTENT_URI, projection, queryArgs, null)
                } else {
                    val pagedUri = CallLog.Calls.CONTENT_URI.buildUpon()
                        .appendQueryParameter(CallLog.Calls.LIMIT_PARAM_KEY, limit.toString())
                        .appendQueryParameter(CallLog.Calls.OFFSET_PARAM_KEY, offset.toString())
                        .build()
                    context.contentResolver.query(
                        pagedUri,
                        projection,
                        null,
                        null,
                        "${CallLog.Calls.DATE} DESC"
                    )
                }
            } else {
                // Android 8.0 / 8.1 (SDK 26..27) adaptive sortOrder LIMIT / OFFSET
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${CallLog.Calls.DATE} DESC LIMIT $limit OFFSET $offset"
                )
            }

            cursor?.use { c ->
                val idIdx = c.getColumnIndex(CallLog.Calls._ID)
                val numIdx = c.getColumnIndex(CallLog.Calls.NUMBER)
                val nameIdx = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeIdx = c.getColumnIndex(CallLog.Calls.TYPE)
                val dateIdx = c.getColumnIndex(CallLog.Calls.DATE)
                val durIdx = c.getColumnIndex(CallLog.Calls.DURATION)
                val accIdx = c.getColumnIndex(CallLog.Calls.PHONE_ACCOUNT_ID)

                val activeSimSlots = loadActiveSimSlots()
                val subIdToSlot = activeSimSlots
                    .filter { it.subscriptionId >= 0 && it.slotIndex in 0..1 }
                    .associate { it.subscriptionId.toString() to it.slotIndex }

                var count = 0
                while (c.moveToNext() && count < limit) {
                    val id = if (idIdx >= 0) c.getLong(idIdx) else -1L
                    val timestampMs = if (dateIdx >= 0) c.getLong(dateIdx) else 0L
                    if (id <= 0L || timestampMs <= 0L) continue

                    val number = (if (numIdx >= 0) c.getString(numIdx) else null)?.ifBlank { "Unknown" } ?: "Unknown"
                    val cachedName = (if (nameIdx >= 0) c.getString(nameIdx) else null)?.takeIf { it.isNotBlank() }
                    val rawType = if (typeIdx >= 0) c.getInt(typeIdx) else CallLog.Calls.INCOMING_TYPE
                    val durationSec = (if (durIdx >= 0) c.getLong(durIdx) else 0L).coerceAtLeast(0L)
                    val accountId = (if (accIdx >= 0) c.getString(accIdx) else null)?.trim()?.takeIf { it.isNotBlank() }

                    val resolvedSimSlot = when {
                        accountId == null -> -1
                        subIdToSlot.containsKey(accountId) -> subIdToSlot.getValue(accountId)
                        else -> -1
                    }

                    val mappedType = when (rawType) {
                        CallLog.Calls.INCOMING_TYPE -> CallLogEntryType.INCOMING
                        CallLog.Calls.OUTGOING_TYPE -> CallLogEntryType.OUTGOING
                        CallLog.Calls.MISSED_TYPE -> CallLogEntryType.MISSED
                        CallLog.Calls.REJECTED_TYPE -> CallLogEntryType.REJECTED
                        else -> CallLogEntryType.OTHER
                    }

                    val resolvedName = cachedName ?: resolveContactNameForNumber(number)
                    logs.add(
                        CallLogRecord(
                            id = id,
                            number = number,
                            cachedName = resolvedName,
                            callType = mappedType,
                            timestampMs = timestampMs,
                            durationSec = durationSec,
                            simSlotIndex = resolvedSimSlot,
                            phoneAccountId = accountId
                        )
                    )
                    count++
                }
            }
        }.onFailure {
            Log.w(TAG, "loadPagedCallLogs error: ${it.message}")
        }
        return logs
    }

    /**
     * Deletes one or more call log entries by ID.
     */
    @SuppressLint("MissingPermission")
    fun deleteCallLogEntries(callIds: List<Long>): Int {
        if (!hasWriteCallLogPermission() || callIds.isEmpty()) return 0
        val cleanIds = callIds.filter { it > 0L }.distinct()
        if (cleanIds.isEmpty()) return 0
        return runCatching {
            val placeholders = cleanIds.joinToString(",") { "?" }
            val args = cleanIds.map { it.toString() }.toTypedArray()
            context.contentResolver.delete(
                CallLog.Calls.CONTENT_URI,
                "${CallLog.Calls._ID} IN ($placeholders)",
                args
            )
        }.onFailure {
            Log.w(TAG, "deleteCallLogEntries failed: ${it.message}")
        }.getOrDefault(0)
    }

    /**
     * Rich batch contact loader for Bridge peer synchronization.
     * Loads base contacts and hydrates multi-phone, multi-email, organization, notes, postalAddress,
     * websites, starred status, compact thumbnailBase64, and XChaCha20-Poly1305 sealed photo tokens.
     */
    fun loadRichContacts(
        maxContacts: Int = 2000,
        includeThumbnails: Boolean = true,
        sessionSecret: String = ResourceTokenSealer.runtimeFallbackSecretToken
    ): List<SyncedContactEntry> {
        if (!hasReadContactsPermission()) return emptyList()

        data class MutableContactAccumulator(
            val contactId: Long,
            var displayName: String,
            var isStarred: Boolean,
            var photoUri: String?,
            val phones: MutableList<String> = mutableListOf(),
            val emails: MutableList<String> = mutableListOf(),
            var organization: String? = null,
            var notes: String? = null,
            var postalAddress: String? = null,
            val websites: MutableList<String> = mutableListOf()
        )

        val contactMap = LinkedHashMap<Long, MutableContactAccumulator>()

        val phoneProjection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.STARRED,
            ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
        )

        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                phoneProjection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.STARRED} DESC, ${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val starIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.STARRED)
                val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)

                while (cursor.moveToNext() && contactMap.size < maxContacts) {
                    val contactId = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)?.trim() ?: continue
                    val rawNumber = (if (numIdx >= 0) cursor.getString(numIdx) else null)?.trim() ?: continue
                    if (name.isBlank() || rawNumber.isBlank()) continue
                    val isStarred = if (starIdx >= 0) cursor.getInt(starIdx) == 1 else false
                    val photoUri = if (photoIdx >= 0) cursor.getString(photoIdx) else null

                    val acc = contactMap.getOrPut(contactId) {
                        MutableContactAccumulator(
                            contactId = contactId,
                            displayName = name,
                            isStarred = isStarred,
                            photoUri = photoUri
                        )
                    }
                    if (acc.phones.none { normalizePhone(it) == normalizePhone(rawNumber) }) {
                        acc.phones.add(rawNumber)
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "loadRichContacts phone pass error: ${it.message}")
        }

        if (contactMap.isEmpty()) return emptyList()

        // Batch hydrate Emails, Organizations, Notes, Postal Addresses, and Websites across ALL contacts in chunks of 250 IDs
        val dataProjection = arrayOf(
            ContactsContract.Data.CONTACT_ID,
            ContactsContract.Data.MIMETYPE,
            ContactsContract.Data.DATA1,
            ContactsContract.Data.DATA4
        )
        val mimetypes = arrayOf(
            ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.Website.CONTENT_ITEM_TYPE
        )

        contactMap.keys.toList().chunked(250).forEach { idBatch ->
            val idPlaceholders = idBatch.joinToString(",")
            val selection = "${ContactsContract.Data.CONTACT_ID} IN ($idPlaceholders) AND " +
                "${ContactsContract.Data.MIMETYPE} IN (?,?,?,?,?)"

            runCatching {
                context.contentResolver.query(
                    ContactsContract.Data.CONTENT_URI,
                    dataProjection,
                    selection,
                    mimetypes,
                    null
                )?.use { cursor ->
                    val cIdIdx = cursor.getColumnIndex(ContactsContract.Data.CONTACT_ID)
                    val mimeIdx = cursor.getColumnIndex(ContactsContract.Data.MIMETYPE)
                    val d1Idx = cursor.getColumnIndex(ContactsContract.Data.DATA1)
                    val d4Idx = cursor.getColumnIndex(ContactsContract.Data.DATA4)

                    while (cursor.moveToNext()) {
                        val cId = if (cIdIdx >= 0) cursor.getLong(cIdIdx) else continue
                        val acc = contactMap[cId] ?: continue
                        val mime = (if (mimeIdx >= 0) cursor.getString(mimeIdx) else null) ?: continue
                        val data1 = (if (d1Idx >= 0) cursor.getString(d1Idx) else null)?.trim().orEmpty()
                        val data4 = (if (d4Idx >= 0) cursor.getString(d4Idx) else null)?.trim().orEmpty()
                        if (data1.isBlank()) continue

                        when (mime) {
                            ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE -> {
                                if (!acc.emails.contains(data1)) acc.emails.add(data1)
                            }
                            ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                                acc.organization = if (data4.isNotBlank()) "$data1 • $data4" else data1
                            }
                            ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE -> {
                                acc.notes = data1
                            }
                            ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE -> {
                                acc.postalAddress = data1
                            }
                            ContactsContract.CommonDataKinds.Website.CONTENT_ITEM_TYPE -> {
                                if (!acc.websites.contains(data1)) acc.websites.add(data1)
                            }
                        }
                    }
                }
            }.onFailure {
                Log.w(TAG, "loadRichContacts detail batch pass error: ${it.message}")
            }
        }

        var thumbCount = 0
        return contactMap.values.map { acc ->
            val primaryPhone = acc.phones.firstOrNull() ?: ""
            val sealedPhoto = if (includeThumbnails) {
                acc.photoUri?.takeIf { it.isNotBlank() }?.let { uri ->
                    ResourceTokenSealer.sealResource(
                        sessionSecret = sessionSecret,
                        kind = ResourceKind.CONTACT_PHOTO,
                        targetPathOrUri = uri,
                        mimeType = "image/jpeg"
                    )
                }
            } else {
                null
            }
            val thumbBase64 = if (includeThumbnails && thumbCount < MAX_INLINE_THUMBNAILS && !acc.photoUri.isNullOrBlank()) {
                loadCompactThumbnailBase64(acc.photoUri!!)?.also { thumbCount++ }
            } else {
                null
            }
            SyncedContactEntry(
                contactId = acc.contactId.toString(),
                displayName = acc.displayName,
                phoneNumber = primaryPhone,
                photoUri = if (includeThumbnails) acc.photoUri else null,
                thumbnailBase64 = thumbBase64,
                additionalPhones = acc.phones.drop(1),
                emails = acc.emails,
                organization = acc.organization,
                postalAddress = acc.postalAddress,
                notes = acc.notes,
                websites = acc.websites,
                isStarred = acc.isStarred,
                sealedPhotoToken = sealedPhoto
            )
        }
    }

    /**
     * Executes remote contact CREATE, UPDATE, or DELETE using ContentResolver.applyBatch.
     * Supports Android 8.0..15 (SDK 26..35).
     */
    fun executeContactMutation(cmd: ControlPacket.RemoteContactMutationCommand): Boolean {
        if (!hasWriteContactsPermission()) return false
        return when (cmd.operation) {
            ContactMutationOp.CREATE -> createContactBatch(cmd)
            ContactMutationOp.UPDATE -> updateContactBatch(cmd)
            ContactMutationOp.DELETE -> deleteContactById(cmd.contactId.toLongOrNull() ?: -1L)
        }
    }

    private fun createContactBatch(cmd: ControlPacket.RemoteContactMutationCommand): Boolean {
        if (cmd.displayName.isBlank() && cmd.phoneNumber.isBlank()) return false
        return runCatching {
            val ops = ArrayList<ContentProviderOperation>()
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                    .withValue(ContactsContract.RawContacts.STARRED, if (cmd.isStarred) 1 else 0)
                    .build()
            )
            if (cmd.displayName.isNotBlank()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                        )
                        .withValue(
                            ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                            cmd.displayName.trim()
                        )
                        .build()
                )
            }
            val allPhones = (listOf(cmd.phoneNumber) + cmd.additionalPhones)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            allPhones.forEachIndexed { idx, phone ->
                val phoneType = if (idx == 0) {
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                } else {
                    ContactsContract.CommonDataKinds.Phone.TYPE_WORK
                }
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                        )
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, phoneType)
                        .build()
                )
            }
            if (cmd.email.isNotBlank()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE
                        )
                        .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, cmd.email.trim())
                        .withValue(
                            ContactsContract.CommonDataKinds.Email.TYPE,
                            ContactsContract.CommonDataKinds.Email.TYPE_WORK
                        )
                        .build()
                )
            }
            if (cmd.organization.isNotBlank()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE
                        )
                        .withValue(
                            ContactsContract.CommonDataKinds.Organization.COMPANY,
                            cmd.organization.trim()
                        )
                        .build()
                )
            }
            if (cmd.notes.isNotBlank()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE
                        )
                        .withValue(ContactsContract.CommonDataKinds.Note.NOTE, cmd.notes.trim())
                        .build()
                )
            }
            if (cmd.postalAddress.isNotBlank()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE
                        )
                        .withValue(
                            ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS,
                            cmd.postalAddress.trim()
                        )
                        .build()
                )
            }

            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
            true
        }.onFailure {
            Log.e(TAG, "createContactBatch failed: ${it.message}")
        }.getOrDefault(false)
    }

    private data class ExistingDataRow(
        val id: Long,
        val mimeType: String,
        val value: String,
        val type: Int?
    )

    private fun queryEditableDataRows(rawContactId: Long): Map<String, List<ExistingDataRow>> {
        val editableMimes = arrayOf(
            ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE
        )
        val grouped = linkedMapOf<String, MutableList<ExistingDataRow>>()
        runCatching {
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(
                    ContactsContract.Data._ID,
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.Data.DATA1,
                    ContactsContract.Data.DATA2
                ),
                "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} IN (?,?,?,?,?,?)",
                arrayOf(rawContactId.toString(), *editableMimes),
                "${ContactsContract.Data._ID} ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(ContactsContract.Data._ID)
                val mimeIdx = cursor.getColumnIndexOrThrow(ContactsContract.Data.MIMETYPE)
                val valIdx = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA1)
                val typeIdx = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA2)
                while (cursor.moveToNext()) {
                    val mime = cursor.getString(mimeIdx) ?: continue
                    val row = ExistingDataRow(
                        id = cursor.getLong(idIdx),
                        mimeType = mime,
                        value = cursor.getString(valIdx)?.trim().orEmpty(),
                        type = if (cursor.isNull(typeIdx)) null else cursor.getInt(typeIdx)
                    )
                    grouped.getOrPut(mime) { mutableListOf() }.add(row)
                }
            }
        }
        return grouped
    }

    private fun appendSingleValueUpsert(
        ops: MutableList<ContentProviderOperation>,
        rawContactId: Long,
        mimeType: String,
        valueColumn: String,
        newValue: String,
        existingRows: List<ExistingDataRow>
    ) {
        val trimmed = newValue.trim()
        if (trimmed.isBlank()) return
        val primary = existingRows.firstOrNull()
        if (primary != null) {
            if (primary.value != trimmed) {
                ops.add(
                    ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                        .withSelection("${ContactsContract.Data._ID} = ?", arrayOf(primary.id.toString()))
                        .withValue(valueColumn, trimmed)
                        .build()
                )
            }
        } else {
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValue(ContactsContract.Data.RAW_CONTACT_ID, rawContactId)
                    .withValue(ContactsContract.Data.MIMETYPE, mimeType)
                    .withValue(valueColumn, trimmed)
                    .build()
            )
        }
    }

    private fun updateContactBatch(cmd: ControlPacket.RemoteContactMutationCommand): Boolean {
        val numericId = cmd.contactId.toLongOrNull() ?: -1L
        if (numericId <= 0L) return createContactBatch(cmd)
        return runCatching {
            val rawContactId = findRawContactId(numericId)
            if (rawContactId <= 0L) return createContactBatch(cmd)

            val existingByMime = queryEditableDataRows(rawContactId)
            val ops = ArrayList<ContentProviderOperation>()
            ops.add(
                ContentProviderOperation.newUpdate(
                    ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, numericId)
                )
                    .withValue(ContactsContract.Contacts.STARRED, if (cmd.isStarred) 1 else 0)
                    .build()
            )

            appendSingleValueUpsert(
                ops = ops,
                rawContactId = rawContactId,
                mimeType = ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                valueColumn = ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                newValue = cmd.displayName,
                existingRows = existingByMime[ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE].orEmpty()
            )

            val allPhones = (listOf(cmd.phoneNumber) + cmd.additionalPhones)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val existingPhones = existingByMime[ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE].orEmpty()
            val overlapCount = minOf(existingPhones.size, allPhones.size)
            for (idx in 0 until overlapCount) {
                val existing = existingPhones[idx]
                val targetPhone = allPhones[idx]
                val targetType = if (idx == 0) {
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                } else {
                    ContactsContract.CommonDataKinds.Phone.TYPE_WORK
                }
                if (existing.value != targetPhone || existing.type != targetType) {
                    ops.add(
                        ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                            .withSelection("${ContactsContract.Data._ID} = ?", arrayOf(existing.id.toString()))
                            .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, targetPhone)
                            .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, targetType)
                            .build()
                    )
                }
            }
            for (idx in overlapCount until allPhones.size) {
                val targetType = if (idx == 0) {
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                } else {
                    ContactsContract.CommonDataKinds.Phone.TYPE_WORK
                }
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValue(ContactsContract.Data.RAW_CONTACT_ID, rawContactId)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                        )
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, allPhones[idx])
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, targetType)
                        .build()
                )
            }
            for (idx in overlapCount until existingPhones.size) {
                ops.add(
                    ContentProviderOperation.newDelete(ContactsContract.Data.CONTENT_URI)
                        .withSelection("${ContactsContract.Data._ID} = ?", arrayOf(existingPhones[idx].id.toString()))
                        .build()
                )
            }

            appendSingleValueUpsert(
                ops = ops,
                rawContactId = rawContactId,
                mimeType = ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
                valueColumn = ContactsContract.CommonDataKinds.Email.ADDRESS,
                newValue = cmd.email,
                existingRows = existingByMime[ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE].orEmpty()
            )
            appendSingleValueUpsert(
                ops = ops,
                rawContactId = rawContactId,
                mimeType = ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
                valueColumn = ContactsContract.CommonDataKinds.Organization.COMPANY,
                newValue = cmd.organization,
                existingRows = existingByMime[ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE].orEmpty()
            )
            appendSingleValueUpsert(
                ops = ops,
                rawContactId = rawContactId,
                mimeType = ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE,
                valueColumn = ContactsContract.CommonDataKinds.Note.NOTE,
                newValue = cmd.notes,
                existingRows = existingByMime[ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE].orEmpty()
            )
            appendSingleValueUpsert(
                ops = ops,
                rawContactId = rawContactId,
                mimeType = ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE,
                valueColumn = ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS,
                newValue = cmd.postalAddress,
                existingRows = existingByMime[ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE].orEmpty()
            )

            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
            true
        }.onFailure {
            Log.e(TAG, "updateContactBatch failed: ${it.message}")
        }.getOrDefault(false)
    }

    private fun deleteContactById(contactId: Long): Boolean {
        if (contactId <= 0L) return false
        return runCatching {
            val uri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, contactId)
            context.contentResolver.delete(uri, null, null) > 0
        }.onFailure {
            Log.e(TAG, "deleteContactById failed: ${it.message}")
        }.getOrDefault(false)
    }

    private fun findRawContactId(contactId: Long): Long {
        var rawId = -1L
        runCatching {
            context.contentResolver.query(
                ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(ContactsContract.RawContacts._ID),
                "${ContactsContract.RawContacts.CONTACT_ID} = ? AND ${ContactsContract.RawContacts.DELETED} = 0",
                arrayOf(contactId.toString()),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    rawId = cursor.getLong(0)
                }
            }
        }
        return rawId
    }

    private fun loadCompactThumbnailBase64(photoUriString: String): String? {
        return runCatching {
            val uri = Uri.parse(photoUriString)
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val bmp = BitmapFactory.decodeStream(stream) ?: return null
                val scaled = Bitmap.createScaledBitmap(bmp, 48, 48, true)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }
        }.getOrNull()
    }

    /**
     * Places a direct phone call or opens dialer using TelecomManager / ACTION_CALL / ACTION_DIAL.
     */
    @SuppressLint("MissingPermission")
    fun placePhoneCall(phoneNumber: String, subId: Int = -1): Boolean {
        if (phoneNumber.isBlank()) return false
        val hasCallPhone = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        val cleanUri = Uri.fromParts("tel", phoneNumber.trim(), null)

        return runCatching {
            if (hasCallPhone) {
                val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                if (telecom != null) {
                    val extras = Bundle()
                    if (subId >= 0) {
                        runCatching {
                            val accounts = telecom.callCapablePhoneAccounts
                            val subIdStr = subId.toString()
                            val iccId = runCatching {
                                val subManager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                                subManager?.activeSubscriptionInfoList
                                    ?.firstOrNull { it.subscriptionId == subId }
                                    ?.iccId
                                    ?.trim()
                                    .orEmpty()
                            }.getOrDefault("")
                            val tokenRegex = Regex("""(?<!\d)${Regex.escape(subIdStr)}(?!\d)""")
                            val matched = accounts.firstOrNull { it.id == subIdStr }
                                ?: accounts.firstOrNull { iccId.isNotEmpty() && it.id.equals(iccId, ignoreCase = true) }
                                ?: accounts.firstOrNull { tokenRegex.containsMatchIn(it.id) }
                            if (matched != null) {
                                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, matched)
                            }
                        }
                    }
                    telecom.placeCall(cleanUri, extras)
                    return true
                }
            }
            val action = if (hasCallPhone) Intent.ACTION_CALL else Intent.ACTION_DIAL
            val intent = Intent(action, cleanUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.onFailure {
            Log.e(TAG, "placePhoneCall failed: ${it.message}")
        }.getOrDefault(false)
    }

    fun resolveContactNameForNumber(phoneNumber: String): String? {
        if (!hasReadContactsPermission() || phoneNumber.isBlank()) return null
        return runCatching {
            val lookupUri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            context.contentResolver.query(
                lookupUri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    fun normalizePhone(number: String): String {
        val digits = number.filter { it.isDigit() }
        return if (digits.length > 10) digits.takeLast(10) else digits
    }
}
