package com.tiger.usbmanager.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.tiger.usbmanager.ModuleSettings
import com.tiger.usbmanager.R
import com.tiger.usbmanager.notification.UsbPromptNotification

/** Registered before the activity starts so permission results survive recreation. */
internal class UsbPromptAccess(private val activity: ComponentActivity, refresh: () -> Unit) {
    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refresh()
    }

    fun canPost() = UsbPromptNotification.canPost(activity)

    fun needsPromotionAccess(): Boolean = Build.VERSION.SDK_INT >= 36 && runCatching {
        activity.getSystemService(NotificationManager::class.java)?.canPostPromotedNotifications() == false
    }.getOrDefault(false)

    fun openPromotionSettings() {
        if (Build.VERSION.SDK_INT < 36) return
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        runCatching { activity.startActivity(intent) }.onFailure { requestOrOpenSettings() }
    }

    // After a refusal or a later revocation only a deliberate action may open Settings.
    private fun requestOnce(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val prefs = ModuleSettings.prefs()
        if (prefs.getBoolean(KEY_PERMISSION_OFFERED, false)) return false
        prefs.edit().putBoolean(KEY_PERMISSION_OFFERED, true).apply()
        if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
            return false
        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        return true
    }

    fun requestOrOpenSettings() {
        if (requestOnce()) return
        runCatching {
            val manager = activity.getSystemService(NotificationManager::class.java)
            val channel = manager?.getNotificationChannel(UsbPromptNotification.CHANNEL_ID)
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            if (manager?.areNotificationsEnabled() == true && channel?.importance == NotificationManager.IMPORTANCE_NONE) {
                intent.action = Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
                intent.putExtra(Settings.EXTRA_CHANNEL_ID, UsbPromptNotification.CHANNEL_ID)
            }
            activity.startActivity(intent)
        }.recoverCatching {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", activity.packageName, null)))
        }.onFailure {
            Toast.makeText(activity, R.string.usb_prompt_settings_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val KEY_PERMISSION_OFFERED = "usb_prompt_permission_offered"
    }
}
