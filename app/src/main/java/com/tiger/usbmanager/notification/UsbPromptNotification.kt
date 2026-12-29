package com.tiger.usbmanager.notification

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import com.tiger.usbmanager.ModuleConstants
import com.tiger.usbmanager.R
import com.tiger.usbmanager.bridge.UsbBridgeContract
import com.tiger.usbmanager.policy.UsbMode
import com.tiger.usbmanager.policy.UsbPromptMode
import com.tiger.usbmanager.policy.UsbPromptPolicy
import com.tiger.usbmanager.ui.UsbChooserActivity
import com.tiger.usbmanager.withDisplayLanguage

/** Posted under the app's own identity, so the user controls this channel in Settings. */
internal object UsbPromptNotification {
    const val CHANNEL_ID = "usb_connection_quiet"
    private const val TAG = "UsbPrompt"
    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    // Activity callbacks, provider notification tasks and broadcast delivery all run
    // on the app main thread. Ignore a second tap until the first decision settles.
    private val confirming = mutableSetOf<Int>()
    private var editingToken = 0

    // A tap already queued by SystemUI may arrive after "Change options" opened the chooser.
    fun startEditing(context: Context, token: Int) {
        editingToken = token
        cancel(context, token)
    }

    fun isEditing(token: Int) = token == editingToken

    fun endEditing(token: Int) {
        if (isEditing(token)) editingToken = 0
    }

    fun isConfirming(token: Int) = token in confirming

    @SuppressLint("MissingPermission")
    fun beginConfirmation(context: Context, token: Int) {
        confirming.add(token)
        runCatching {
            val pending = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_usb_connection)
                .setContentTitle(context.getString(R.string.usb_prompt_connected))
                .setContentText(context.getString(R.string.chooser_applying))
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setShowWhen(false)
                .setTimeoutAfter(15_000L)
                .build()
            context.getSystemService(NotificationManager::class.java)?.notify(TAG, token, pending)
        }.onFailure { Log.w(TAG, "Could not update USB notification", it) }
    }

    fun endConfirmation(token: Int) {
        confirming.remove(token)
    }

    fun canPost(context: Context): Boolean = runCatching {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        nm.areNotificationsEnabled() &&
            nm.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)

    fun cancel(context: Context, token: Int) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(TAG, token) }
            .onFailure { Log.w(TAG, "Could not remove USB notification", it) }
    }

    @SuppressLint("MissingPermission") // canPost checks the app and channel before notify().
    fun show(context: Context, token: Int, style: UsbPromptMode, config: Bundle) {
        if (token <= 0 || style == UsbPromptMode.DIALOG) return
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val strings = context.withDisplayLanguage()
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID,
                strings.getString(R.string.usb_prompt_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = strings.getString(R.string.usb_prompt_channel_description)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            })
            val promote = style == UsbPromptMode.LIVE && Build.VERSION.SDK_INT >= 36 &&
                runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
            val delivery = UsbPromptPolicy.delivery(style, canPost(context), promote)
            if (delivery == null) {
                Log.i(TAG, "USB notifications disabled by the user")
                return
            }
            if (delivery == UsbPromptMode.LIVE && Build.VERSION.SDK_INT >= 36) {
                // The platform may silently demote this to the same standard notification.
                // A vendor exception or an ineligible format must also leave a usable prompt.
                val posted = runCatching liveUpdate@{
                    val live = buildPrompt(context, strings, token, config)
                        .setShortCriticalText("USB").setRequestPromotedOngoing(true).build()
                    if (!live.hasPromotableCharacteristics()) return@liveUpdate false
                    nm.notify(TAG, token, live)
                    true
                }.onFailure { Log.w(TAG, "Live Update unavailable", it) }.getOrDefault(false)
                if (posted) return
            }
            nm.notify(TAG, token, buildPrompt(context, strings, token, config).build())
        }.onFailure { Log.w(TAG, "Could not post USB notification", it) }
    }

    private fun buildPrompt(context: Context, strings: Context, token: Int, config: Bundle): NotificationCompat.Builder {
        val mode = UsbMode.fromWire(config.getString(UsbBridgeContract.KEY_MODE))
        val adb = config.getBoolean(UsbBridgeContract.KEY_ADB)
        val connected = UsbMode.entries.firstOrNull {
            it.wireValue == config.getString(UsbBridgeContract.KEY_CONNECTED_MODE)
        }
        // The first line of each status button names the mode without its protocol acronym.
        fun modeLabel(value: UsbMode) = strings.getString(when (value) {
            UsbMode.MTP -> R.string.status_mode_mtp
            UsbMode.PTP -> R.string.status_mode_ptp
            UsbMode.RNDIS -> R.string.status_mode_rndis
            UsbMode.CHARGING, UsbMode.MIDI -> value.displayRes
        }).substringBefore('\n')
        fun debugLabel(enabled: Boolean) = strings.getString(
            if (enabled) R.string.settings_adb_on else R.string.settings_adb_off)
        // Never present the user's preset as the actual current configuration.
        val title = if (connected != null && config.containsKey(UsbBridgeContract.KEY_CONNECTED_ADB))
            strings.getString(R.string.usb_prompt_current, modeLabel(connected),
                debugLabel(config.getBoolean(UsbBridgeContract.KEY_CONNECTED_ADB)))
        else strings.getString(R.string.usb_prompt_connected)
        val open = PendingIntent.getActivity(context, token, Intent(context, UsbChooserActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(ModuleConstants.EXTRA_TOKEN, token)
        }, FLAGS)
        fun action(name: String) = PendingIntent.getBroadcast(context, token,
            Intent(context, UsbPromptReceiver::class.java).setAction(name)
                .putExtra(ModuleConstants.EXTRA_TOKEN, token), FLAGS)
        val apply = NotificationCompat.Action.Builder(0, strings.getString(R.string.usb_prompt_confirm),
            action(UsbPromptReceiver.CONFIRM)).setAuthenticationRequired(true).build()
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_usb_connection)
            .setContentTitle(title)
            .setContentText(strings.getString(R.string.usb_prompt_preset,
                modeLabel(mode), debugLabel(adb)))
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .setDeleteIntent(action(UsbPromptReceiver.DISMISS))
            .addAction(apply)
            .addAction(NotificationCompat.Action.Builder(0, strings.getString(R.string.usb_prompt_change),
                open).setAuthenticationRequired(true).build())
    }
}
