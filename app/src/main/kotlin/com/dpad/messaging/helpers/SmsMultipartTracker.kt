package com.dpad.messaging.helpers

import android.content.Context

object SmsMultipartTracker {
    private const val PREFS_NAME = "sms_multipart_tracker"

    data class AggregateResult(
        val shouldFinalize: Boolean,
        val isSuccess: Boolean
    )

    @Synchronized
    fun recordSent(
        context: Context,
        messageId: Long,
        totalParts: Int,
        partSuccess: Boolean
    ): AggregateResult {
        return record(context, "sent_", messageId, totalParts, partSuccess)
    }

    @Synchronized
    fun recordDelivered(
        context: Context,
        messageId: Long,
        totalParts: Int,
        partSuccess: Boolean
    ): AggregateResult {
        return record(context, "delivered_", messageId, totalParts, partSuccess)
    }

    private fun record(
        context: Context,
        prefix: String,
        messageId: Long,
        totalParts: Int,
        partSuccess: Boolean
    ): AggregateResult {
        if (messageId <= 0L) return AggregateResult(shouldFinalize = true, isSuccess = partSuccess)
        val safeTotal = totalParts.coerceAtLeast(1)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = "$prefix$messageId"
        val doneKey = "${key}_done"
        pruneDoneKeys(prefs)
        if (prefs.contains(doneKey)) {
            return AggregateResult(shouldFinalize = false, isSuccess = false)
        }
        val raw = prefs.getString(key, null)

        var total = safeTotal
        var reported = 0
        var failures = 0

        if (!raw.isNullOrBlank()) {
            val parts = raw.split('|')
            total = parts.getOrNull(0)?.toIntOrNull()?.coerceAtLeast(1) ?: safeTotal
            reported = parts.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            failures = parts.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            if (safeTotal > total) total = safeTotal
        }

        reported += 1
        if (!partSuccess) failures += 1

        val shouldFinalize = failures > 0 || reported >= total
        return if (shouldFinalize) {
            prefs.edit().remove(key).putString(doneKey, System.currentTimeMillis().toString()).commit()
            AggregateResult(shouldFinalize = true, isSuccess = failures == 0)
        } else {
            prefs.edit().putString(key, "$total|$reported|$failures").commit()
            AggregateResult(shouldFinalize = false, isSuccess = false)
        }
    }

    private fun pruneDoneKeys(prefs: android.content.SharedPreferences) {
        val cutoff = System.currentTimeMillis() - DONE_RETENTION_MS
        val editor = prefs.edit()
        var changed = false
        prefs.all.forEach { (key, value) ->
            if (!key.endsWith("_done")) return@forEach
            val timestamp = (value as? String)?.toLongOrNull()
            if (timestamp == null || timestamp < cutoff) {
                editor.remove(key)
                changed = true
            }
        }
        if (changed) editor.commit()
    }

    private const val DONE_RETENTION_MS = 7L * 24 * 60 * 60 * 1000
}
