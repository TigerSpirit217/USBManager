package com.tiger.usbmanager.hook

import com.tiger.usbmanager.bridge.ModuleSettingsSnapshot

/** Main-handler only. A retry belongs to exactly one USB edge and never supplies defaults. */
internal class UsbSettingsRetry(
    private val schedule: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
) {
    private val delaysMs = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000)
    private var attempt = 0
    private var pending: Runnable? = null

    fun cancel() {
        pending?.let(remove)
        pending = null
        attempt = 0
    }

    fun resolve(snapshot: ModuleSettingsSnapshot?, retry: () -> Unit): ModuleSettingsSnapshot? {
        if (snapshot != null) {
            cancel()
            return snapshot
        }
        if (pending != null) return null
        val delay = delaysMs.getOrNull(attempt) ?: return null
        attempt++
        val task = object : Runnable {
            override fun run() {
                if (pending !== this) return
                pending = null
                retry()
            }
        }
        pending = task
        schedule(task, delay)
        return null
    }
}
