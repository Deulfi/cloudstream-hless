package com.lagradost.hless

import com.lagradost.macos.models.DetailsDto
import com.lagradost.macos.models.EpisodeDto
import com.lagradost.macos.models.HealthDto
import com.lagradost.macos.models.HomePageDto
import com.lagradost.macos.models.LinksResponseDto
import com.lagradost.macos.models.PluginDto
import com.lagradost.macos.models.ProviderInfoDto
import com.lagradost.macos.models.RepoPluginDto
import com.lagradost.macos.models.RepositoryDto
import com.lagradost.macos.models.SearchResultDto
import com.lagradost.macos.models.SolvePendingDto
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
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
    ) : EngineClient {
        val searches = AtomicInteger(0)
        val detailsCalls = AtomicInteger(0)

        override suspend fun health(): HealthDto = error("not used")
        override suspend fun awaitReady(timeoutMs: Long) = Unit
        override suspend fun providers(timeoutMs: Long): List<ProviderInfoDto> = emptyList()
        override suspend fun search(providerId: String, query: String, timeoutMs: Long): List<SearchResultDto> {
            searches.incrementAndGet()
            if (searchMs > 0) delay(searchMs)
            if (failWith != null) throw ProviderSearchException(failWith, "failed")
            return results
        }
        override suspend fun details(providerId: String, url: String, timeoutMs: Long) =
            detailsCalls.incrementAndGet().let { DetailsDto(
                provider = providerId, url = url, name = "n", type = "Movie", year = detailsYear,
                movieData = "data".takeUnless { asEpisode }, episodes = if (asEpisode) listOf(EpisodeDto(data = "episode-data")) else emptyList(),
            ) }
        override suspend fun home(providerId: String, page: Int, timeoutMs: Long): HomePageDto = error("not used")
        override suspend fun links(providerId: String, data: String, budgetMs: Long): LinksResponseDto = error("not used")
        override suspend fun repos(timeoutMs: Long): List<RepositoryDto> = emptyList()
        override suspend fun syncRepo(url: String, installAll: Boolean, timeoutMs: Long): RepositoryDto = error("not used")
        override suspend fun consent(url: String, timeoutMs: Long) = Unit
        override suspend fun repoPlugins(url: String, timeoutMs: Long): List<RepoPluginDto> = emptyList()
        override suspend fun install(repoUrl: String, internalName: String, timeoutMs: Long): PluginDto = error("not used")
        override suspend fun plugins(timeoutMs: Long): List<PluginDto> = emptyList()
        override suspend fun pendingSolves(waitMs: Long): List<SolvePendingDto> = emptyList()
        override suspend fun completeSolve(taskId: String, targetUrl: String, cookies: String, userAgent: String?) {}
    }

    private fun cache() = MatchCache(JsonFileStore(File(createTempDirectory("hless-resolver").toString(), "m.json"), background = false))

    private val info = TitleInfo(listOf("Some Movie"), 2020)
    private val id = StremioId("tt1", null, null, null)

    @Test
    fun `an empty answer is remembered as not there`() = runBlocking {
        val client = SearchClient(emptyList())
        val cache = cache()
        assertNull(resolveData(client, "p", "movie", id, info, 5_000, cache))
        assertNull(resolveData(client, "p", "movie", id, info, 5_000, cache))
        assertEquals(1, client.searches.get())   // the name is searched once, then the miss is used
    }

    @Test
    fun `a film handed over as its only episode gives that episode's data`() = runBlocking {
        val client = SearchClient(listOf(SearchResultDto(name = "Some Movie", url = "u", provider = "p", type = "Movie", year = 2020)), asEpisode = true)
        assertEquals("episode-data", resolveData(client, "p", "movie", id, info, 5_000, cache()))
    }

    @Test
    fun `a failed search is not remembered, and the second name is tried only after a quick failure`() = runBlocking {
        val two = info.copy(names = listOf("A", "B"))
        for ((searchMs, searches) in listOf(0L to 2, 3_200L to 1)) {
            val client = SearchClient(emptyList(), searchMs = searchMs, failWith = "timeout")
            val cache = cache()
            assertFailsWith<ProviderSearchException> { resolveData(client, "p", "movie", id, two, 10_000, cache) }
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
        for (episode in 1..3) assertNull(resolveData(client, "p", "series", StremioId("tt4", null, 1, episode), show, 5_000, cache))
        assertEquals(1, client.searches.get())
        // a page already known for another season still counts
        cache.store("tt4:S2", "p", "https://p/s2")
        assertNull(resolveData(client, "p", "series", StremioId("tt4", null, 2, 1), show, 5_000, cache))   // this fake has no episodes
        assertEquals(1, client.searches.get())
        assertEquals(1, client.detailsCalls.get())
    }

    @Test
    fun `another season in the results, or no data, is no proof that the whole series is missing`() = runBlocking {
        val season1 = SearchResultDto(name = "Fallout - Staffel 1", url = "https://p/s1", provider = "p", type = "TvSeries", year = 2030)
        val show = TitleInfo(listOf("Fallout"), 2024)
        for (client in listOf(SearchClient(listOf(season1)), SearchClient(emptyList(), failWith = "provider_no_data"))) {
            val cache = cache()
            for (episode in listOf(1, 1, 2)) assertNull(resolveData(client, "p", "series", StremioId("tt5", null, 2, episode), show, 5_000, cache))
            assertEquals(2, client.searches.get())   // once per episode
        }
    }

    @Test
    fun `a found title is remembered`() = runBlocking {
        val hit = SearchResultDto(name = "Some Movie", url = "https://p/page", provider = "p", type = "Movie", year = 2020)
        val client = SearchClient(listOf(hit))
        val cache = cache()
        assertEquals("data", resolveData(client, "p", "movie", id, info, 5_000, cache))
        assertEquals("data", resolveData(client, "p", "movie", id, info, 5_000, cache))
        assertEquals(1, client.searches.get())
    }

    @Test
    fun `a film whose own page gives another year is not the film, and is remembered as not there`() = runBlocking {
        val hit = SearchResultDto(name = "Some Movie", url = "https://p/page", provider = "p", type = "Movie")
        for (year in listOf(2018, 2022)) {
            val client = SearchClient(listOf(hit), detailsYear = year)
            val cache = cache()
            cache.store("tt1", "p", "https://p/page")   // also one remembered before the check existed
            assertNull(resolveData(client, "p", "movie", id, info, 5_000, cache), "$year")
            assertNull(resolveData(client, "p", "movie", id, info, 5_000, cache), "$year")
            assertEquals(0, client.searches.get())
            assertNull(resolveData(client, "p", "movie", id, info, 5_000, cache()), "$year")
        }
        for (year in listOf(null, 0, 20202020, 2019, 2020, 2021)) {
            assertEquals("data", resolveData(SearchClient(listOf(hit), detailsYear = year), "p", "movie", id, info, 5_000, cache()), "$year")
        }
        val unknown = TitleInfo(listOf("Some Movie"), null)
        assertEquals("data", resolveData(SearchClient(listOf(hit), detailsYear = 1990), "p", "movie", id, unknown, 5_000, cache()))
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
        val ep4 = StremioId("tt2", null, 1, 4)
        assertEquals("data", resolveData(client, "p", "series", ep4, fallout, 5_000, cache))
        assertEquals("data", resolveData(client, "p", "series", ep4, fallout, 5_000, cache))
        assertEquals(1, client.searches.get())
        assertNull(resolveData(client, "p", "series", StremioId("tt2", null, 1, 9), fallout, 5_000, cache))
        assertEquals(MatchCache.Entry.Absent, cache.lookup("tt2", "p"))
    }

    @Test
    fun `a percent sign in the title does not break the episode search`() = runBlocking {
        // A site that lists episodes one by one (but not this one) makes the resolver search "<name> S01E09".
        val results = listOf(SearchResultDto(name = "100% Wolf S01E01", url = "https://p/e1", provider = "p", type = "Movie"))
        val client = SearchClient(results)
        val wolf = TitleInfo(listOf("100% Wolf"), 2020)
        assertNull(resolveData(client, "p", "series", StremioId("tt3", null, 1, 9), wolf, 5_000, cache()))
        assertEquals(2, client.searches.get())
    }
}
