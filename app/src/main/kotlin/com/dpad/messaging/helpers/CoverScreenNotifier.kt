package com.dpad.messaging.helpers

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.Log
import androidx.core.content.ContextCompat
import com.dpad.messaging.R
import java.lang.reflect.Proxy
import java.util.Date

/**
 * Best-effort Kyocera cover-screen alerts. The OEM classes are reached by
 * reflection so the app remains a normal no-op on every other device.
 */
object CoverScreenNotifier {
    private const val TAG = "DPADCover"
    private const val LAYOUT_RICH_CARD = 0x010900AF
    private const val CATEGORY_MESSAGE = 2
    private const val PRIORITY = 0
    private const val CARD_DURATION_MS = 15_000
    private const val MAX_CHARS = 120

    private val main = Handler(Looper.getMainLooper())
    private data class Alert(val sender: String, val body: String, val forceFull: Boolean = false)
    private val active = LinkedHashMap<Int, Alert>()
    private var screenReceiver: BroadcastReceiver? = null
    private var coverCallback: Any? = null
    private var lastShownAt = 0L

    fun isAvailable(context: Context): Boolean = runCatching {
        Class.forName("jp.kyocera.sublcd.SubLcdManager")
        Class.forName("jp.kyocera.sublcd.SubLcdNotificationExtender")
        true
    }.getOrDefault(false)

    fun notify(context: Context, id: Int, text: String) {
        val app = context.applicationContext
        main.post {
            val alert = Alert(app.getString(R.string.app_name), text, forceFull = true)
            active.remove(id)
            active[id] = alert
            startWatching(app)
            show(app, id, alert)
        }
    }

    fun notifyMessage(context: Context, id: Int, sender: String, body: String) {
        val app = context.applicationContext
        main.post {
            val alert = Alert(sender, body)
            active.remove(id)
            active[id] = alert
            startWatching(app)
            show(app, id, alert)
        }
    }

    fun cancel(context: Context, id: Int) {
        val app = context.applicationContext
        main.post {
            active.remove(id)
            cancelCard(app, id)
            if (active.isEmpty()) {
                lastShownAt = 0L
                stopWatching(app)
            }
        }
    }

    private fun formatAlert(context: Context, alert: Alert): String = when {
        alert.forceFull -> alert.body
        Prefs.get().lockScreenPrivacy == Prefs.PRIVACY_NONE ->
            context.getString(R.string.new_message)
        Prefs.get().lockScreenPrivacy == Prefs.PRIVACY_SENDER_ONLY -> alert.sender
        else -> "${alert.sender}: ${alert.body}"
    }

    private fun show(context: Context, id: Int, alert: Alert) {
        lastShownAt = SystemClock.elapsedRealtime()
        val time = DateFormat.getTimeFormat(context).format(Date())
        val line = "$time · ${formatAlert(context, alert).take(MAX_CHARS)}"
        post(context, id, line, CARD_DURATION_MS)
    }

    private fun maybeReshow(context: Context) {
        if (active.isEmpty()) return
        if (SystemClock.elapsedRealtime() - lastShownAt < CARD_DURATION_MS) return
        val latest = active.entries.last()
        show(context, latest.key, latest.value)
    }

    private fun startWatching(context: Context) {
        if (coverCallback == null) registerCoverCallback(context)
        if (screenReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> maybeReshow(c)
                    Intent.ACTION_SCREEN_ON -> {
                        active.keys.forEach { cancelCard(c, it) }
                        lastShownAt = 0L
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.onSuccess { screenReceiver = receiver }
    }

    private fun registerCoverCallback(context: Context) {
        runCatching {
            val managerClass = Class.forName("jp.kyocera.sublcd.SubLcdManager")
            val callbackClass = Class.forName("jp.kyocera.sublcd.ISubLcdCallback")
            val callback = Proxy.newProxyInstance(
                CoverScreenNotifier::class.java.classLoader,
                arrayOf(callbackClass)
            ) { _, method, args ->
                when (method.name) {
                    "onScreenStateChanged" -> {
                        if (args?.firstOrNull() == 1) main.post { maybeReshow(context) }
                        null
                    }
                    "onKeyDown", "onKeyUp", "onKeyLongPress", "onKeyMultiple" -> false
                    else -> null
                }
            }
            val manager = managerClass.getMethod("getInstance", Context::class.java).invoke(null, context)
            managerClass.getMethod("registerCallback", callbackClass).invoke(manager, callback)
            coverCallback = callback
        }.onFailure {
            Log.d(TAG, "cover callback unavailable: ${it.javaClass.simpleName}")
        }
    }

    private fun stopWatching(context: Context) {
        coverCallback?.let { callback ->
            runCatching {
                val managerClass = Class.forName("jp.kyocera.sublcd.SubLcdManager")
                val callbackClass = Class.forName("jp.kyocera.sublcd.ISubLcdCallback")
                val manager = managerClass.getMethod("getInstance", Context::class.java).invoke(null, context)
                managerClass.getMethod("unregisterCallback", callbackClass).invoke(manager, callback)
            }
        }
        coverCallback = null
        screenReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        screenReceiver = null
    }

    private fun post(context: Context, id: Int, text: String, durationMs: Int) {
        runCatching {
            val managerClass = Class.forName("jp.kyocera.sublcd.SubLcdManager")
            val manager = managerClass.getMethod("getInstance", Context::class.java).invoke(null, context)
            managerClass.getMethod("notify", Int::class.javaPrimitiveType, Notification::class.java)
                .invoke(manager, id, buildCard(context, text, durationMs))
        }.onFailure {
            Log.d(TAG, "cover notify unavailable: ${it.javaClass.simpleName}")
        }
    }

    @Suppress("DEPRECATION")
    private fun buildCard(context: Context, text: String, durationMs: Int): Notification {
        val extenderClass = Class.forName("jp.kyocera.sublcd.SubLcdNotificationExtender")
        val extender = extenderClass.getConstructor(Context::class.java).newInstance(context)
        extenderClass.getMethod("setCategory", Int::class.javaPrimitiveType).invoke(extender, CATEGORY_MESSAGE)
        extenderClass.getMethod("setLayout", Int::class.javaPrimitiveType).invoke(extender, LAYOUT_RICH_CARD)
        extenderClass.getMethod("setPriority", Int::class.javaPrimitiveType).invoke(extender, PRIORITY)
        extenderClass.getMethod("setIcon", Int::class.javaPrimitiveType).invoke(extender, R.drawable.ic_new_message)
        extenderClass.getMethod("setText", CharSequence::class.java).invoke(extender, text)
        extenderClass.getMethod("setDuration", Int::class.javaPrimitiveType).invoke(extender, durationMs)

        val builder = Notification.Builder(context)
            .setSmallIcon(R.drawable.ic_new_message)
            .setContentText(text)
        Notification.Builder::class.java
            .getMethod("extend", Notification.Extender::class.java)
            .invoke(builder, extender)
        return builder.build()
    }

    private fun cancelCard(context: Context, id: Int) {
        runCatching {
            val managerClass = Class.forName("jp.kyocera.sublcd.SubLcdManager")
            val manager = managerClass.getMethod("getInstance", Context::class.java).invoke(null, context)
            managerClass.getMethod("cancel", Int::class.javaPrimitiveType).invoke(manager, id)
        }
    }
}
