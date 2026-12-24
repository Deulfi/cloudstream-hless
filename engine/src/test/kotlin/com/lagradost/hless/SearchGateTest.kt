package com.lagradost.hless

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals

class SearchGateTest {
    @Test
    fun `a free place goes to the lowest turn waiting, among equal ones to the first that came`() = runBlocking {
        val gate = SearchGate(1)
        gate.acquire(0)
        val served = mutableListOf<String>()
        for ((name, turn) in listOf("late" to 5, "first" to 1, "second" to 1, "last" to 9)) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                gate.acquire(turn)
                served += name
            }
        }
        repeat(4) {
            gate.release()
            yield()
        }
        assertEquals(listOf("first", "second", "late", "last"), served)
    }

    @Test
    fun `one that stops waiting takes no place with it, even when it was given one just then`() = runBlocking {
        val gate = SearchGate(1)
        gate.acquire(0)
        val left = launch(start = CoroutineStart.UNDISPATCHED) { gate.acquire(1) }
        val given = launch(start = CoroutineStart.UNDISPATCHED) { gate.acquire(2) }
        val next = launch(start = CoroutineStart.UNDISPATCHED) { gate.acquire(3) }
        left.cancel()
        yield()
        gate.release()   // to "given", which has not run since
        given.cancel()
        withTimeout(5_000) { next.join() }
        gate.release()
        withTimeout(5_000) { gate.acquire(4) }   // and it is one place again, not none
    }
}
