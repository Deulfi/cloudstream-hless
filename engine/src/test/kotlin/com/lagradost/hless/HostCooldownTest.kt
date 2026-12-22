package com.lagradost.hless

import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostCooldownTest {
    @Test
    fun `a failed host is left alone for the cooldown, other hosts are not`() {
        val now = AtomicLong(0)
        val cooldown = HostCooldown(10 * 60_000L) { now.get() }
        assertFalse(cooldown.cooling("a.example"))
        cooldown.failed("a.example")
        assertTrue(cooldown.cooling("a.example"))
        assertFalse(cooldown.cooling("b.example"))
        now.set(9 * 60_000L)
        assertTrue(cooldown.cooling("a.example"))
        now.set(10 * 60_000L)
        assertFalse(cooldown.cooling("a.example"))
    }

    @Test
    fun `a solved host is forgotten at once`() {
        val cooldown = HostCooldown(60_000L) { 0L }
        cooldown.failed("a.example")
        cooldown.solved("a.example")
        assertFalse(cooldown.cooling("a.example"))
    }

    @Test
    fun `a new failure starts the cooldown again`() {
        val now = AtomicLong(0)
        val cooldown = HostCooldown(1_000L) { now.get() }
        cooldown.failed("a.example")
        now.set(1_500L)
        assertFalse(cooldown.cooling("a.example"))
        cooldown.failed("a.example")
        assertTrue(cooldown.cooling("a.example"))
    }

    @Test
    fun `each failure in a row doubles the pause up to two hours, and a solve starts over`() {
        val now = AtomicLong(0)
        val cooldown = HostCooldown(10 * 60_000L) { now.get() }
        val minutes = List(6) { cooldown.failed("a.example").also(now::addAndGet) / 60_000 }
        assertEquals(listOf(10L, 20L, 40L, 80L, 120L, 120L), minutes)
        assertFalse(cooldown.cooling("a.example"))
        assertEquals(10 * 60_000L, cooldown.failed("b.example"))
        cooldown.solved("a.example")
        assertEquals(10 * 60_000L, cooldown.failed("a.example"))
    }

    @Test
    fun `a cooldown set longer than two hours is kept`() {
        val cooldown = HostCooldown(180 * 60_000L) { 0L }
        assertEquals(listOf(180L, 180L), List(2) { cooldown.failed("a.example") / 60_000 })
    }
}
