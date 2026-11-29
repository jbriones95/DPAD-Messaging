package com.dpad.messaging.activities

import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.provider.Telephony
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.dpad.messaging.App
import com.dpad.messaging.R
import com.dpad.messaging.databinding.ActivityBackgroundMessagingBinding
import com.dpad.messaging.helpers.CoverScreenNotifier
import com.dpad.messaging.helpers.ThemeManager

class BackgroundMessagingActivity : BaseActivity() {

    private lateinit var binding: ActivityBackgroundMessagingBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyAccentColor(this)
        binding = ActivityBackgroundMessagingBinding.inflate(layoutInflater)
        setContentView(binding.root)

        listOf(binding.btnDefaultSms, binding.btnBattery, binding.btnNotifications, binding.btnCoverPreview)
            .forEach { button ->
                button.setTextColor(
                    ThemeManager.focusAwareTextColor(
                        this,
                        ContextCompat.getColor(this, R.color.colorOnBackground)
                    )
                )
            }

        binding.btnDefaultSms.setOnClickListener { openDefaultSmsSettings() }
        binding.btnBattery.setOnClickListener { openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        binding.btnNotifications.setOnClickListener { openNotificationSettings() }
        binding.btnCoverPreview.setOnClickListener {
            CoverScreenNotifier.notify(
                this,
                2_000_000_002,
                getString(R.string.cover_alert_preview)
            )
            Toast.makeText(this, R.string.cover_alert_sent, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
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

        binding.tvStatus.text = getString(
            R.string.closed_phone_status,
            getString(if (defaultSms) R.string.yes else R.string.no),
            getString(if (unrestricted) R.string.battery_unrestricted else R.string.battery_optimized),
            getString(if (notifications) R.string.yes else R.string.no),
            getString(if (coverAvailable) R.string.cover_available else R.string.cover_unavailable)
        )
        binding.btnCoverPreview.isEnabled = coverAvailable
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
