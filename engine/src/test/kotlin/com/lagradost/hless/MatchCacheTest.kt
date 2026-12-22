package com.lagradost.hless

import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MatchCacheTest {
    private var now = 1_000_000L
    private val file = File(createTempDirectory("hless-match-cache").toString(), "matches.json")

    private fun store() = JsonFileStore(file, clock = { now })

    @Test
    fun `stored url reads back as a hit until thirty days have passed`() {
        val cache = MatchCache(store())
        cache.store("tt1", "p", "https://example.org/page")
        assertEquals(MatchCache.Entry.Hit("https://example.org/page"), cache.lookup("tt1", "p"))
        now += TimeUnit.DAYS.toMillis(30)
        assertEquals(MatchCache.Entry.Absent, cache.lookup("tt1", "p"))
    }

    @Test
    fun `miss expires after ten minutes`() {
        val cache = MatchCache(store())
        cache.store("tt1", "p", null)
        assertEquals(MatchCache.Entry.Miss, cache.lookup("tt1", "p"))
        now += TimeUnit.MINUTES.toMillis(10)
        assertEquals(MatchCache.Entry.Absent, cache.lookup("tt1", "p"))
    }

    @Test
    fun `forget removes the entry`() {
        val cache = MatchCache(store())
        cache.store("tt1", "p", "https://example.org/page")
        cache.forget("tt1", "p")
        assertEquals(MatchCache.Entry.Absent, cache.lookup("tt1", "p"))
    }

    @Test
    fun `entries nobody can read any more are removed from the file`() {
        val first = store()
        first.put("old", JsonPrimitive("x"))
        now += TimeUnit.DAYS.toMillis(20)
        first.put("newer", JsonPrimitive("y"))
        first.flush()
        now += TimeUnit.DAYS.toMillis(15)       // "old" is 35 days old, "newer" 15
        val second = store()
        assertNull(second.get("old"))
        assertNotNull(second.get("newer"))
    }

    @Test
    fun `entries survive a restart`() {
        val first = store()
        MatchCache(first).store("tt1", "p", "https://example.org/page")
        first.flush()
        assertEquals(MatchCache.Entry.Hit("https://example.org/page"), MatchCache(store()).lookup("tt1", "p"))
    }

    @Test
    fun `files written by older versions are still read`() {
        file.writeText(
            """{"v2|movie|tt1|en":{"at":1000000,"value":{"names":["A"],"year":2001,"runtimeMin":null}},
                "p|X":{"at":1000000,"value":{"hits":2,"misses":1,"fails":0,"lastHit":900000}}}""",
        )
        val store = store()
        assertEquals(TitleInfo(listOf("A"), 2001), store.read<TitleInfo>("v2|movie|tt1|en"))
        assertEquals(ProviderStats.Counts(hits = 2, misses = 1, lastHitAt = 900_000), ProviderStats(store).counts("X"))
    }
}
