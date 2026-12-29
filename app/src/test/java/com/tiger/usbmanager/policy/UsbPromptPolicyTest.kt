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

    @Test fun lockPollingOnlyDelaysTheExplicitDialog() {
        assertEquals(UsbPromptMode.DIALOG, UsbPromptPolicy.delivery(UsbPromptMode.DIALOG, false, false))
        for (style in UsbPromptMode.entries) {
            assertFalse(UsbPromptPolicy.deferDialog(style, true, true))
            assertFalse(UsbPromptPolicy.deferDialog(style, false, false))
            assertEquals(style == UsbPromptMode.DIALOG, UsbPromptPolicy.deferDialog(style, false, true))
        }
    }

    @Test fun confirmationRequiresUnlockAndACurrentSession() {
        assertFalse(UsbPromptPolicy.canConfirm(0, true, false))
        assertFalse(UsbPromptPolicy.canConfirm(2, false, false))
        assertFalse(UsbPromptPolicy.canConfirm(2, true, true))
        assertTrue(UsbPromptPolicy.canConfirm(2, true, false))
    }
}
