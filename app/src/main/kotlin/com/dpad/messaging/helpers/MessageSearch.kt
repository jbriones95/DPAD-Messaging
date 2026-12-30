package com.dpad.messaging.helpers

import android.content.Context
import android.net.Uri
import android.provider.Telephony
import com.dpad.messaging.App

/** A message whose text matched an inbox search. */
data class MessageSearchMatch(
    val threadId: Long,
    val snippet: String,
    val date: Long,
    val messageId: Long = 0L,
    val isMms: Boolean = false
)

private const val MAX_SMS_MATCHES = 200
private const val MAX_MMS_SUBJECT_MATCHES = 100
private const val MAX_MMS_PART_MATCHES = 100
private const val MAX_SNIPPET_CHARS = 180

/**
 * Searches the system SMS/MMS databases for [query] without loading message
 * history into memory. The provider performs the LIKE filtering in SQLite and
 * only matching rows are returned; call from a background thread.
 */
suspend fun Context.searchMessages(query: String): Map<Long, MessageSearchMatch> {
    val text = query.trim()
    if (text.length < 2) return emptyMap()
    val pattern = "%" + text
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_") + "%"
    val matches = linkedMapOf<Long, MessageSearchMatch>()

    fun consider(match: MessageSearchMatch) {
        if (match.threadId <= 0L || match.snippet.isBlank()) return
        val existing = matches[match.threadId]
        if (existing == null || match.date > existing.date) {
            matches[match.threadId] = match
        }
    }

    val recycledMmsIds = runCatching {
        App.get().database.messagesDao().getRecycleBinMessages()
            .filter { it.isMms }
            .mapTo(HashSet()) { entry ->
                entry.providerId.takeIf { id -> id > 0L } ?: -entry.id
            }
    }.getOrDefault(emptySet())

    runCatching {
        contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE
            ),
            "${Telephony.Sms.BODY} LIKE ? ESCAPE '\\'",
            arrayOf(pattern),
            "${Telephony.Sms.DATE} DESC"
        )?.use { cursor ->
            val idxId = cursor.getColumnIndex(Telephony.Sms._ID)
            val idxThread = cursor.getColumnIndex(Telephony.Sms.THREAD_ID)
            val idxBody = cursor.getColumnIndex(Telephony.Sms.BODY)
            val idxDate = cursor.getColumnIndex(Telephony.Sms.DATE)
            if (idxThread < 0 || idxBody < 0) return@use
            var count = 0
            while (cursor.moveToNext() && count < MAX_SMS_MATCHES) {
                val threadId = if (cursor.isNull(idxThread)) -1L else cursor.getLong(idxThread)
                val body = cursor.getString(idxBody).orEmpty()
                if (threadId <= 0L || body.isBlank()) continue
                consider(
                    MessageSearchMatch(
                        threadId = threadId,
                        snippet = body.toSearchSnippet(),
                        date = if (idxDate >= 0 && !cursor.isNull(idxDate)) cursor.getLong(idxDate) else 0L,
                        messageId = if (idxId >= 0 && !cursor.isNull(idxId)) cursor.getLong(idxId) else 0L,
                        isMms = false
                    )
                )
                count++
            }
        }
    }

    // MMS subjects are stored on the mms row itself.
    runCatching {
        contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id", "thread_id", "sub", "date"),
            "sub LIKE ? ESCAPE '\\'",
            arrayOf(pattern),
            "date DESC"
        )?.use { cursor ->
            val idxId = cursor.getColumnIndex("_id")
            val idxThread = cursor.getColumnIndex("thread_id")
            val idxSubject = cursor.getColumnIndex("sub")
            val idxDate = cursor.getColumnIndex("date")
            if (idxThread < 0 || idxSubject < 0) return@use
            var count = 0
            while (cursor.moveToNext() && count < MAX_MMS_SUBJECT_MATCHES) {
                val messageId = if (idxId >= 0 && !cursor.isNull(idxId)) cursor.getLong(idxId) else 0L
                if (messageId in recycledMmsIds) continue
                val threadId = if (cursor.isNull(idxThread)) -1L else cursor.getLong(idxThread)
                val subject = cursor.getString(idxSubject).orEmpty()
                if (threadId <= 0L || subject.isBlank()) continue
                consider(
                    MessageSearchMatch(
                        threadId = threadId,
                        snippet = subject.toSearchSnippet(),
                        date = if (idxDate >= 0 && !cursor.isNull(idxDate)) cursor.getLong(idxDate) * 1000L else 0L,
                        messageId = messageId,
                        isMms = true
                    )
                )
                count++
            }
        }
    }

    // MMS text lives in text/* parts. If a provider does not support querying
    // the part table directly the surrounding runCatching leaves SMS search
    // working; no conversation history is scanned into memory.
    runCatching {
        val partRows = mutableListOf<Pair<Long, String>>()
        contentResolver.query(
            Uri.parse("content://mms/part"),
            arrayOf("mid", "text"),
            "ct LIKE 'text/%' AND text LIKE ? ESCAPE '\\'",
            arrayOf(pattern),
            null
        )?.use { cursor ->
            val idxMid = cursor.getColumnIndex("mid")
            val idxText = cursor.getColumnIndex("text")
            if (idxMid < 0 || idxText < 0) return@use
            while (cursor.moveToNext() && partRows.size < MAX_MMS_PART_MATCHES) {
                val mid = if (cursor.isNull(idxMid)) -1L else cursor.getLong(idxMid)
                val body = cursor.getString(idxText).orEmpty()
                if (mid > 0L && body.isNotBlank()) partRows.add(mid to body)
            }
        }
        val mmsMeta = hashMapOf<Long, Pair<Long, Long>?>()
        for ((mid, body) in partRows) {
            if (mid in recycledMmsIds) continue
            val meta = mmsMeta.getOrPut(mid) {
                runCatching {
                    contentResolver.query(
                        Uri.parse("content://mms/$mid"),
                        arrayOf("thread_id", "date"),
                        null,
                        null,
                        null
                    )?.use { cursor ->
                        if (!cursor.moveToFirst()) return@use null
                        val threadId = if (cursor.isNull(0)) -1L else cursor.getLong(0)
                        val dateSeconds = if (cursor.isNull(1)) 0L else cursor.getLong(1)
                        threadId to dateSeconds * 1000L
                    }
                }.getOrNull()
            } ?: continue
            consider(
                MessageSearchMatch(
                    threadId = meta.first,
                    snippet = body.toSearchSnippet(),
                    date = meta.second,
                    messageId = mid,
                    isMms = true
                )
            )
        }
    }

    return matches
}


/**
 * Searches SMS and MMS messages in a single conversation, newest first.
 * Like [searchMessages], filtering happens in the provider's SQLite query.
 */
suspend fun Context.searchThreadMessages(
    threadId: Long,
    query: String,
    limit: Int = MAX_SMS_MATCHES
): List<MessageSearchMatch> {
    if (threadId <= 0L) return emptyList()
    val text = query.trim()
    if (text.length < 2) return emptyList()
    val pattern = "%" + text
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_") + "%"
    val byMessage = linkedMapOf<Pair<Long, Boolean>, MessageSearchMatch>()

    fun consider(match: MessageSearchMatch) {
        if (match.snippet.isBlank()) return
        val key = match.messageId to match.isMms
        if (key !in byMessage) byMessage[key] = match
    }

    val recycledMmsIds = runCatching {
        App.get().database.messagesDao().getRecycleBinMessages()
            .filter { it.isMms }
            .mapTo(HashSet()) { entry ->
                entry.providerId.takeIf { id -> id > 0L } ?: -entry.id
            }
    }.getOrDefault(emptySet())

    runCatching {
        contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE
            ),
            "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.BODY} LIKE ? ESCAPE '\\'",
            arrayOf(threadId.toString(), pattern),
            "${Telephony.Sms.DATE} DESC"
        )?.use { cursor ->
            val idxId = cursor.getColumnIndex(Telephony.Sms._ID)
            val idxBody = cursor.getColumnIndex(Telephony.Sms.BODY)
            val idxDate = cursor.getColumnIndex(Telephony.Sms.DATE)
            if (idxBody < 0) return@use
            while (cursor.moveToNext() && byMessage.size < limit) {
                val body = cursor.getString(idxBody).orEmpty()
                if (body.isBlank()) continue
                consider(
                    MessageSearchMatch(
                        threadId = threadId,
                        snippet = body.toSearchSnippet(),
                        date = if (idxDate >= 0 && !cursor.isNull(idxDate)) cursor.getLong(idxDate) else 0L,
                        messageId = if (idxId >= 0 && !cursor.isNull(idxId)) cursor.getLong(idxId) else 0L,
                        isMms = false
                    )
                )
            }
        }
    }

    runCatching {
        contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id", "thread_id", "sub", "date"),
            "thread_id = ? AND sub LIKE ? ESCAPE '\\'",
            arrayOf(threadId.toString(), pattern),
            "date DESC"
        )?.use { cursor ->
            val idxId = cursor.getColumnIndex("_id")
            val idxSubject = cursor.getColumnIndex("sub")
            val idxDate = cursor.getColumnIndex("date")
            if (idxSubject < 0) return@use
            while (cursor.moveToNext() && byMessage.size < limit) {
                val messageId = if (idxId >= 0 && !cursor.isNull(idxId)) cursor.getLong(idxId) else 0L
                if (messageId in recycledMmsIds) continue
                val subject = cursor.getString(idxSubject).orEmpty()
                if (subject.isBlank()) continue
                consider(
                    MessageSearchMatch(
                        threadId = threadId,
                        snippet = subject.toSearchSnippet(),
                        date = if (idxDate >= 0 && !cursor.isNull(idxDate)) cursor.getLong(idxDate) * 1000L else 0L,
                        messageId = messageId,
                        isMms = true
                    )
                )
            }
        }
    }

    runCatching {
        val partRows = mutableListOf<Pair<Long, String>>()
        contentResolver.query(
            Uri.parse("content://mms/part"),
            arrayOf("mid", "text"),
            "ct LIKE 'text/%' AND text LIKE ? ESCAPE '\\'",
            arrayOf(pattern),
            null
        )?.use { cursor ->
            val idxMid = cursor.getColumnIndex("mid")
            val idxText = cursor.getColumnIndex("text")
            if (idxMid < 0 || idxText < 0) return@use
            while (cursor.moveToNext() && partRows.size < MAX_MMS_PART_MATCHES) {
                val mid = if (cursor.isNull(idxMid)) -1L else cursor.getLong(idxMid)
                val body = cursor.getString(idxText).orEmpty()
                if (mid > 0L && body.isNotBlank()) partRows.add(mid to body)
            }
        }
        for ((mid, body) in partRows) {
            if (mid in recycledMmsIds || byMessage.size >= limit) continue
            val meta = runCatching {
                contentResolver.query(
                    Uri.parse("content://mms/$mid"),
                    arrayOf("thread_id", "date"),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val rowThreadId = if (cursor.isNull(0)) -1L else cursor.getLong(0)
                    if (rowThreadId != threadId) return@use null
                    val dateSeconds = if (cursor.isNull(1)) 0L else cursor.getLong(1)
                    dateSeconds * 1000L
                }
            }.getOrNull() ?: continue
            consider(
                MessageSearchMatch(
                    threadId = threadId,
                    snippet = body.toSearchSnippet(),
                    date = meta,
                    messageId = mid,
                    isMms = true
                )
            )
        }
    }

    return byMessage.values.sortedWith(
        compareByDescending<MessageSearchMatch> { it.date }
            .thenByDescending { it.messageId }
    ).take(limit)
}

private fun String.toSearchSnippet(): String {
    val normalized = replace(Regex("\\s+"), " ").trim()
    return if (normalized.length <= MAX_SNIPPET_CHARS) normalized
    else normalized.take(MAX_SNIPPET_CHARS - 1).trimEnd() + "…"
}
