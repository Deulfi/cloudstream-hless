package com.lagradost.hless

import java.lang.management.ManagementFactory

/**
 * Gives memory back while nothing happens. The JVM shrinks its heap only in a full
 * collection, and an idle process never runs one, so it would keep the size of its
 * busiest moment for ever. How far the heap shrinks is set by the launcher
 * (`MaxHeapFreeRatio`).
 */
object IdleMemory {
    private const val CHECK_MS = 60_000L

    fun start() {
        val os = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean ?: return
        Thread({
            val idle = IdleClock()
            var cpu = os.processCpuTime
            while (true) {
                Thread.sleep(CHECK_MS)
                if (idle.collectNow((os.processCpuTime - cpu) / 1_000_000, Runtime.getRuntime().totalMemory())) {
                    System.gc()
                    idle.collected(Runtime.getRuntime().totalMemory())
                }
                cpu = os.processCpuTime
            }
        }, "hless-idle-memory").apply { isDaemon = true }.start()
    }
}

/**
 * Asked once a minute. Says to collect in the first quiet minute after some activity, and once
 * more when the caches (10 minutes at most) have run out; then not again until something happens.
 */
internal class IdleClock {
    private var quietMinutes = 0
    private var heapAfterLast = 0L

    fun collectNow(cpuMs: Long, heapBytes: Long): Boolean {
        if (cpuMs >= BUSY_CPU_MS) {
            quietMinutes = 0
            return false
        }
        // Small requests, each below the processor limit, add up in the heap.
        if (heapBytes - heapAfterLast >= GROWN_BYTES) quietMinutes = 0
        if (quietMinutes <= CACHES_GONE) quietMinutes++
        return quietMinutes == 1 || quietMinutes == CACHES_GONE
    }

    fun collected(heapBytes: Long) {
        heapAfterLast = heapBytes
    }

    private companion object {
        const val BUSY_CPU_MS = 1_000L
        const val GROWN_BYTES = 16L * 1024 * 1024
        const val CACHES_GONE = 12
    }
}
