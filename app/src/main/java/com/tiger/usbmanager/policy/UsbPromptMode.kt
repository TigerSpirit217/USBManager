package com.tiger.usbmanager.policy

/** How to request a USB choice when the connection needs user input. */
enum class UsbPromptMode(val wireValue: String) {
    DIALOG("dialog"),
    SILENT("silent"),
    LIVE("live");

    companion object {
        fun fromWire(value: String?): UsbPromptMode =
            entries.firstOrNull { it.wireValue == value } ?: DIALOG
    }
}
