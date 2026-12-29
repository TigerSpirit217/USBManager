package com.tiger.usbmanager.notification

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.tiger.usbmanager.ModuleConstants
import com.tiger.usbmanager.R
import com.tiger.usbmanager.auth.RecognitionSettings
import com.tiger.usbmanager.bridge.HostProviderClient
import com.tiger.usbmanager.bridge.UsbBridgeContract
import com.tiger.usbmanager.bridge.UsbConfigSender
import com.tiger.usbmanager.policy.UsbMode
import com.tiger.usbmanager.policy.UsbPromptMode
import com.tiger.usbmanager.policy.UsbPromptPolicy

/** Only immutable intents from this app can reach this non-exported receiver. */
class UsbPromptReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getIntExtra(ModuleConstants.EXTRA_TOKEN, 0)
        if (token <= 0 || (intent.action != CONFIRM && intent.action != DISMISS)) return
        if (UsbPromptNotification.isConfirming(token) || UsbPromptNotification.isEditing(token)) return
        val app = context.applicationContext
        // Re-read the active session. Never take a USB mode or debugging flag from an intent.
        val choice = runCatching { HostProviderClient(app).chooser(token) }.getOrNull()
        if (choice != null && UsbPromptMode.fromWire(
                choice.getString(UsbBridgeContract.KEY_USB_PROMPT_MODE)) == UsbPromptMode.DIALOG) return
        if (intent.action == DISMISS) {
            if (choice != null) UsbConfigSender.sendChooserClosed(app, token, "dismissed")
            return
        }
        val locked = app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        if (!UsbPromptPolicy.canConfirm(token, choice != null, locked)) {
            if (choice == null) UsbPromptNotification.cancel(app, token)
            else Toast.makeText(app, R.string.usb_prompt_unlock, Toast.LENGTH_SHORT).show()
            return
        }
        val wire = choice?.getString(UsbBridgeContract.KEY_MODE) ?: return
        val mode = UsbMode.entries.firstOrNull { it.wireValue == wire }
            ?: return
        val adb = choice.getBoolean(UsbBridgeContract.KEY_ADB)
        // Same provider ownership, physical cable check and result verification as the dialog.
        // This is a background broadcast. Do not set FLAG_RECEIVER_FOREGROUND:
        // UsbConfigSender may wait up to 14 seconds for a USB bus reset.
        val pending = goAsync()
        UsbPromptNotification.beginConfirmation(app, token)
        fun complete(success: Boolean) {
            try {
                val current = runCatching { HostProviderClient(app).chooser(token) }.getOrNull()
                when {
                    current == null -> UsbPromptNotification.cancel(app, token)
                    success -> {
                        UsbConfigSender.sendChooserClosed(app, token, "confirmed")
                        RecognitionSettings.recordChooserSelection(app, mode, adb)
                    }
                    else -> {
                        val style = UsbPromptMode.fromWire(current.getString(UsbBridgeContract.KEY_USB_PROMPT_MODE))
                        UsbPromptNotification.show(app, token, style, current)
                        Toast.makeText(app, R.string.chooser_apply_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                UsbPromptNotification.endConfirmation(token)
                pending.finish()
            }
        }
        try {
            UsbConfigSender.apply(app, token, mode, adb, ::complete)
        } catch (failure: Exception) {
            Log.w("UsbPrompt", "Failed to submit USB preset", failure)
            complete(false)
        }
    }

    companion object {
        const val CONFIRM = "com.tiger.usbmanager.prompt.CONFIRM"
        const val DISMISS = "com.tiger.usbmanager.prompt.DISMISS"
    }
}
