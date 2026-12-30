package com.dpad.messaging.extensions

import android.Manifest
import android.content.ContentUris
import android.content.Context
import kotlinx.coroutines.runBlocking
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.dpad.messaging.App
import com.dpad.messaging.helpers.ContactHelper
import com.dpad.messaging.helpers.ConversationCache
import com.dpad.messaging.helpers.MmsHelper
import com.dpad.messaging.helpers.Prefs
import com.dpad.messaging.models.Conversation
import com.dpad.messaging.models.Message
import com.dpad.messaging.models.MmsAttachmentJson

// ─────────────────────────────────────────────────────────────────────────────
// Telephony ContentProvider read helpers
// All functions are synchronous — call from a background coroutine.
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Returns the set of own phone numbers (digits only, no +/- formatting) for all
 * active SIM subscriptions.  Used to filter the device's own number out of MMS
 * participant lists.  Requires READ_PHONE_STATE permission; returns empty set if
 * permission is missing or no number is available.
 */
fun Context.getOwnPhoneNumbers(): Set<String> {
    if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
        return emptySet()
    }
    val numbers = mutableSetOf<String>()
    try {
        val subMgr = getSystemService(SubscriptionManager::class.java)
        val subs   = subMgr?.activeSubscriptionInfoList ?: emptyList()
        if (subs.isNotEmpty()) {
            val tm = getSystemService(TelephonyManager::class.java)
            for (sub in subs) {
                val perSub = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    tm?.createForSubscriptionId(sub.subscriptionId)
                } else tm
                val num = perSub?.line1Number?.filter { it.isDigit() }
                if (!num.isNullOrBlank()) numbers.add(num)
                // Also store last-10-digit form for matching canonical addresses
                if (num != null && num.length > 10) numbers.add(num.takeLast(10))
            }
        } else {
            // Single-SIM fallback
            @Suppress("DEPRECATION")
            val num = (getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)
                ?.line1Number?.filter { it.isDigit() }
            if (!num.isNullOrBlank()) {
                numbers.add(num)
                if (num.length > 10) numbers.add(num.takeLast(10))
            }
        }
    } catch (_: Exception) {}
    return numbers
}

/**
 * Counts unread messages per thread across both the SMS and MMS providers.
 * Returns a map of threadId → number of unread messages.  Only threads that
 * actually contain unread messages appear in the map.
 */
fun Context.getUnreadCountsByThread(): Map<Long, Int> {
    val counts = hashMapOf<Long, Int>()
    try {
        contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.THREAD_ID),
            "${Telephony.Sms.READ} = 0",
            null,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val threadId = cursor.getLong(0)
                counts[threadId] = (counts[threadId] ?: 0) + 1
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }
    try {
        contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("thread_id"),
            "read = 0",
            null,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val threadId = cursor.getLong(0)
                counts[threadId] = (counts[threadId] ?: 0) + 1
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }
    return counts
}

/**
 * Reads all non-archived conversations from the system Telephony provider,
 * resolves contact names, and returns them sorted pinned-first then date-desc.
 *
 * @param pinnedThreadIds Set of thread IDs that the user has pinned.
 * @param archivedThreadIds Set of thread IDs to exclude (archived). When null, reads from Prefs.
 */
fun Context.getConversationsFromTelephony(
    contactHelper: ContactHelper,
    pinnedThreadIds: Set<Long> = emptySet(),
    archivedThreadIds: Set<Long>? = null,
    mutedThreadIds: Set<Long> = emptySet(),
    maxCount: Int = Int.MAX_VALUE,
    enrichContacts: Boolean = true
): List<Conversation> {
    val excluded = archivedThreadIds ?: Prefs.get().getArchivedThreadIds()
    val unreadCounts = if (enrichContacts) getUnreadCountsByThread() else emptyMap()
    val uri = Uri.parse("content://mms-sms/conversations?simple=true")
    val projection = arrayOf(
        Telephony.Threads._ID,
        Telephony.Threads.RECIPIENT_IDS,
        Telephony.Threads.SNIPPET,
        Telephony.Threads.DATE,
        Telephony.Threads.READ,
        Telephony.Threads.MESSAGE_COUNT
    )

    val conversations = mutableListOf<Conversation>()
    val customTitles: Map<Long, String> = runCatching {
        kotlinx.coroutines.runBlocking {
            App.get().database.conversationsDao().getAllConversations()
        }
            .filter { it.usesCustomTitle && it.title.isNotBlank() }
            .associate { it.threadId to it.title }
    }.getOrDefault(emptyMap())
    val ownNumbers = getOwnPhoneNumbers()
    val canonicalAddressCache = hashMapOf<Long, String?>()
    loadCanonicalAddresses(canonicalAddressCache)

    try {
        contentResolver.query(uri, projection, null, null, "${Telephony.Threads.DATE} DESC")
            ?.use { cursor ->
                val idxId = cursor.getColumnIndex(Telephony.Threads._ID)
                val idxRecipients = cursor.getColumnIndex(Telephony.Threads.RECIPIENT_IDS)
                val idxSnippet = cursor.getColumnIndex(Telephony.Threads.SNIPPET)
                val idxDate = cursor.getColumnIndex(Telephony.Threads.DATE)
                val idxRead = cursor.getColumnIndex(Telephony.Threads.READ)
                val idxMessageCount = cursor.getColumnIndex(Telephony.Threads.MESSAGE_COUNT)

                while (cursor.moveToNext()) {
                    if (conversations.size >= maxCount) break

                    val threadId = cursor.getLong(idxId)
                    if (threadId in excluded) continue  // skip archived threads
                    val recipientIds = cursor.getString(idxRecipients) ?: continue
                    val snippet = cursor.getString(idxSnippet) ?: ""
                    val date = cursor.getLong(idxDate)
                    val read = cursor.getInt(idxRead) == 1

                    // Hide threads with no messages (e.g. created while switching
                    // default SMS apps) so they don't push real conversations down
                    // the list with a bogus "last message" date.
                    if (idxMessageCount >= 0 && cursor.getInt(idxMessageCount) <= 0) continue

                    // Filter out own numbers so group participant lists and titles
                    // don't include the device's own phone number.
                    val allNumbers = resolveRecipientIds(recipientIds, canonicalAddressCache)
                    val phoneNumbers = allNumbers.filter { num ->
                        val digits = num.filter { it.isDigit() }
                        digits !in ownNumbers && digits.takeLast(10) !in ownNumbers
                    }.ifEmpty { allNumbers }  // fallback: keep all if filter removes everything
                    if (phoneNumbers.isEmpty()) continue

                    val customTitle = customTitles[threadId]
                    val isGroup = phoneNumbers.size > 1
                    val primaryPhone = phoneNumbers.first()
                    val contactInfo = if (enrichContacts) contactHelper.resolve(primaryPhone) else null
                    val title = customTitle ?: when {
                        isGroup -> phoneNumbers.joinToString(", ") {
                            if (enrichContacts) contactHelper.getDisplayName(it) else it
                        }
                        contactInfo != null -> contactInfo.displayName
                        else -> primaryPhone
                    }

                    conversations.add(
                        Conversation(
                            threadId = threadId,
                            phoneNumber = primaryPhone,
                            title = title,
                            photoUri = contactInfo?.photoUri ?: "",
                            snippet = snippet,
                            date = date,
                            read = read,
                            isGroupConversation = isGroup,
                            pinned = threadId in pinnedThreadIds,
                            archived = threadId in excluded,
                            muted = threadId in mutedThreadIds,
                            participants = phoneNumbers.joinToString(","),
                            unreadCount = unreadCounts[threadId] ?: if (read) 0 else 1,
                            usesCustomTitle = customTitle != null
                        )
                    )
                }
            }
    } catch (e: Exception) {
        // Callers need to distinguish "provider failed" from a genuinely
        // empty inbox and show their error/retry state.
        throw e
    }

    return conversations.sortedWith(
        compareByDescending<Conversation> { it.pinned }.thenByDescending { it.date }
    )
}

/**
 * Bulk-loads all canonical addresses in a single provider query instead of
 * doing one round-trip per recipient ID (the old N+1 pattern made first load
 * extremely slow on some ROMs).  Populates [cache] with id → address.
 */
private fun Context.loadCanonicalAddresses(cache: MutableMap<Long, String?>) {
    val uri = Uri.parse("content://mms-sms/canonical-addresses")
    try {
        contentResolver.query(uri, arrayOf("_id", "address"), null, null, null)?.use { cursor ->
            val idxId = cursor.getColumnIndex("_id")
            val idxAddress = cursor.getColumnIndex("address")
            while (cursor.moveToNext()) {
                if (idxId >= 0 && idxAddress >= 0) {
                    cache[cursor.getLong(idxId)] = cursor.getString(idxAddress)
                }
            }
        }
    } catch (e: Exception) {
        // Log once and fall back to per-id resolution below.
        android.util.Log.w("DPAD_MSG", "loadCanonicalAddresses bulk query failed, using per-id fallback", e)
    }
}

private fun Context.resolveRecipientIds(
    recipientIds: String,
    canonicalAddressCache: MutableMap<Long, String?>
): List<String> {
    return recipientIds.trim().split(" ").mapNotNull { idStr ->
        val id = idStr.trim().toLongOrNull() ?: return@mapNotNull null
        if (canonicalAddressCache.containsKey(id)) {
            return@mapNotNull canonicalAddressCache[id]
        }

        val uri = Uri.parse("content://mms-sms/canonical-address/$id")
        val resolved = try {
            contentResolver.query(uri, arrayOf("address"), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
        canonicalAddressCache[id] = resolved
        resolved
    }.filter { it.isNotBlank() }
}

data class ThreadInfo(
    val recipients: List<String>,
    val title: String
)

/**
 * Resolves recipients/title for a thread opened by ID only (deep links,
 * missed-event taps, notifications). Must be called off the main thread.
 */
fun Context.resolveThreadInfo(threadId: Long, contactHelper: ContactHelper? = null): ThreadInfo? {
    if (threadId <= 0L || threadId == Long.MAX_VALUE) return null
    val recipientIds = try {
        contentResolver.query(
            Uri.parse("content://mms-sms/conversations/$threadId"),
            arrayOf(Telephony.Threads.RECIPIENT_IDS),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: Exception) {
        null
    } ?: return null

    val cache = hashMapOf<Long, String?>()
    loadCanonicalAddresses(cache)
    val allNumbers = resolveRecipientIds(recipientIds, cache)
    if (allNumbers.isEmpty()) return null
    val ownNumbers = getOwnPhoneNumbers()
    val recipients = allNumbers.filter { num ->
        val digits = num.filter { it.isDigit() }
        digits !in ownNumbers && digits.takeLast(10) !in ownNumbers
    }.ifEmpty { allNumbers }
    val title = if (contactHelper != null) {
        recipients.joinToString(", ") { contactHelper.getDisplayName(it) }
    } else {
        recipients.joinToString(", ")
    }
    return ThreadInfo(recipients, title)
}

/**
 * Reads all SMS messages for a given thread from the Telephony provider,
 * sorted oldest-first (for display in a chat thread).
 */
suspend fun Context.getMessagesForThread(
    threadId: Long,
    contactHelper: ContactHelper,
    limit: Int = Int.MAX_VALUE,
    offset: Int = 0
): List<Message> {
    if (threadId <= 0L || threadId == Long.MAX_VALUE) return emptyList()

    val cappedLimit = if (limit <= 0) Int.MAX_VALUE else limit
    val cappedOffset = offset.coerceAtLeast(0)
    // Fetch enough newest rows from EACH provider to slice one global merged
    // page below. Applying LIMIT/OFFSET per provider (the old behavior)
    // permanently skipped messages on mixed SMS/MMS threads.
    val fetchLimit = if (cappedLimit == Int.MAX_VALUE) Int.MAX_VALUE
        else minOf(cappedLimit.toLong() + cappedOffset.toLong(), Int.MAX_VALUE.toLong()).toInt()
    val smsMessages = mutableListOf<Message>()
    data class MmsMeta(
        val id: Long,
        val date: Long,
        val type: Int,
        val read: Boolean,
        val subject: String,
        val msgBox: Int,
        val subId: Int = -1
    )
    val mmsMetadata = mutableListOf<MmsMeta>()
    val recycledEntries = runCatching {
        App.get().database.messagesDao().getRecycleBinMessages()
            .filter { !it.isConversation && (it.threadId <= 0L || it.threadId == threadId) }
    }.getOrDefault(emptyList())
    val recycledSmsIds = recycledEntries.filterNot { it.isMms }
        .mapTo(HashSet()) { it.providerId.takeIf { id -> id > 0L } ?: it.id }
    val recycledMmsIds = recycledEntries.filter { it.isMms }
        .mapTo(HashSet()) { it.providerId.takeIf { id -> id > 0L } ?: -it.id }

    // ── SMS ──────────────────────────────────────────────────────────────────
    val smsUri = Telephony.Sms.CONTENT_URI
    val smsProjection = arrayOf(
        Telephony.Sms._ID,
        Telephony.Sms.BODY,
        Telephony.Sms.SERVICE_CENTER,
        Telephony.Sms.DATE,
        Telephony.Sms.DATE_SENT,
        Telephony.Sms.TYPE,
        Telephony.Sms.READ,
        Telephony.Sms.ADDRESS,
        Telephony.Sms.STATUS,
        Telephony.Sms.SUBSCRIPTION_ID
    )
    val smsFallbackProjection = arrayOf(
        Telephony.Sms._ID,
        Telephony.Sms.BODY,
        Telephony.Sms.DATE,
        Telephony.Sms.TYPE,
        Telephony.Sms.READ,
        Telephony.Sms.ADDRESS
    )

    try {
        val selection = "${Telephony.Sms.THREAD_ID} = ?"
        val selectionArgs = arrayOf(threadId.toString())
        val sortOrder = "${Telephony.Sms.DATE} DESC"
        val queryArgs = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || cappedLimit == Int.MAX_VALUE) null
            else android.os.Bundle().apply {
                putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sortOrder)
                putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, cappedLimit + cappedOffset)
            }
        val smsCursor = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && queryArgs != null) {
                contentResolver.query(smsUri, smsProjection, queryArgs, null)
            } else {
                contentResolver.query(smsUri, smsProjection, selection, selectionArgs, sortOrder)
            }
        } catch (_: Exception) {
            // Some OEM providers reject query arguments or optional columns.
            contentResolver.query(
                smsUri,
                smsFallbackProjection,
                selection,
                selectionArgs,
                sortOrder
            )
        }

        smsCursor?.use { cursor ->
            val idxId = cursor.getColumnIndex(Telephony.Sms._ID)
            val idxBody = cursor.getColumnIndex(Telephony.Sms.BODY)
            val idxDate = cursor.getColumnIndex(Telephony.Sms.DATE)
            val idxDateSent = cursor.getColumnIndex(Telephony.Sms.DATE_SENT)
            val idxType = cursor.getColumnIndex(Telephony.Sms.TYPE)
            val idxRead = cursor.getColumnIndex(Telephony.Sms.READ)
            val idxAddress = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val idxStatus = cursor.getColumnIndex(Telephony.Sms.STATUS)
            val idxSubId = cursor.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

            var loadedSms = 0
            while (cursor.moveToNext() && loadedSms < fetchLimit) {
                if (idxId < 0 || idxType < 0) continue
                val messageId = cursor.getLong(idxId)
                if (messageId in recycledSmsIds) continue

                val address = if (idxAddress >= 0) cursor.getString(idxAddress) ?: "" else ""
                val type = cursor.getInt(idxType)
                val contactInfo = if (type == Message.TYPE_INBOX)
                    contactHelper.resolve(address) else null

                smsMessages.add(
                    Message(
                        id = messageId,
                        threadId = threadId,
                        body = readSmsBody(cursor, idxBody, messageId),
                        type = type,
                        date = if (idxDate >= 0) cursor.getLong(idxDate) else 0L,
                        dateSent = if (idxDateSent >= 0) cursor.getLong(idxDateSent) else 0L,
                        read = if (idxRead >= 0) cursor.getInt(idxRead) == 1 else true,
                        address = address,
                        senderName = contactInfo?.displayName ?: address,
                        senderPhotoUri = contactInfo?.photoUri ?: "",
                        isMms = false,
                        status = if (idxStatus >= 0) cursor.getInt(idxStatus) else Message.STATUS_NONE,
                        isEncrypted = cursor.getColumnIndex(Telephony.Sms.SERVICE_CENTER).let { index -> index >= 0 && com.dpad.messaging.dumber.DumberProtocol.encryptedMarker(cursor.getString(index)) },
                        subscriptionId = if (idxSubId >= 0 && !cursor.isNull(idxSubId)) cursor.getInt(idxSubId) else -1
                    )
                )
                loadedSms++
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }

    // ── MMS ──────────────────────────────────────────────────────────────────
    val mmsUri = Uri.parse("content://mms")
    val mmsProjection = arrayOf("_id", "date", "msg_box", "read", "sub", "m_type", "sub_id")
    val mmsFallbackProjection = arrayOf("_id", "date", "msg_box", "read")
    try {
        val mmsCursor = try {
            contentResolver.query(
                mmsUri,
                mmsProjection,
                "thread_id = ?",
                arrayOf(threadId.toString()),
                "date DESC"
            )
        } catch (_: Exception) {
            contentResolver.query(
                mmsUri,
                mmsFallbackProjection,
                "thread_id = ?",
                arrayOf(threadId.toString()),
                "date DESC"
            )
        }

        mmsCursor?.use { cursor ->
            val idxId = cursor.getColumnIndex("_id")
            val idxDate = cursor.getColumnIndex("date")
            val idxMsgBox = cursor.getColumnIndex("msg_box")
            val idxRead = cursor.getColumnIndex("read")
            val idxSub = cursor.getColumnIndex("sub")
            val idxMType = cursor.getColumnIndex("m_type")
            val idxMmsSubId = cursor.getColumnIndex("sub_id")

            var loadedMms = 0
            while (cursor.moveToNext() && loadedMms < fetchLimit) {
                if (idxId < 0 || idxDate < 0 || idxMsgBox < 0) continue

                val id      = cursor.getLong(idxId)
                if (id in recycledMmsIds) continue
                val date    = cursor.getLong(idxDate) * 1000L   // MMS date is in seconds
                val msgBox  = cursor.getInt(idxMsgBox)
                val read    = if (idxRead >= 0) cursor.getInt(idxRead) == 1 else true
                val subject = if (idxSub >= 0) cursor.getString(idxSub) ?: "" else ""
                // Carrier delivery/read-receipt PDUs are bookkeeping, not messages.
                val mType = if (idxMType >= 0) cursor.getInt(idxMType) else 0
                if (mType == 0x86 || mType == 0x87 || mType == 0x88) continue

                // MMS msg_box: 1=inbox, 2=sent, 4=outbox, 5=failed
                val type = when (msgBox) {
                    1    -> Message.TYPE_INBOX
                    2    -> Message.TYPE_SENT
                    4    -> Message.TYPE_OUTBOX
                    5    -> Message.TYPE_FAILED
                    else -> Message.TYPE_INBOX
                }

                // Hydration (addr/parts queries) is deferred until after the
                // global SMS+MMS page is selected below.
                mmsMetadata.add(
                    MmsMeta(id, date, type, read, subject, msgBox,
                        if (idxMmsSubId >= 0 && !cursor.isNull(idxMmsSubId)) cursor.getInt(idxMmsSubId) else -1)
                )
                loadedMms++
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }

    // ── Merge SMS+MMS newest-first, then slice ONE global page ─────────────
    val mergedNewestFirst = (smsMessages.map { Triple(it.date, it.id, false as Boolean?) } +
        mmsMetadata.map { Triple(it.date, it.id, true as Boolean?) })
        .sortedWith(compareByDescending<Triple<Long, Long, Boolean?>> { it.first }.thenByDescending { it.second })
    val pageKeys = mergedNewestFirst
        .drop(cappedOffset)
        .take(cappedLimit)
        .mapTo(HashSet()) { it.second to (it.third == true) }

    val messages = mutableListOf<Message>()
    messages.addAll(smsMessages.filter { (it.id to false) in pageKeys })

    // Hydrate only the MMS rows on this page.
    mmsMetadata.filter { (it.id to true) in pageKeys }.forEach { meta ->
        val address = getMmsAddress(meta.id, meta.msgBox)
        val contactInfo = if (meta.type == Message.TYPE_INBOX) contactHelper.resolve(address) else null
        val body = MmsHelper.getMmsDisplayBody(this, meta.id, meta.subject)
        val attachmentsJson = MmsAttachmentJson.encode(MmsHelper.getMmsAttachments(this, meta.id))
        messages.add(
            Message(
                id = meta.id,
                threadId = threadId,
                body = body,
                type = meta.type,
                date = meta.date,
                read = meta.read,
                address = address,
                senderName = contactInfo?.displayName ?: address,
                senderPhotoUri = contactInfo?.photoUri ?: "",
                isMms = true,
                attachmentsJson = attachmentsJson,
                subscriptionId = meta.subId,
                status = Message.STATUS_NONE
            )
        )
    }

    // ── Locally queued scheduled messages (Room): latest page only ─────────
    if (cappedOffset == 0) {
        try {
            val queued = App.get().database.messagesDao().getMessagesForThread(threadId)
                .filter { it.isScheduled && it.type == Message.TYPE_QUEUED }
            messages.addAll(queued)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // Sort by time, then provider row ID. Some devices store timestamps with
    // only minute-level precision, so date alone can reverse two messages.
    return messages.sortedWith(compareBy<Message> { it.date }.thenBy { it.id })
}

/** Retry a blank/null SMS body through the individual row URI on quirky OEM providers. */
private fun Context.readSmsBody(cursor: android.database.Cursor, bodyIndex: Int, messageId: Long): String {
    val body = if (bodyIndex >= 0) cursor.getString(bodyIndex).orEmpty() else ""
    if (body.isNotBlank()) return body
    return runCatching {
        contentResolver.query(
            ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, messageId),
            arrayOf(Telephony.Sms.BODY),
            null,
            null,
            null
        )?.use { row ->
            if (row.moveToFirst()) row.getString(0).orEmpty() else ""
        }.orEmpty()
    }.getOrDefault("")
}

/** Get the FROM or TO address for an MMS message. */
private fun Context.getMmsAddress(msgId: Long, msgBox: Int): String {
    val addrUri = Uri.parse("content://mms/$msgId/addr")
    val addrType = if (msgBox == 1) "137" else "151"   // PduHeaders.FROM=137, TO=151
    try {
        contentResolver.query(
            addrUri,
            arrayOf("address"),
            "type = ?",
            arrayOf(addrType),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val addr = cursor.getString(0)
                if (!addr.isNullOrBlank() && addr != "insert-address-token") {
                    return addr
                }
            }
        }
    } catch (e: Exception) {
        // ignore
    }
    return ""
}

/** Mark an entire thread as read in the system telephony provider. */
fun Context.markThreadAsReadInTelephony(threadId: Long) {
    try {
        val values = android.content.ContentValues().apply {
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.SEEN, 1)
        }
        contentResolver.update(
            Telephony.Sms.CONTENT_URI,
            values,
            "${Telephony.Sms.THREAD_ID} = ? AND (${Telephony.Sms.READ} = 0 OR ${Telephony.Sms.SEEN} = 0)",
            arrayOf(threadId.toString())
        )
        // Some device providers ignore bulk updates on the SMS collection URI.
        // Retry any rows left unread through their individual message URIs.
        contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID),
            "${Telephony.Sms.THREAD_ID} = ? AND (${Telephony.Sms.READ} = 0 OR ${Telephony.Sms.SEEN} = 0)",
            arrayOf(threadId.toString()),
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val messageId = cursor.getLong(0)
                runCatching {
                    contentResolver.update(
                        android.content.ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, messageId),
                        values,
                        null,
                        null
                    )
                }
            }
        }
        // Also mark MMS rows for this thread as read. The MmsProvider on some
        // devices (e.g. Sonim) silently ignores a single bulk update on the base
        // URI, so enumerate the rows and update each one individually too.
        try {
            val mmsValues = android.content.ContentValues().apply {
                put("read", 1)
                put("seen", 1)
            }
            contentResolver.update(
                android.net.Uri.parse("content://mms"),
                mmsValues,
                "thread_id = ? AND (read = 0 OR seen = 0)",
                arrayOf(threadId.toString())
            )
            contentResolver.query(
                android.net.Uri.parse("content://mms"),
                arrayOf("_id"),
                "thread_id = ? AND (read = 0 OR seen = 0)",
                arrayOf(threadId.toString()),
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    try {
                        contentResolver.update(
                            android.net.Uri.parse("content://mms/$id"),
                            mmsValues,
                            null,
                            null
                        )
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            // Ignore MMS update failures — best-effort
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }
}

/** Mark an entire thread as unread in the system telephony provider. */
fun Context.markThreadAsUnreadInTelephony(threadId: Long) {
    try {
        val values = android.content.ContentValues().apply {
            put(Telephony.Sms.READ, 0)
            put(Telephony.Sms.SEEN, 0)
        }
        contentResolver.update(
            Telephony.Sms.CONTENT_URI,
            values,
            "${Telephony.Sms.THREAD_ID} = ?",
            arrayOf(threadId.toString())
        )
        // Also mark MMS rows for this thread as unread. The MmsProvider on some
        // devices (e.g. Sonim) silently ignores a single bulk update on the base
        // URI, so enumerate the rows and update each one individually too — but
        // only for rows that are currently read, so we never un-mark messages
        // the user has already seen while leaving genuinely unread ones untouched.
        try {
            val mmsValues = android.content.ContentValues().apply {
                put("read", 0)
                put("seen", 0)
            }
            contentResolver.update(
                android.net.Uri.parse("content://mms"),
                mmsValues,
                "thread_id = ? AND read = 1",
                arrayOf(threadId.toString())
            )
            contentResolver.query(
                android.net.Uri.parse("content://mms"),
                arrayOf("_id"),
                "thread_id = ? AND read = 1",
                arrayOf(threadId.toString()),
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    try {
                        contentResolver.update(
                            android.net.Uri.parse("content://mms/$id"),
                            mmsValues,
                            null,
                            null
                        )
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            // Ignore MMS update failures — best-effort
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }
}

/** Delete all messages in a thread from the system telephony provider. */
fun Context.deleteThreadInTelephony(threadId: Long) {
    try {
        val uri = Uri.parse("content://mms-sms/conversations/$threadId")
        contentResolver.delete(uri, null, null)
    } catch (e: Exception) {
        e.printStackTrace()
    }
}

/**
 * Fetches a single SMS message by its Telephony CP row ID.
 * Returns null if the message no longer exists (e.g. already hard-deleted).
 * Must be called from a background thread.
 */
fun Context.getSmsMessageById(id: Long, contactHelper: ContactHelper): Message? {
    val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id)
    val projection = arrayOf(
        Telephony.Sms._ID,
        Telephony.Sms.THREAD_ID,
        Telephony.Sms.BODY,
        Telephony.Sms.SERVICE_CENTER,
        Telephony.Sms.DATE,
        Telephony.Sms.DATE_SENT,
        Telephony.Sms.TYPE,
        Telephony.Sms.READ,
        Telephony.Sms.ADDRESS,
        Telephony.Sms.STATUS,
        Telephony.Sms.SUBSCRIPTION_ID
    )
    return try {
        contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val address = cursor.getString(cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)) ?: ""
            val type    = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE))
            val contactInfo = if (type == Message.TYPE_INBOX) contactHelper.resolve(address) else null
            Message(
                id             = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms._ID)),
                threadId       = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)),
                body           = cursor.getString(cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)) ?: "",
                type           = type,
                date           = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)),
                dateSent       = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms.DATE_SENT)),
                read           = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.READ)) == 1,
                address        = address,
                senderName     = contactInfo?.displayName ?: address,
                senderPhotoUri = contactInfo?.photoUri ?: "",
                isMms          = false,
                status         = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.STATUS)),
                isEncrypted = com.dpad.messaging.dumber.DumberProtocol.encryptedMarker(cursor.getString(cursor.getColumnIndexOrThrow(Telephony.Sms.SERVICE_CENTER))),
                subscriptionId = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.SUBSCRIPTION_ID))
            )
        }
    } catch (e: Exception) {
        e.printStackTrace()
        null
    }
}
