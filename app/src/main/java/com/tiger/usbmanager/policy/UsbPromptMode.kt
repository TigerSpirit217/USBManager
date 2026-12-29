package com.tiger.usbmanager.policy

/** How to request a USB choice when the connection needs user input. */
enum class UsbPromptMode(val wireValue: String) {
    DIALOG("dialog"),
    SILENT("silent"),
    LIVE("live"),
    OFF("off"),
    DIALOG_SILENT("dialog_silent"),
    DIALOG_LIVE("dialog_live");

    val dialogEnabled get() = this == DIALOG || this == DIALOG_SILENT || this == DIALOG_LIVE
    val notificationEnabled get() = this != OFF && this != DIALOG
    val capsule get() = this == LIVE || this == DIALOG_LIVE

    /** Only a single delivery style crosses the chooser-session boundary. */
    fun prompt(inGame: Boolean): UsbPromptMode? = when {
        dialogEnabled && !inGame -> DIALOG
        !notificationEnabled -> null
        capsule -> LIVE
        else -> SILENT
    }

    companion object {
        fun fromOptions(dialog: Boolean, notify: Boolean, capsule: Boolean) = when {
            !notify -> if (dialog) DIALOG else OFF
            dialog -> if (capsule) DIALOG_LIVE else DIALOG_SILENT
            capsule -> LIVE
            else -> SILENT
        }

        fun fromWire(value: String?): UsbPromptMode =
            entries.firstOrNull { it.wireValue == value } ?: DIALOG
    }
}
