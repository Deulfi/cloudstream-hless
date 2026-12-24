package com.lagradost.hless

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** A semaphore whose next free place goes to the lowest turn waiting, among equal ones to the one that came first. */
class SearchGate(places: Int) {
    private class Waiter(val turn: Int) {
        val place = CompletableDeferred<Unit>()
    }

    private var free = places
    /** In the order they came. */
    private val waiting = ArrayList<Waiter>()

    suspend fun acquire(turn: Int) {
        val waiter = synchronized(this) {
            if (free > 0) {
                free--
                return
            }
            Waiter(turn).also { waiting += it }
        }
        try {
            waiter.place.await()
        } catch (e: CancellationException) {
            // No longer waiting: the place was given just now, so it goes to the next one.
            if (!synchronized(this) { waiting.remove(waiter) }) release()
            throw e
        }
    }

    fun release() {
        synchronized(this) {
            val next = waiting.minByOrNull { it.turn }
            if (next == null) {
                free++
            } else {
                waiting.remove(next)
                next.place.complete(Unit)
            }
        }
    }
}
