package com.lagradost.hless

import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class TitlesTest {
    @Test
    fun `a title without a tmdb key is cached from cinemeta`() = runBlocking {
        val store = tempStore()
        val cinemetaCalls = AtomicInteger(0)
        val src = TitleSource(
            store = store,
            tmdbKey = null,
            langs = listOf("en"),
            tmdb = { _, _, _, _ -> null },
            cinemeta = { _, _ ->
                cinemetaCalls.incrementAndGet()
                TitleInfo(listOf("Cinemeta"), 2001)
            },
        )
        assertEquals(TitleInfo(listOf("Cinemeta"), 2001), src.lookup("movie", "tt1"))
        assertEquals(TitleInfo(listOf("Cinemeta"), 2001), src.lookup("movie", "tt1"))
        assertEquals(1, cinemetaCalls.get())
    }

    @Test
    fun `a tmdb failure falls back to cinemeta but is not remembered`() = runBlocking {
        val store = tempStore()
        val cinemetaCalls = AtomicInteger(0)
        val tmdbCalls = AtomicInteger(0)
        var tmdbWorks = false
        val src = TitleSource(
            store = store,
            tmdbKey = "k",
            langs = listOf("de", "en"),
            tmdb = { _, _, _, _ ->
                tmdbCalls.incrementAndGet()
                if (tmdbWorks) TitleInfo(listOf("Deutsch", "English"), 2001, 120) else null
            },
            cinemeta = { _, _ ->
                cinemetaCalls.incrementAndGet()
                TitleInfo(listOf("English"), 2001)
            },
        )
        assertEquals(TitleInfo(listOf("English"), 2001), src.lookup("movie", "tt1"))
        // TMDB is back: the translated names are used at once, not after the cache expires.
        tmdbWorks = true
        assertEquals(TitleInfo(listOf("Deutsch", "English"), 2001, 120), src.lookup("movie", "tt1"))
        assertEquals(2, tmdbCalls.get())
        // and now they are cached
        assertEquals(TitleInfo(listOf("Deutsch", "English"), 2001, 120), src.lookup("movie", "tt1"))
        assertEquals(2, tmdbCalls.get())
    }

    @Test
    fun `a title first opened without a tmdb key gets its translated names once there is one, and keeps them`() = runBlocking {
        val store = tempStore()
        val names = listOf(null, "k", null).map { key ->
            TitleSource(
                store = store,
                tmdbKey = key,
                langs = listOf("de"),
                tmdb = { _, _, _, _ -> TitleInfo(listOf("Deutsch"), 2001) },
                cinemeta = { _, _ -> TitleInfo(listOf("English"), 2001) },
            ).lookup("movie", "tt1")?.names
        }
        assertEquals(listOf(listOf("English"), listOf("Deutsch"), listOf("Deutsch")), names)
    }

    @Test
    fun `cache key includes the language list`() = runBlocking {
        val shared = tempStore()
        val cinemetaCalls = AtomicInteger(0)
        fun source(langs: List<String>) = TitleSource(
            store = shared,
            tmdbKey = null,
            langs = langs,
            tmdb = { _, _, _, _ -> null },
            cinemeta = { _, _ ->
                cinemetaCalls.incrementAndGet()
                TitleInfo(listOf("Cinemeta"), 2001)
            },
        )
        assertEquals(TitleInfo(listOf("Cinemeta"), 2001), source(listOf("en")).lookup("movie", "tt1"))
        assertEquals(TitleInfo(listOf("Cinemeta"), 2001), source(listOf("de")).lookup("movie", "tt1"))
        assertEquals(2, cinemetaCalls.get())
    }

    @Test
    fun `the runtime survives the disk cache`() = runBlocking {
        val store = tempStore()
        val tmdbCalls = AtomicInteger(0)
        val src = TitleSource(
            store = store,
            tmdbKey = "k",
            langs = listOf("en"),
            tmdb = { _, _, _, _ ->
                tmdbCalls.incrementAndGet()
                TitleInfo(listOf("A"), 2026, 150)
            },
            cinemeta = { _, _ -> null },
        )
        assertEquals(TitleInfo(listOf("A"), 2026, 150), src.lookup("movie", "tt1"))
        assertEquals(TitleInfo(listOf("A"), 2026, 150), src.lookup("movie", "tt1"))
        assertEquals(1, tmdbCalls.get())
    }
}
