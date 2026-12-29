package com.tiger.usbmanager.policy

/** Routing only. A prompt never grants consent to change USB functions. */
internal object UsbPromptPolicy {
    fun deferDialog(style: UsbPromptMode, allowLocked: Boolean, locked: Boolean) =
        style.dialogEnabled && locked && !allowLocked

    /** A denied Live Update stays on the same quiet channel. No dialog fallback. */
    fun delivery(style: UsbPromptMode, canNotify: Boolean, canPromote: Boolean): UsbPromptMode? = when {
        style == UsbPromptMode.OFF -> null
        style.dialogEnabled -> UsbPromptMode.DIALOG
        !canNotify -> null
        style == UsbPromptMode.LIVE && canPromote -> UsbPromptMode.LIVE
        else -> UsbPromptMode.SILENT
    }

    fun canConfirm(token: Int, sessionActive: Boolean, locked: Boolean) =
        token > 0 && sessionActive && !locked
}
