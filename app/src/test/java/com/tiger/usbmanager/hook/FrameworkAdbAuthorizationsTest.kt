package com.tiger.usbmanager.hook

import org.junit.Assert.*
import org.junit.Test

class FrameworkAdbAuthorizationsTest {
    class Device(@JvmField val name: String, @JvmField val guid: String)

    open class Manager(val mHandler: Any) {
        val mConnectedKeys = mutableMapOf("computer" to 1)
        val mWifiConnectedKeys = mutableSetOf<String>()
        val calls = mutableListOf<String>()
        fun getPairedDevices() = mapOf(
            "computer" to Device("computer", HOST),
            "app" to Device("shizuku", APP),
        )
        fun unpairDevice(fingerprint: String) { calls.add(fingerprint) }
    }

    class LegacyManager : Manager(Any()) {
        val mAdbKeyStore = Any()
    }

    class DebugHandler(val mAdbKeyStore: Any?, val mThread: Any? = Any())

    private fun revoke(manager: Manager, fingerprint: String) =
        FrameworkAdbAuthorizations.revoke(manager, fingerprint, FrameworkAdbAuthorizations.list(manager))

    @Test fun anotherConnectedHostDoesNotBlockTheTarget() {
        for (manager in listOf(LegacyManager(), Manager(DebugHandler(Any())))) {
            assertTrue(revoke(manager, APP))
            assertEquals(listOf(APP), manager.calls)
        }
    }

    @Test fun activeUsbAndWirelessTargetsAreProtected() {
        val manager = Manager(DebugHandler(Any()))
        manager.mWifiConnectedKeys.add("app")
        assertFalse(revoke(manager, HOST))
        assertFalse(revoke(manager, APP))
        assertTrue(manager.calls.isEmpty())
    }

    @Test fun missingStoreOrInactiveHandlerDoesNotQueueRevocation() {
        for (handler in listOf(Any(), DebugHandler(null), DebugHandler(Any(), null))) {
            val manager = Manager(handler)
            assertThrows(IllegalStateException::class.java) { revoke(manager, APP) }
            assertTrue(manager.calls.isEmpty())
        }
    }

    private companion object {
        val HOST = List(16) { "11" }.joinToString(":")
        val APP = List(16) { "22" }.joinToString(":")
    }
}
