package com.tiger.usbmanager.hook

import com.tiger.usbmanager.bridge.ModuleSettingsSnapshot
import com.tiger.usbmanager.policy.UsbMode
import org.junit.Assert.*
import org.junit.Test

class UsbSettingsRetryTest {
    private val tasks = mutableListOf<Runnable>()
    private val delays = mutableListOf<Long>()
    private val retry = UsbSettingsRetry({ task, delay ->
        tasks.add(task)
        delays.add(delay)
    }, { tasks.remove(it) })

    @Test fun missingSettingsDoNotInventDisconnectPermission() {
        var attempts = 0
        fun read() {
            attempts++
            assertNull(retry.resolve(null) { read() })
        }
        read()
        repeat(10) { tasks.removeFirstOrNull()?.run() }
        assertEquals(7, attempts)
        assertEquals(60_000L, delays.sum())
        assertTrue(tasks.isEmpty())
    }

    @Test fun newCableEdgeInvalidatesQueuedWorkEvenIfAlreadyDequeued() {
        retry.resolve(null) { fail("stale disconnect must not run on a new connection") }
        val previous = tasks.single()
        retry.cancel()
        var attempts = 0
        retry.resolve(null) { attempts++ }
        previous.run()
        tasks.single().run()
        assertEquals(1, attempts)
        assertEquals(listOf(1_000L, 1_000L), delays)
    }

    @Test fun realSnapshotCancelsRetriesAndRespectsBothAutoOffChoices() {
        for (autoOff in listOf(false, true)) {
            retry.resolve(null) { fail("retry after recovery") }
            retry.resolve(null) { fail("duplicate retry") }
            assertEquals(1, tasks.size)
            val stored = ModuleSettingsSnapshot(UsbMode.CHARGING, true, autoOff)
            assertSame(stored, retry.resolve(stored) { fail() })
            assertTrue(tasks.isEmpty())
        }
    }
}
