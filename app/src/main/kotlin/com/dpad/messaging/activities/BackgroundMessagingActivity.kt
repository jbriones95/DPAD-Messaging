package com.dpad.messaging.activities

import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.provider.Telephony
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import com.dpad.messaging.App
import com.dpad.messaging.R
import com.dpad.messaging.databinding.ActivityBackgroundMessagingBinding
import com.dpad.messaging.helpers.CoverScreenNotifier
import com.dpad.messaging.helpers.ThemeManager

class BackgroundMessagingActivity : BaseActivity() {

    private lateinit var binding: ActivityBackgroundMessagingBinding
    private var paddingH = 0
    private var paddingV = 0
    private var rowMinH = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyAccentColor(this)
        binding = ActivityBackgroundMessagingBinding.inflate(layoutInflater)
        setContentView(binding.root)

        paddingH = resources.getDimensionPixelSize(R.dimen.padding_medium)
        paddingV = resources.getDimensionPixelSize(R.dimen.padding_small)
        rowMinH = resources.getDimensionPixelSize(R.dimen.conversation_item_height)
        binding.btnBack.setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        buildRows()
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK || keyCode == android.view.KeyEvent.KEYCODE_STAR) {
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun buildRows() {
        val container = binding.rowsContainer
        val focusedTag = container.focusedChild?.tag as? String
        container.removeAllViews()

        val defaultSms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_SMS)
        } else {
            Telephony.Sms.getDefaultSmsPackage(this) == packageName
        }
        val unrestricted = getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(packageName)
        val notifications = NotificationManagerCompat.from(this).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                getSystemService(NotificationManager::class.java)
                    .getNotificationChannel(App.messageChannelId())
                    ?.importance != NotificationManager.IMPORTANCE_NONE)
        val coverAvailable = CoverScreenNotifier.isAvailable(this)

        sectionHeader(container, getString(R.string.closed_phone_status_title))
        statusRow(
            container,
            getString(R.string.closed_phone_default_app),
            getString(if (defaultSms) R.string.yes else R.string.no)
        ) { openDefaultSmsSettings() }
        statusRow(
            container,
            getString(R.string.closed_phone_battery),
            getString(if (unrestricted) R.string.battery_unrestricted else R.string.battery_optimized)
        ) { openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        statusRow(
            container,
            getString(R.string.closed_phone_notifications),
            getString(if (notifications) R.string.yes else R.string.no)
        ) { openNotificationSettings() }
        statusRow(
            container,
            getString(R.string.closed_phone_cover),
            getString(if (coverAvailable) R.string.cover_available else R.string.cover_unavailable)
        ) {
            if (coverAvailable) {
                val previewId = 2_000_000_002
                CoverScreenNotifier.notify(
                    this,
                    previewId,
                    getString(R.string.cover_alert_preview)
                )
                Toast.makeText(this, R.string.cover_alert_sent, Toast.LENGTH_SHORT).show()
                // One-shot preview: clear it so it cannot be re-shown forever.
                container.postDelayed({ CoverScreenNotifier.cancel(this, previewId) }, 15_000L)
            } else {
                Toast.makeText(this, R.string.cover_unavailable, Toast.LENGTH_SHORT).show()
            }
        }

        if (focusedTag != null) {
            container.post {
                for (i in 0 until container.childCount) {
                    val child = container.getChildAt(i)
                    if (child.tag == focusedTag) {
                        child.requestFocus()
                        break
                    }
                }
            }
        }
    }

    private fun sectionHeader(container: LinearLayout, text: String) {
        val view = TextView(this).apply {
            this.text = text.uppercase()
            includeFontPadding = false
            setTextColor(ThemeManager.accentColor(this@BackgroundMessagingActivity))
            setTextSize(
                android.util.TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.text_size_small)
            )
            setPadding(paddingH, paddingV * 3, paddingH, paddingV)
            isFocusable = false
            isFocusableInTouchMode = false
        }
        container.addView(view)
    }

    private fun statusRow(
        container: LinearLayout,
        label: String,
        summary: String,
        onClick: () -> Unit
    ) {
        val focusTag = label
        val textColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textColumn.addView(TextView(this).apply {
            text = label
            includeFontPadding = false
            setTextColor(stateTextColors(R.color.text_primary))
            setTextSize(
                android.util.TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.text_size_normal)
            )
        })
        textColumn.addView(TextView(this).apply {
            text = summary
            includeFontPadding = false
            setTextColor(stateTextColors(R.color.text_secondary))
            setTextSize(
                android.util.TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.text_size_small)
            )
        })

        val chevron = TextView(this).apply {
            text = "›"
            includeFontPadding = false
            setTextColor(accentStateTextColors())
            setTextSize(
                android.util.TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.text_size_large)
            )
            isFocusable = false
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = rowMinH
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setBackgroundResource(R.drawable.item_focusable_bg)
            setPadding(paddingH, paddingV, paddingH, paddingV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            tag = focusTag
            addView(textColumn)
            addView(chevron)
            setOnClickListener { onClick() }
            setOnKeyListener { _, keyCode, event ->
                if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) &&
                    event.action == KeyEvent.ACTION_DOWN
                ) {
                    performClick()
                    true
                } else {
                    false
                }
            }
        }
        container.addView(row)
    }

    private fun stateTextColors(defaultColor: Int): ColorStateList {
        return ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(getColor(R.color.focus_content), getColor(defaultColor))
        )
    }

    private fun accentStateTextColors(): ColorStateList {
        return ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(getColor(R.color.focus_content), getColor(R.color.colorOnBackground))
        )
    }

    private fun openDefaultSmsSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_SMS)
        } else {
            Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
                .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
        }
        openSettings(intent)
    }

    private fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, App.messageChannelId())
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", packageName, null))
        }
        openSettings(intent)
    }

    private fun openSettings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
        }
    }
}
