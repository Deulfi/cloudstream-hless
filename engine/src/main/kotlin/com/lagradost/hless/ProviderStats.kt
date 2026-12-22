package com.lagradost.hless

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.concurrent.TimeUnit

/** How worth asking a provider is, from what it did before. */
enum class Usefulness { LIKELY, UNKNOWN, DORMANT }

/**
 * What asking a provider for a title came to. HIT: it delivered links. MISS: it does not have
 * the title. FAIL: the search failed, or it had the title but no working links.
 * A failure is evidence too: a provider that never answers is not useful.
 */
enum class SearchOutcome { HIT, MISS, FAIL }

/**
 * Remembers, per provider, how often it delivered the title asked for, and which
 * hosters (the `source` of a link) it was seen to offer. Used to search the
 * providers that usually deliver first, to wait only for those, and to fill
 * the configuration page. Kept on disk; old entries expire with the store.
 */
class ProviderStats(
    private val store: JsonFileStore = HlessStores.statsStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    data class Counts(
        val hits: Int = 0,
        val misses: Int = 0,
        val fails: Int = 0,
        @SerialName("lastHit") val lastHitAt: Long = 0,
        val failsSinceHit: Int = 0,
    ) {
        val tries: Int get() = hits + misses + fails
    }

    @Serializable
    private class Hoster(val name: String, val seen: Int)

    fun counts(provider: String): Counts = store.read<Counts>("p|$provider") ?: Counts()

    @Synchronized
    fun record(provider: String, outcome: SearchOutcome) {
        val old = counts(provider)
        val new = when (outcome) {
            SearchOutcome.HIT -> old.copy(hits = old.hits + 1, lastHitAt = clock(), failsSinceHit = 0)
            SearchOutcome.MISS -> old.copy(misses = old.misses + 1)
            SearchOutcome.FAIL -> old.copy(fails = old.fails + 1, failsSinceHit = old.failsSinceHit + 1)
        }
        // Recent behaviour counts more than old: halve the counts now and then (hits round up, so a provider is not forgotten).
        store.write(
            "p|$provider",
            if (new.tries <= HALVE_AT) new
            else new.copy(hits = (new.hits + 1) / 2, misses = new.misses / 2, fails = new.fails / 2),
        )
    }

    fun classify(provider: String): Usefulness {
        val c = counts(provider)
        return when {
            // Blocked or broken right now, or more often than not: still asked, no longer waited for.
            c.hits > 0 && (c.failsSinceHit >= FAILING_AFTER || c.fails > c.hits) -> Usefulness.UNKNOWN
            c.hits > 0 && clock() - c.lastHitAt < LIKELY_WINDOW_MS -> Usefulness.LIKELY
            c.tries >= DORMANT_AFTER -> Usefulness.DORMANT
            else -> Usefulness.UNKNOWN
        }
    }

    /** Failed several times since it last delivered: not worth holding an answer for, even when it has the title. */
    fun isFailing(provider: String): Boolean = counts(provider).failsSinceHit >= FAILING_AFTER

    @Synchronized
    fun noteHoster(source: String) {
        val name = source.trim().take(40)
        if (name.isEmpty()) return
        val key = "h|${name.lowercase()}"
        val old = store.read<Hoster>(key)
        // The spelling seen first is the one shown.
        store.write(key, Hoster(old?.name ?: name, (old?.seen ?: 0) + 1))
    }

    /** The names of up to 60 hosters and how often each was seen, most seen first. */
    fun hosters(): List<Pair<String, Int>> =
        store.keys("h|").mapNotNull { store.read<Hoster>(it) }
            .sortedWith(compareByDescending<Hoster> { it.seen }.thenBy { it.name.lowercase() })
            .take(60)
            .map { it.name to it.seen }

    private companion object {
        val LIKELY_WINDOW_MS = TimeUnit.DAYS.toMillis(30)
        const val DORMANT_AFTER = 10
        const val FAILING_AFTER = 3
        const val HALVE_AT = 200
    }
}
