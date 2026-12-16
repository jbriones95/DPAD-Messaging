package com.dpad.messaging.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import androidx.core.app.RemoteInput
import com.dpad.messaging.App
import com.dpad.messaging.events.RefreshConversations
import com.dpad.messaging.events.RefreshMessages
import com.dpad.messaging.extensions.markThreadAsReadInTelephony
import com.dpad.messaging.extensions.resolveThreadInfo
import com.dpad.messaging.helpers.AppCoroutineScopes
import com.dpad.messaging.helpers.MessageSenders
import com.dpad.messaging.helpers.NotificationHelper
import com.dpad.messaging.models.Draft
import kotlinx.coroutines.launch
import org.greenrobot.eventbus.EventBus

/**
 * Handles the "Reply" notification action (inline RemoteInput reply).
 *
 * The reply keeps the originating SIM and full recipient list. The thread is
 * only marked read and the notification only cleared after a confirmed send;
 * on failure the reply text is kept as the thread draft.
 */
class DirectReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val replyText = results.getCharSequence(NotificationHelper.REPLY_KEY)
            ?.toString()?.trim() ?: return
        if (replyText.isBlank()) return

        val threadId = intent.getLongExtra(MarkAsReadReceiver.EXTRA_THREAD_ID, -1L)
        val notifId = intent.getIntExtra(MarkAsReadReceiver.EXTRA_NOTIFICATION_ID, -1)
        val phoneNumber = intent.getStringExtra(NotificationHelper.EXTRA_PHONE_NUMBER) ?: return
        val extraSubscriptionId = intent.getIntExtra(EXTRA_SUBSCRIPTION_ID, -1)
        if (threadId == -1L) return

        val pendingResult = goAsync()
        AppCoroutineScopes.io.launch {
            var sendSucceeded = false
            try {
                val subscriptionId = intent.getIntExtra(NotificationHelper.EXTRA_SUBSCRIPTION_ID, -1)
                    .takeIf { it >= 0 } ?: resolveThreadSubscription(context, threadId)
                val recipients = runCatching {
                    context.resolveThreadInfo(threadId, App.get().contactHelper)?.recipients
                }.getOrNull()?.filter { it.isNotBlank() }
                    ?.ifEmpty { listOf(phoneNumber) }
                    ?: listOf(phoneNumber)
                sendSucceeded = if (recipients.size > 1) {
                    MessageSenders.unified.sendGroupSmsFanout(
                        context = context,
                        recipients = recipients,
                        body = replyText,
                        fallbackThreadId = threadId,
                        subscriptionId = subscriptionId
                    )
                    true
                } else {
                    MessageSenders.unified.sendSms(
                        context = context,
                        phoneNumber = recipients.first(),
                        body = replyText,
                        threadId = threadId,
                        subscriptionId = subscriptionId
                    )
                }
                if (sendSucceeded) {
                    App.get().database.messagesDao().markThreadRead(threadId)
                    App.get().database.conversationsDao().markAsRead(threadId)
                    context.markThreadAsReadInTelephony(threadId)
                    EventBus.getDefault().post(RefreshMessages(threadId))
                    EventBus.getDefault().post(RefreshConversations())
                } else {
                    // Keep the reply text as a draft instead of losing it.
                    runCatching {
                        App.get().database.draftsDao().insertDraft(
                            Draft(threadId = threadId, body = replyText, subscriptionId = subscriptionId)
                        )
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("DPAD_MSG", "DirectReplyReceiver: inline reply failed", e)
                runCatching {
                    App.get().database.draftsDao().insertDraft(
                        Draft(threadId = threadId, body = replyText)
                    )
                }
            } finally {
                if (sendSucceeded && notifId != -1) {
                    NotificationHelper.cancelNotification(context, notifId)
                }
                pendingResult.finish()
            }
        }
    }

    private fun resolveThreadSubscription(context: Context, threadId: Long): Int {
        val smsSub = runCatching {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.SUBSCRIPTION_ID),
                "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.TYPE} = ?",
                arrayOf(threadId.toString(), Telephony.Sms.MESSAGE_TYPE_INBOX.toString()),
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getInt(0) else -1
            }
        }.getOrNull() ?: -1
        if (smsSub >= 0) return smsSub
        return runCatching {
            context.contentResolver.query(
                Telephony.Mms.CONTENT_URI,
                arrayOf(Telephony.Mms.SUBSCRIPTION_ID),
                "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.MESSAGE_BOX} = ?",
                arrayOf(threadId.toString(), Telephony.Mms.MESSAGE_BOX_INBOX.toString()),
                "${Telephony.Mms.DATE} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getInt(0) else -1
            }
        }.getOrNull() ?: -1
    }

    companion object {
        const val EXTRA_SUBSCRIPTION_ID = "extra_subscription_id"
    }
}
