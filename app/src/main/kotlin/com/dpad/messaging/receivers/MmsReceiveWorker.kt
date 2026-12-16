package com.dpad.messaging.receivers

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dpad.messaging.App
import com.dpad.messaging.BuildConfig
import com.dpad.messaging.events.RefreshConversations
import com.dpad.messaging.events.RefreshMessages
import com.dpad.messaging.helpers.MessageCache
import com.dpad.messaging.helpers.MmsHelper
import com.dpad.messaging.helpers.MmsDownloadPolicy
import com.dpad.messaging.helpers.MmsPartCache
import com.dpad.messaging.helpers.NotificationHelper
import com.dpad.messaging.helpers.PhoneNumberMatcher
import com.dpad.messaging.helpers.SmsWhitelistManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus

/** Durable post-download processing for platform-retrieved MMS messages. */
class MmsReceiveWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = NotificationHelper.receivingNotification(applicationContext)
        // Passing a foreground-service type requires it to be declared in the
        // merged manifest. Remote messaging only exists from Android 14; on
        // API 29-33 startForeground(id, notification, type) would throw.
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(
                FOREGROUND_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            )
        } else {
            ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notification)
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val requestedId = inputData.getLong(KEY_MESSAGE_ID, -1L)
        val msgId = if (requestedId > 0L) requestedId else findNewestFinalMms()
        if (msgId <= 0L) {
            if (runAttemptCount >= MAX_ATTEMPTS - 1) showPendingDownload(applicationContext)
            return@withContext if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }

        val row = queryFinalRow(msgId)
        if (row == null) {
            if (runAttemptCount >= MAX_ATTEMPTS - 1) showPendingDownload(applicationContext, msgId)
            return@withContext if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }

        try {
            if (processRow(msgId, row)) Result.success()
            else if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        } catch (cancelled: CancellationException) {
            // Never convert cancellation into an extra retry/failure attempt.
            throw cancelled
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) {
                android.util.Log.e(TAG, "MMS processing failed for $msgId", error)
            }
            if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    private suspend fun processRow(msgId: Long, row: MmsRow): Boolean {
        // Older builds used the synthetic Long.MAX_VALUE thread for the
        // notification-ind placeholder. Remove that stale notification when
        // the corresponding final MMS becomes available.
        NotificationHelper.cancelNotification(
            applicationContext,
            NotificationHelper.threadNotificationId(Long.MAX_VALUE)
        )
        MmsDownloadPolicy.cancelPendingNotification(applicationContext, msgId)

        val from = getFromAddress(msgId)
        if (from.isBlank()) {
            // Unknown sender (including insert-address-token rows) must never be
            // treated as a whitelist miss and deleted. Keep the message; just
            // skip the alert until the address can be resolved.
            MessageCache.invalidate(row.threadId)
            refresh(row.threadId)
            return true
        }
        val filterResult = SmsWhitelistManager.check(applicationContext, from)
        if (!filterResult.allowed) {
            applicationContext.contentResolver.delete("content://mms/$msgId".toUri(), null, null)
            refresh(row.threadId)
            return true
        }

        MmsPartCache.remove(msgId)
        if (!MmsHelper.hasDisplayableContent(applicationContext, msgId, row.subject) &&
            MmsHelper.hasMmsParts(applicationContext, msgId) == false
        ) {
            // Parts are re-pointed to the final row ID asynchronously. Retry a
            // few times before treating this as an empty receipt/notice.
            if (runAttemptCount < MAX_ATTEMPTS - 1) return false
            applicationContext.contentResolver.delete("content://mms/$msgId".toUri(), null, null)
            MessageCache.invalidate(row.threadId)
            refresh(row.threadId)
            return true
        }
        val body = MmsHelper.getMmsDisplayBody(applicationContext, msgId, row.subject)
        val blockedNumbers = App.get().database.blockedNumbersDao().getAll()
        val blockedKeywords = App.get().database.blockedKeywordsDao().getAll()
        val blockedByNumber = blockedNumbers.any { PhoneNumberMatcher.equivalent(it.number, from) }
        val blockedByKeyword = blockedKeywords.any { body.contains(it.keyword, ignoreCase = true) }

        if (!blockedByNumber && !blockedByKeyword && from.isNotBlank() && claimNotification(applicationContext, msgId)) {
            val senderName = App.get().contactHelper.getDisplayName(from)
            NotificationHelper.showIncomingNotification(
                applicationContext,
                row.threadId,
                senderName,
                from,
                body,
                row.subscriptionId
            )
        }

        MessageCache.invalidate(row.threadId)
        refresh(row.threadId)
        if (BuildConfig.DEBUG) {
            android.util.Log.d(TAG, "processed msgId=$msgId threadId=${row.threadId} from=$from")
        }
        return true
    }

    /** Claims the one incoming-MMS notification for [msgId] across duplicate workers. */
    private fun claimNotification(context: Context, msgId: Long): Boolean {
        val prefs = context.getSharedPreferences("mms_receive", Context.MODE_PRIVATE)
        return synchronized(NotificationClaimLock) {
            if (prefs.getLong(KEY_LAST_NOTIFIED_ID, -1L) == msgId) {
                false
            } else {
                prefs.edit().putLong(KEY_LAST_NOTIFIED_ID, msgId).apply()
                true
            }
        }
    }

    private fun refresh(threadId: Long) {
        EventBus.getDefault().post(RefreshConversations())
        EventBus.getDefault().post(RefreshMessages(threadId))
    }

    private fun queryFinalRow(msgId: Long): MmsRow? {
        return applicationContext.contentResolver.query(
            Uri.parse("content://mms/$msgId"),
            arrayOf("thread_id", "m_type", "msg_box", "sub", "sub_id"),
            null,
            null,
            null
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val threadId = cursor.getLong(0)
            val type = cursor.getInt(1)
            val box = cursor.getInt(2)
            if (type != MMS_RETRIEVE_CONF || box != MMS_INBOX || threadId <= 0L || threadId == Long.MAX_VALUE) {
                null
            } else {
                val subIndex = cursor.getColumnIndex("sub_id")
                val subId = if (subIndex >= 0 && !cursor.isNull(subIndex)) cursor.getInt(subIndex) else -1
                MmsRow(threadId, cursor.getString(3).orEmpty(), subId)
            }
        }
    }

    /** Surfaces a still-pending MMS as downloadable instead of dropping it silently. */
    private fun showPendingDownload(context: Context, preferredId: Long = -1L) {
        val targetId = if (preferredId > 0L) preferredId else findNewestPendingNotification()?.first ?: -1L
        if (targetId <= 0L) return
        val subscriptionId = findNewestPendingNotification(targetId)?.second ?: -1
        NotificationHelper.showPendingMmsNotification(context, targetId, subscriptionId)
    }

    private fun findNewestPendingNotification(specificId: Long = -1L): Pair<Long, Int>? {
        val cutoff = (System.currentTimeMillis() - FALLBACK_WINDOW_MS) / 1000L
        val uri = if (specificId > 0L) Uri.parse("content://mms/$specificId")
        else Uri.parse("content://mms")
        val selection = if (specificId > 0L) "m_type = 130 AND msg_box = 1"
        else "m_type = 130 AND msg_box = 1 AND date > ?"
        val args = if (specificId > 0L) null else arrayOf(cutoff.toString())
        return runCatching {
            applicationContext.contentResolver.query(
                uri, arrayOf("_id", "sub_id"), selection, args, "date DESC"
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val subIndex = cursor.getColumnIndex("sub_id")
                val subId = if (subIndex >= 0 && !cursor.isNull(subIndex)) cursor.getInt(subIndex) else -1
                cursor.getLong(0) to subId
            }
        }.getOrNull()
    }

    private fun findNewestFinalMms(): Long {
        val cutoff = (System.currentTimeMillis() - FALLBACK_WINDOW_MS) / 1000L
        return applicationContext.contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id"),
            "m_type = ? AND msg_box = ? AND thread_id > 0 AND thread_id != ? AND date > ?",
            arrayOf(MMS_RETRIEVE_CONF.toString(), MMS_INBOX.toString(), Long.MAX_VALUE.toString(), cutoff.toString()),
            "date DESC"
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else -1L } ?: -1L
    }

    private fun getFromAddress(msgId: Long): String {
        return applicationContext.contentResolver.query(
            Uri.parse("content://mms/$msgId/addr"),
            arrayOf("address"),
            "type = ?",
            arrayOf(MMS_FROM_TYPE.toString()),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0).orEmpty().takeUnless { it == "insert-address-token" }.orEmpty()
            else ""
        } ?: ""
    }

    data class MmsRow(val threadId: Long, val subject: String, val subscriptionId: Int = -1)

    companion object {
        private const val TAG = "DPAD_MSG"
        private const val FOREGROUND_NOTIFICATION_ID = 2_000_000_002
        private const val KEY_MESSAGE_ID = "message_id"
        private const val MAX_ATTEMPTS = 3
        private const val FALLBACK_WINDOW_MS = 600_000L
        private const val MMS_INBOX = 1
        private const val MMS_RETRIEVE_CONF = 132
        private const val MMS_FROM_TYPE = 137
        private const val KEY_LAST_NOTIFIED_ID = "last_notified_mms_id"
        private val NotificationClaimLock = Any()

        fun enqueue(context: Context, messageId: Long) {
            val request = OneTimeWorkRequestBuilder<MmsReceiveWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(workDataOf(KEY_MESSAGE_ID to messageId))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "mms-receive-$messageId",
                ExistingWorkPolicy.KEEP,
                request
            )
        }

        fun enqueueFallback(context: Context) {
            val request = OneTimeWorkRequestBuilder<MmsReceiveWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "mms-receive-fallback",
                ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}
