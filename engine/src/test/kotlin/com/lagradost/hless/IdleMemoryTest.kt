package com.lagradost.hless

import kotlin.test.Test
import kotlin.test.assertEquals

class IdleMemoryTest {
    private val mb = 1024L * 1024

    @Test
    fun `memory is collected in the first quiet minute and once more when the caches are gone`() {
        val clock = IdleClock()
        fun minutes(range: IntRange, cpuMs: Long, heap: Long) =
            range.filter { clock.collectNow(cpuMs, heap).also { due -> if (due) clock.collected(50 * mb) } }
        assertEquals(emptyList(), minutes(1..3, cpuMs = 5_000, heap = 140 * mb))
        assertEquals(listOf(1), minutes(1..1, cpuMs = 10, heap = 140 * mb))
        assertEquals(listOf(12), minutes(2..60, cpuMs = 10, heap = 50 * mb))
        // small requests that never cost a second of processor time, but fill the heap
        assertEquals(listOf(1), minutes(1..1, cpuMs = 10, heap = 70 * mb))
        assertEquals(listOf(12), minutes(2..60, cpuMs = 10, heap = 50 * mb))
    }
}
