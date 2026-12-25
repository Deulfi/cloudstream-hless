package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.EpisodeDto
import com.lagradost.macos.models.SearchResultDto
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ResolverTest {
    private class SearchClient(
        private val results: List<SearchResultDto>,
        private val searchMs: Long = 0,
        private val detailsYear: Int? = null,
        private val failWith: String? = null,
        /** The film comes as its only episode, as Kinoger hands it over. */
        private val asEpisode: Boolean = false,
    ) : EngineClient by unusedEngine {
        val searches = AtomicInteger(0)
        val detailsCalls = AtomicInteger(0)

        override suspend fun search(providerId: String, query: String, timeoutMs: Long): List<SearchResultDto> {
            searches.incrementAndGet()
            if (searchMs > 0) delay(searchMs)
            if (failWith != null) throw ProviderSearchException(failWith, "failed")
            return results
        }
        override suspend fun details(providerId: String, url: String, timeoutMs: Long): DetailsDto {
            detailsCalls.incrementAndGet()
            return DetailsDto(
                provider = providerId, url = url, name = "n", type = "Movie", year = detailsYear,
                movieData = "data".takeUnless { asEpisode }, episodes = if (asEpisode) listOf(EpisodeDto(data = "episode-data")) else emptyList(),
            )
        }
    }

    private fun cache() = MatchCache(tempStore())

    private val info = TitleInfo(listOf("Some Movie"), 2020)
    private val id = StremioId("tt1")

    @Test
    fun `an empty answer is remembered as not there`() = runBlocking {
        val client = SearchClient(emptyList())
        val cache = cache()
        assertNull(resolveData(client, "p", "movie", id, info, cache))
        assertNull(resolveData(client, "p", "movie", id, info, cache))
        assertEquals(1, client.searches.get())   // the name is searched once, then the miss is used
    }

    @Test
    fun `a film handed over as its only episode gives that episode's data`() = runBlocking {
        val client = SearchClient(listOf(SearchResultDto(name = "Some Movie", url = "u", provider = "p", type = "Movie", year = 2020)), asEpisode = true)
        assertEquals("episode-data", resolveData(client, "p", "movie", id, info, cache()))
    }

    @Test
    fun `a failed search is not remembered, and the second name is tried only after a quick failure`() = runBlocking {
        val two = info.copy(names = listOf("A", "B"))
        for ((searchMs, searches) in listOf(0L to 2, 3_200L to 1)) {
            val client = SearchClient(emptyList(), searchMs = searchMs, failWith = "timeout")
            val cache = cache()
            assertFailsWith<ProviderSearchException> { resolveData(client, "p", "movie", id, two, cache) }
            assertEquals(MatchCache.Entry.Absent, cache.lookup("tt1", "p"))
            assertEquals(searches, client.searches.get())
        }
    }

    @Test
    fun `a series the site does not list is searched once for all its episodes`() = runBlocking {
        val other = SearchResultDto(name = "Something Else", url = "https://p/x", provider = "p", type = "TvSeries")
        val client = SearchClient(listOf(other))
        val cache = cache()
        val show = TitleInfo(listOf("Fallout"), 2024)
        for (episode in 1..3) assertNull(resolveData(client, "p", "series", StremioId("tt4", 1, episode), show, cache))
        assertEquals(1, client.searches.get())
        // a page already known for another season still counts
        cache.store("tt4:S2", "p", "https://p/s2")
        assertNull(resolveData(client, "p", "series", StremioId("tt4", 2, 1), show, cache))   // this fake has no episodes
        assertEquals(1, client.searches.get())
        assertEquals(1, client.detailsCalls.get())
    }

    @Test
    fun `another season in the results, or no data, is no proof that the whole series is missing`() = runBlocking {
        val season1 = SearchResultDto(name = "Fallout - Staffel 1", url = "https://p/s1", provider = "p", type = "TvSeries", year = 2030)
        val show = TitleInfo(listOf("Fallout"), 2024)
        for (client in listOf(SearchClient(listOf(season1)), SearchClient(emptyList(), failWith = "provider_no_data"))) {
            val cache = cache()
            for (episode in listOf(1, 1, 2)) assertNull(resolveData(client, "p", "series", StremioId("tt5", 2, episode), show, cache))
            assertEquals(2, client.searches.get())   // once per episode
        }
    }

    @Test
    fun `a found title is remembered`() = runBlocking {
        val hit = SearchResultDto(name = "Some Movie", url = "https://p/page", provider = "p", type = "Movie", year = 2020)
        val client = SearchClient(listOf(hit))
        val cache = cache()
        assertEquals("data", resolveData(client, "p", "movie", id, info, cache))
        assertEquals("data", resolveData(client, "p", "movie", id, info, cache))
        assertEquals(1, client.searches.get())
    }

    @Test
    fun `a film whose own page gives another year is not the film, and is remembered as not there`() = runBlocking {
        val hit = SearchResultDto(name = "Some Movie", url = "https://p/page", provider = "p", type = "Movie")
        for (year in listOf(2018, 2022)) {
            val client = SearchClient(listOf(hit), detailsYear = year)
            val cache = cache()
            cache.store("tt1", "p", "https://p/page")   // also one remembered before the check existed
            assertNull(resolveData(client, "p", "movie", id, info, cache), "$year")
            assertNull(resolveData(client, "p", "movie", id, info, cache), "$year")
            assertEquals(0, client.searches.get())
            assertNull(resolveData(client, "p", "movie", id, info, cache()), "$year")
        }
        for (year in listOf(null, 0, 20202020, 2019, 2020, 2021)) {
            assertEquals("data", resolveData(SearchClient(listOf(hit), detailsYear = year), "p", "movie", id, info, cache()), "$year")
        }
        val unknown = TitleInfo(listOf("Some Movie"), null)
        assertEquals("data", resolveData(SearchClient(listOf(hit), detailsYear = 1990), "p", "movie", id, unknown, cache()))
    }

    @Test
    fun `of films with the same name the one of the right year is found and remembered`() = runBlocking {
        val films = listOf(1989, 2007, 2020).map { SearchResultDto(name = "Some Movie", url = "https://p/$it", provider = "p", type = "Movie") }
        val site = SearchClient(films)
        val client = object : EngineClient by site {
            override suspend fun details(providerId: String, url: String, timeoutMs: Long) =
                site.details(providerId, url, timeoutMs).copy(year = url.takeLast(4).toInt())
        }
        val cache = cache()
        repeat(2) { assertEquals("data", resolveData(client, "p", "movie", id, info, cache)) }
        assertEquals(MatchCache.Entry.Hit("https://p/2020"), cache.lookup("tt1", "p"))
        assertEquals(1, site.searches.get())
        assertEquals(4, site.detailsCalls.get())   // all three, then only the right one
    }

    @Test
    fun `a dead page does not hide the right film of the same name, nor count as not there`() = runBlocking {
        val films = listOf("dead", "2020", "1989").map { SearchResultDto(name = "Some Movie", url = "https://p/$it", provider = "p", type = "Movie") }
        fun client(results: List<SearchResultDto>, status: Int): EngineClient {
            val site = SearchClient(results)
            return object : EngineClient by site {
                override suspend fun details(providerId: String, url: String, timeoutMs: Long) =
                    if (url.endsWith("dead")) throw EngineException(status, null, "gone")
                    else site.details(providerId, url, timeoutMs).copy(year = url.takeLast(4).toInt())
            }
        }
        val cache = cache()
        assertEquals("data", resolveData(client(films, 404), "p", "movie", id, info, cache))
        assertEquals(MatchCache.Entry.Hit("https://p/2020"), cache.lookup("tt1", "p"))

        val other = cache()   // only the wrong film is left
        assertNull(resolveData(client(films - films[1], 404), "p", "movie", id, info, other))
        assertFailsWith<EngineException> { resolveData(client(films - films[1], 502), "p", "movie", id, info, other) }
        assertEquals(MatchCache.Entry.Absent, other.lookup("tt1", "p"))
    }

    @Test
    fun `after any error on a remembered page the next request searches again, as the site may have moved`() = runBlocking {
        val site = SearchClient(listOf(SearchResultDto(name = "Some Movie", url = "https://new/page", provider = "p", type = "Movie", year = 2020)))
        val client = object : EngineClient by site {
            override suspend fun details(providerId: String, url: String, timeoutMs: Long) =
                if (url == "https://old/page") throw EngineException(502, "network_failure", "no such host")
                else site.details(providerId, url, timeoutMs)
        }
        val cache = cache()
        cache.store("tt1", "p", "https://old/page")
        assertFailsWith<EngineException> { resolveData(client, "p", "movie", id, info, cache) }
        assertEquals("data", resolveData(client, "p", "movie", id, info, cache))
    }

    @Test
    fun `waiting for a search place is no sign of a slow site`() = runBlocking {
        val client = SearchClient(emptyList(), failWith = "timeout")
        assertFailsWith<ProviderSearchException> {
            resolveData(client, "p", "movie", id, info.copy(names = listOf("A", "B")), cache(), awaitTurn = { delay(3_200) })
        }
        assertEquals(2, client.searches.get())
    }

    @Test
    fun `with three languages the names of all three are searched`() = runBlocking {
        val client = SearchClient(emptyList())
        assertNull(resolveData(client, "p", "movie", id, info.copy(names = listOf("A", "B", "C", "D")), cache(), maxNames = 3))
        assertEquals(3, client.searches.get())
    }

    @Test
    fun `a series of a nearly equal name is not opened, one by its Kitsu id is`() = runBlocking {
        val client = SearchClient(listOf(SearchResultDto(name = "The Outsiders", url = "u", provider = "p", type = "TvSeries")))
        val outsider = TitleInfo(listOf("The Outsider"), 2020)
        val opened = listOf(StremioId("tt6", 1, 1), StremioId("kitsu:6", episode = 1)).map {
            resolveData(client, "p", "series", it, outsider, cache())
            client.detailsCalls.get()
        }
        assertEquals(listOf(0, 1), opened)
    }

    @Test
    fun `an episode listed as its own movie entry is found and remembered per episode`() = runBlocking {
        val results = listOf(
            SearchResultDto(name = "Fallout S01E04", url = "https://p/e4", provider = "p", type = "Movie"),
            SearchResultDto(name = "Fallout S01E05", url = "https://p/e5", provider = "p", type = "Movie"),
        )
        val client = SearchClient(results)
        val cache = cache()
        val fallout = TitleInfo(listOf("Fallout"), 2024)
        val ep4 = StremioId("tt2", 1, 4)
        assertEquals("data", resolveData(client, "p", "series", ep4, fallout, cache))
        assertEquals("data", resolveData(client, "p", "series", ep4, fallout, cache))
        assertEquals(1, client.searches.get())
        assertNull(resolveData(client, "p", "series", StremioId("tt2", 1, 9), fallout, cache))
        assertEquals(MatchCache.Entry.Absent, cache.lookup("tt2", "p"))
    }

    @Test
    fun `a percent sign in the title does not break the episode search`() = runBlocking {
        // A site that lists episodes one by one (but not this one) makes the resolver search "<name> S01E09".
        val results = listOf(SearchResultDto(name = "100% Wolf S01E01", url = "https://p/e1", provider = "p", type = "Movie"))
        val client = SearchClient(results)
        val wolf = TitleInfo(listOf("100% Wolf"), 2020)
        assertNull(resolveData(client, "p", "series", StremioId("tt3", 1, 9), wolf, cache()))
        assertEquals(2, client.searches.get())
    }
}
