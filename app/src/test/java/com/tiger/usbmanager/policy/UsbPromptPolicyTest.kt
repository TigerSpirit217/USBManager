package com.tiger.usbmanager.policy

import org.junit.Assert.*
import org.junit.Test

class UsbPromptPolicyTest {
    @Test fun missingAndUnknownPreferencesKeepTheOriginalDialog() {
        for (value in listOf(null, "", "old")) {
            assertEquals(UsbPromptMode.DIALOG, UsbPromptMode.fromWire(value))
        }
        for (mode in UsbPromptMode.entries) assertEquals(mode, UsbPromptMode.fromWire(mode.wireValue))
    }

    @Test fun liveFallsBackWithoutLaunchingActivity() {
        assertEquals(UsbPromptMode.LIVE, UsbPromptPolicy.delivery(UsbPromptMode.LIVE, true, true))
        assertEquals(UsbPromptMode.SILENT, UsbPromptPolicy.delivery(UsbPromptMode.LIVE, true, false))
        assertEquals(UsbPromptMode.SILENT, UsbPromptPolicy.delivery(UsbPromptMode.SILENT, true, true))
        for (mode in listOf(UsbPromptMode.LIVE, UsbPromptMode.SILENT)) {
            assertNull(UsbPromptPolicy.delivery(mode, false, true))
            assertNull(UsbPromptPolicy.delivery(mode, false, false))
        }
    }

    @Test fun lockPollingDelaysAllDialogModes() {
        assertEquals(UsbPromptMode.DIALOG, UsbPromptPolicy.delivery(UsbPromptMode.DIALOG, false, false))
        for (style in UsbPromptMode.entries) {
            assertFalse(UsbPromptPolicy.deferDialog(style, true, true))
            assertFalse(UsbPromptPolicy.deferDialog(style, false, false))
            val shouldWait = style in setOf(UsbPromptMode.DIALOG, UsbPromptMode.DIALOG_SILENT, UsbPromptMode.DIALOG_LIVE)
            assertEquals(shouldWait, UsbPromptPolicy.deferDialog(style, false, true))
        }
    }

    @Test fun confirmationRequiresUnlockAndACurrentSession() {
        assertFalse(UsbPromptPolicy.canConfirm(0, true, false))
        assertFalse(UsbPromptPolicy.canConfirm(2, false, false))
        assertFalse(UsbPromptPolicy.canConfirm(2, true, true))
        assertTrue(UsbPromptPolicy.canConfirm(2, true, false))
    }

    @Test fun optionsRoundTripAndPreserveOldModes() {
        for (mode in UsbPromptMode.entries) {
            assertEquals(mode, UsbPromptMode.fromOptions(mode.dialogEnabled, mode.notificationEnabled, mode.capsule))
        }
        assertEquals(UsbPromptMode.OFF, UsbPromptMode.fromOptions(false, false, true))
        assertEquals(UsbPromptMode.DIALOG, UsbPromptMode.fromOptions(true, false, true))
        assertEquals(UsbPromptMode.LIVE, UsbPromptMode.fromWire("live"))
        assertEquals(UsbPromptMode.SILENT, UsbPromptMode.fromWire("silent"))
    }

    @Test fun dialogHasPriorityExceptInSelectedGames() {
        for (capsule in listOf(false, true)) {
            val notification = if (capsule) UsbPromptMode.LIVE else UsbPromptMode.SILENT
            val both = UsbPromptMode.fromOptions(true, true, capsule)
            assertEquals(UsbPromptMode.DIALOG, both.prompt(inGame = false))
            assertEquals(notification, both.prompt(inGame = true))
            assertEquals(notification, notification.prompt(inGame = false))
            assertTrue(UsbPromptPolicy.deferDialog(both, false, true))
        }
        assertNull(UsbPromptMode.DIALOG.prompt(inGame = true))
        assertNull(UsbPromptMode.OFF.prompt(inGame = false))
        assertNull(UsbPromptMode.OFF.prompt(inGame = true))
        assertNull(UsbPromptPolicy.delivery(UsbPromptMode.OFF, true, true))
    }
}
